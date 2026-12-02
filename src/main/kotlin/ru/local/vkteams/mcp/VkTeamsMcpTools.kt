package ru.local.vkteams.mcp

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.modelcontextprotocol.spec.McpSchema.CallToolResult
import org.slf4j.LoggerFactory
import org.springaicommunity.mcp.annotation.McpTool
import org.springaicommunity.mcp.annotation.McpToolParam
import org.springframework.stereotype.Component
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

// ---------------------------------------------------------------- tool results

data class ChatSummary(
    val chatId: String,
    val title: String,
    /** person, group, channel or bot */
    val kind: String,
    val unread: Int?,
    val lastMessageAt: String?,
    val lastMessageFrom: String?,
    val lastMessageText: String?,
)

data class FileRef(val id: String, val name: String?, val size: String?, val mime: String?)

data class Message(
    val id: String,
    val chatId: String,
    val chatTitle: String?,
    val at: String?,
    val fromId: String?,
    val fromName: String?,
    val outgoing: Boolean,
    val text: String?,
    /** ids of the people mentioned, as VK Teams records them */
    val mentions: List<String>?,
    val replyToMessageId: String?,
    val replyToSenderId: String?,
    val forwarded: Boolean,
    /** a service event (someone joined, the chat was renamed) rather than a message */
    val event: Boolean,
    val threadId: String?,
    val files: List<FileRef>?,
)

data class MessagesPage(
    val items: List<Message>,
    /** pass as `cursor` to get the next page; absent on the last page */
    val nextCursor: String?,
    val note: String? = null,
)

data class CallsResult(val supported: Boolean, val calls: List<Any>, val note: String)

// ---------------------------------------------------------------- tools

@Component
class VkTeamsMcpTools(
    private val vk: VkTeamsClient,
    private val sessions: VkTeamsSessionProvider,
    private val properties: VkTeamsProperties,
    private val objectMapper: ObjectMapper,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @McpTool(
        name = "get_chats",
        description = "Lists the chats available to the current VK Teams user (people, groups, channels, bots), " +
            "newest activity first, with unread counts and the last message. Read-only.",
    )
    fun getChats(
        @McpToolParam(description = "Optional substring to filter chats by title (case-insensitive).", required = false)
        query: String?,
    ): Mono<CallToolResult> = chatIndex().map { index ->
        val q = query?.trim()?.lowercase().orEmpty()
        index.values
            .filter { q.isEmpty() || it.title.lowercase().contains(q) }
            .sortedByDescending { it.lastAt ?: 0 }
            .map { c ->
                ChatSummary(
                    chatId = c.id,
                    title = c.title,
                    kind = c.kind,
                    unread = c.unread,
                    lastMessageAt = iso(c.lastAt),
                    lastMessageFrom = c.lastFrom?.let { index.name(it) },
                    lastMessageText = c.lastText?.take(200),
                )
            }
    }.toResult()

    @McpTool(
        name = "get_messages",
        description = "Messages for a period, newest first. With chatId reads that chat; without it walks every chat " +
            "that had activity in the period (results are grouped by chat). Returns up to `limit` messages and a " +
            "cursor for the next page. Dates are ISO 8601 (2026-11-20T09:00:00+03:00, 2026-11-20T09:00 or 2026-11-20).",
    )
    fun getMessages(
        @McpToolParam(description = "Start of the period, ISO 8601, inclusive.") from: String,
        @McpToolParam(description = "End of the period, ISO 8601, inclusive.") to: String,
        @McpToolParam(description = "Chat id from get_chats (an e-mail for a person, <n>@chat.agent for a group).", required = false)
        chatId: String?,
        @McpToolParam(description = "Messages per page, 1 to 200; 50 by default.", required = false) limit: Int?,
        @McpToolParam(description = "nextCursor from the previous page.", required = false) cursor: String?,
    ): Mono<CallToolResult> = scan(from, to, chatId, limit, cursor) { true }.toResult()

    @McpTool(
        name = "get_mentions",
        description = "Messages from other people in the period that mention the current user (VK Teams records " +
            "mentions on the message). Walks every chat with activity in the period; paginated with a cursor.",
    )
    fun getMentions(
        @McpToolParam(description = "Start of the period, ISO 8601, inclusive.") from: String,
        @McpToolParam(description = "End of the period, ISO 8601, inclusive.") to: String,
        @McpToolParam(description = "Messages per page, 1 to 200; 50 by default.", required = false) limit: Int?,
        @McpToolParam(description = "nextCursor from the previous page.", required = false) cursor: String?,
    ): Mono<CallToolResult> = sessions.require().flatMap { s ->
        val me = s.mySn
        scan(from, to, null, limit, cursor) { m ->
            !m.outgoing && (m.mentions?.contains(me) == true || m.text?.contains("@[$me]") == true)
        }
    }.toResult()

    @McpTool(
        name = "get_replies",
        description = "Messages from other people in the period that reply to (quote) a message of the current user. " +
            "Walks every chat with activity in the period; paginated with a cursor.",
    )
    fun getReplies(
        @McpToolParam(description = "Start of the period, ISO 8601, inclusive.") from: String,
        @McpToolParam(description = "End of the period, ISO 8601, inclusive.") to: String,
        @McpToolParam(description = "Messages per page, 1 to 200; 50 by default.", required = false) limit: Int?,
        @McpToolParam(description = "nextCursor from the previous page.", required = false) cursor: String?,
    ): Mono<CallToolResult> = sessions.require().flatMap { s ->
        val me = s.mySn
        scan(from, to, null, limit, cursor) { m -> !m.outgoing && !m.forwarded && m.replyToSenderId == me }
    }.toResult()

    @McpTool(
        name = "get_calls",
        description = "Call history for a period. NOT SUPPORTED by the VK Teams client API this server uses: " +
            "it has no call-history method, so this tool always answers supported=false and no calls.",
    )
    fun getCalls(
        @McpToolParam(description = "Start of the period, ISO 8601.") from: String,
        @McpToolParam(description = "End of the period, ISO 8601.") to: String,
    ): Mono<CallToolResult> = Mono.fromCallable {
        parsePeriod(from, to)
        CallsResult(
            supported = false,
            calls = emptyList(),
            note = "The VK Teams client API exposes no call history (incoming, outgoing, missed calls or durations); " +
                "the only call-related method is creating a conference link. Nothing is returned rather than guessed.",
        )
    }.toResult()

    @McpTool(
        name = "search_messages",
        description = "Full-text search over messages (VK Teams server search), filtered to the period. " +
            "With chatId searches one chat, otherwise all chats. Paginated with a cursor.",
    )
    fun searchMessages(
        @McpToolParam(description = "Words to search for.") query: String,
        @McpToolParam(description = "Start of the period, ISO 8601, inclusive.") from: String,
        @McpToolParam(description = "End of the period, ISO 8601, inclusive.") to: String,
        @McpToolParam(description = "Chat id from get_chats to search in; empty searches all chats.", required = false)
        chatId: String?,
        @McpToolParam(description = "Results per page, 1 to 50; 20 by default.", required = false) limit: Int?,
        @McpToolParam(description = "nextCursor from the previous page.", required = false) cursor: String?,
    ): Mono<CallToolResult> = Mono.defer {
        val keyword = query.trim()
        if (keyword.isEmpty()) return@defer Mono.error<MessagesPage>(VkTeamsException(ErrorKind.API_ERROR, "query is empty"))
        val (fromTs, toTs) = parsePeriod(from, to)
        val n = (limit ?: 20).coerceIn(1, 50)
        val chat = chatId?.trim()?.takeIf { it.isNotEmpty() }
        chatIndex().flatMap { index ->
            if (chat != null) searchOne(chat, keyword, n, cursor, fromTs, toTs, index)
            else searchAll(keyword, n, cursor, fromTs, toTs, index)
        }
    }.toResult()

    // ---------------------------------------------------------------- search

    private fun searchOne(chat: String, keyword: String, n: Int, cursor: String?, from: Long, to: Long, index: ChatIndex): Mono<MessagesPage> {
        val params: Map<String, Any?> =
            if (cursor.isNullOrEmpty()) mapOf("sn" to chat, "pagesize" to n, "filter" to mapOf("keyword" to keyword))
            else mapOf("sn" to chat, "pagesize" to n, "cursorOne" to cursor)
        return vk.rapi("searchOneDialog", params).map { r ->
            val names = index.namesWith(r.path("persons"))
            val items = r.path("entries").mapNotNull { e -> project(e.path("message"), chat, index.title(chat), names) }
                .filter { it.epoch in from..to }
            val next = r.path("cursorOne").asText("").takeIf { it.isNotEmpty() && !r.path("exhausted").asBoolean(false) }
            MessagesPage(items.map { it.message }, next)
        }
    }

    private fun searchAll(keyword: String, n: Int, cursor: String?, from: Long, to: Long, index: ChatIndex): Mono<MessagesPage> {
        val params: Map<String, Any?> =
            if (cursor.isNullOrEmpty()) mapOf("pagesize" to n, "filter" to mapOf("keyword" to keyword))
            else mapOf("pagesize" to n, "cursorAll" to cursor)
        return vk.rapi("searchAllDialogs", params).map { r ->
            val names = index.namesWith(r.path("persons"))
            val items = r.path("dialogs").flatMap { d ->
                val sn = d.path("sn").asText("")
                d.path("entries").mapNotNull { e -> project(e.path("message"), sn, index.title(sn), names) }
            }.filter { it.epoch in from..to }
            // live: once every matching chat came, VK Teams still hands a cursor that leads to an empty page
            val next = r.path("cursorAll").asText("").takeIf { it.isNotEmpty() && r.path("dialogs").size() > 0 }
            MessagesPage(items.map { it.message }, next)
        }
    }

    // ---------------------------------------------------------------- period scan

    /**
     * Walks history pages of one chat, or of every chat with activity in the period, newest first, and keeps
     * the messages inside the period that pass `keep`. The cursor is `<chatId>|<oldest msgId shown>`: the next
     * page continues below that message in that chat and then moves on to the chats after it.
     */
    private fun scan(from: String, to: String, chatId: String?, limit: Int?, cursor: String?, keep: (Message) -> Boolean): Mono<MessagesPage> =
        Mono.defer {
            val (fromTs, toTs) = parsePeriod(from, to)
            val n = (limit ?: 50).coerceIn(1, 200)
            val one = chatId?.trim()?.takeIf { it.isNotEmpty() }
            val (cursorChat, cursorMsg) = parseCursor(cursor)
            chatIndex().flatMap { index ->
                val chats: List<String> =
                    if (one != null) listOf(one)
                    else index.values
                        .filter { it.lastAt == null || it.lastAt >= fromTs }
                        .map { it.id }
                        .sorted()
                        .dropWhile { cursorChat != null && it < cursorChat }
                Flux.fromIterable(chats)
                    .flatMapSequential({ chat ->
                        val start = if (chat == cursorChat) cursorMsg else null
                        val msgs = chatMessages(chat, index, fromTs, toTs, start).filter { keep(it.message) }
                        // Walking all chats: one chat VK Teams cannot read (e.g. "not found") must not fail the rest.
                        if (one != null) msgs
                        else msgs.onErrorResume({ it is VkTeamsException && it.kind == ErrorKind.API_ERROR }) { e ->
                            log.info("Skipping a chat during the scan: {}", e.message)
                            Flux.empty()
                        }
                    }, properties.maxConcurrentRequests)
                    .take(n.toLong() + 1)
                    .collectList()
                    .map { found ->
                        val page = found.take(n)
                        val next = if (found.size > n) page.last().let { "${it.message.chatId}|${it.message.id}" } else null
                        MessagesPage(
                            items = page.map { it.message },
                            nextCursor = next,
                            note = if (one == null) "Grouped by chat (chats in id order), newest first within a chat." else null,
                        )
                    }
            }
        }

    /** History of one chat newest first, from `startBelow` (exclusive) down to the start of the period. */
    private fun chatMessages(chat: String, index: ChatIndex, from: Long, to: Long, startBelow: Long?): Flux<Projected> {
        val params = mapOf(
            "sn" to chat,
            "fromMsgId" to (startBelow ?: -1L),
            "count" to -properties.historyPageSize,
            "patchVersion" to "init",
        )
        return vk.rapi("getHistory", params).flatMapMany { h ->
            val names = index.namesWith(h.path("persons"))
            val msgs = h.path("messages").toList()
                .sortedWith(compareByDescending<JsonNode> { it.path("time").asLong(0) }.thenByDescending { it.path("msgId").asLong(0) })
            val projected = msgs.mapNotNull { project(it, chat, index.title(chat), names) }
            val inPeriod = projected.filter { it.epoch in from..to }
            val oldest = projected.lastOrNull()
            val done = oldest == null || oldest.epoch < from || h.path("olderMsgId").isMissingNode || h.path("olderMsgId").isNull
            val rest = if (done) Flux.empty() else Flux.defer { chatMessages(chat, index, from, to, oldest!!.msgId) }
            Flux.fromIterable(inPeriod).concatWith(rest)
        }
    }

    private fun parseCursor(cursor: String?): Pair<String?, Long?> {
        if (cursor.isNullOrBlank()) return null to null
        val i = cursor.lastIndexOf('|')
        val msg = if (i < 0) null else cursor.substring(i + 1).toLongOrNull()
        val chat = if (i < 0) cursor else cursor.substring(0, i)
        if (chat.isEmpty() || msg == null) throw VkTeamsException(ErrorKind.API_ERROR, "cursor is not one this tool returned")
        return chat to msg
    }

    // ---------------------------------------------------------------- chat index

    private data class ChatEntry(
        val id: String,
        val title: String,
        val kind: String,
        val unread: Int?,
        val lastAt: Long?,
        val lastFrom: String?,
        val lastText: String?,
    )

    private class ChatIndex(val values: Collection<ChatEntry>, val names: Map<String, String>) {
        private val byId = values.associateBy { it.id }
        fun title(chat: String): String? = byId[chat]?.title ?: names[chat]
        fun name(sn: String): String = names[sn] ?: byId[sn]?.title ?: sn
        fun namesWith(persons: JsonNode): Map<String, String> {
            if (!persons.isArray || persons.isEmpty) return names
            val extra = persons.mapNotNull { p ->
                val sn = p.path("sn").asText("")
                if (sn.isEmpty()) null else sn to p.path("friendly").asText(sn)
            }
            return names + extra
        }
    }

    /**
     * The chat list is not a rapi method: it is the `buddylist` and `histDlgState` events of the event stream.
     * Live: an older session's stream can replay the group list and no dialog states; a new session has them all.
     */
    private fun chatIndex(): Mono<ChatIndex> = Mono.defer {
        val cached = indexCache.get()
        if (cached != null && cached.first.isAfter(Instant.now().minusSeconds(INDEX_TTL_SECONDS))) Mono.just(cached.second)
        else indexLoads.share { loadChatIndex().doOnNext { indexCache.set(Instant.now() to it) } }
    }

    /** Parallel tool calls with a stale cache read the event stream once, not once each. */
    private val indexLoads = SingleFlight<ChatIndex>()

    /**
     * Live: replaying an aged stream position gives only part of the dialog states, and one-to-one chats exist
     * in the list only through those states, so they silently drop out of `get_chats` and of period scans.
     * Hence a full snapshot from a fresh session at most once per [FULL_SNAPSHOT_INTERVAL_SECONDS] (more often
     * trips the `startSession` rate limit, 430), replays of the fresh position in between, and every snapshot
     * merged into the chats already seen instead of replacing them. A refused fresh session (rate limit, 5xx)
     * falls back to the stored stream rather than failing the tool.
     */
    private fun loadChatIndex(): Mono<ChatIndex> {
        val last = lastFullSnapshot.get()
        val wantFull = last == null || last.isBefore(Instant.now().minusSeconds(FULL_SNAPSHOT_INTERVAL_SECONDS))
        val events: Mono<List<JsonNode>> =
            if (!wantFull) vk.snapshotEvents()
            else {
                lastFullSnapshot.set(Instant.now())
                sessions.renewCurrent().then(vk.snapshotEvents())
                    .onErrorResume({ it is VkTeamsException && it.kind == ErrorKind.UNAVAILABLE }) { e ->
                        log.info("No fresh session for the chat list ({}); using the stored stream", e.message)
                        vk.snapshotEvents()
                    }
            }
        return events.map { merge(buildIndex(it)) }
    }

    /** Folds a snapshot into the chats seen so far: newer facts win, chats missing from it are kept. */
    private fun merge(fresh: ChatIndex): ChatIndex {
        knownNames.putAll(fresh.names)
        for (e in fresh.values) {
            knownChats.merge(e.id, e) { old, new ->
                val newer = (new.lastAt ?: 0) >= (old.lastAt ?: 0)
                ChatEntry(
                    id = new.id,
                    title = if (new.title == new.id) old.title else new.title,
                    kind = new.kind,
                    unread = new.unread ?: old.unread,
                    lastAt = if (newer) new.lastAt else old.lastAt,
                    lastFrom = if (newer) new.lastFrom else old.lastFrom,
                    lastText = if (newer) new.lastText else old.lastText,
                )
            }
        }
        return ChatIndex(knownChats.values.toList(), HashMap(knownNames))
    }

    private val indexCache = AtomicReference<Pair<Instant, ChatIndex>?>(null)
    private val lastFullSnapshot = AtomicReference<Instant?>(null)
    private val knownChats = ConcurrentHashMap<String, ChatEntry>()
    private val knownNames = ConcurrentHashMap<String, String>()

    private fun buildIndex(events: List<JsonNode>): ChatIndex {
        class Acc(var title: String? = null, var kind: String? = null, var unread: Int? = null, var lastAt: Long? = null, var lastMsg: Long = 0, var lastFrom: String? = null, var lastText: String? = null)
        val acc = LinkedHashMap<String, Acc>()
        val names = HashMap<String, String>()
        for (e in events) {
            val d = e.path("eventData")
            when (e.path("type").asText()) {
                "buddylist" -> for (g in d.path("groups")) for (b in g.path("buddies")) {
                    val sn = b.path("aimId").asText("")
                    if (sn.isEmpty()) continue
                    val a = acc.getOrPut(sn) { Acc() }
                    a.title = b.path("friendly").asText("").ifEmpty { sn }
                    a.kind = kindOf(sn, b.path("chatType").asText(null))
                }
                "histDlgState" -> {
                    val sn = d.path("sn").asText("")
                    if (sn.isEmpty()) continue
                    for (p in d.path("persons")) {
                        val psn = p.path("sn").asText("")
                        val friendly = p.path("friendly").asText("")
                        if (psn.isNotEmpty() && friendly.isNotEmpty()) names[psn] = friendly
                    }
                    val a = acc.getOrPut(sn) { Acc() }
                    if (d.has("unreadCnt") || a.unread == null) a.unread = d.path("unreadCnt").asInt(0)
                    val last = d.path("messages").filter { it.isObject }
                        .maxWithOrNull(compareBy<JsonNode> { it.path("time").asLong(0) }.thenBy { it.path("msgId").asLong(0) })
                    if (last != null) {
                        val t = last.path("time").asLong(0)
                        val id = last.path("msgId").asLong(0)
                        if (t > (a.lastAt ?: 0) || (t == (a.lastAt ?: 0) && id >= a.lastMsg)) {
                            a.lastAt = t
                            a.lastMsg = id
                            a.lastFrom = if (last.path("outgoing").asBoolean(false)) null else last.path("chat").path("sender").asText(sn)
                            a.lastText = messageText(last)
                        }
                    }
                }
            }
        }
        val entries = acc.map { (sn, a) ->
            ChatEntry(sn, a.title ?: names[sn] ?: sn, a.kind ?: kindOf(sn, null), a.unread, a.lastAt, a.lastFrom, a.lastText)
        }
        return ChatIndex(entries, names)
    }

    // ---------------------------------------------------------------- projection

    private class Projected(val message: Message, val msgId: Long, val epoch: Long)

    private fun project(m: JsonNode, chat: String, chatTitle: String?, names: Map<String, String>): Projected? {
        if (!m.isObject) return null
        val msgId = m.path("msgId").asLong(0)
        val outgoing = m.path("outgoing").asBoolean(false)
        val sender = m.path("chat").path("sender").asText("").ifEmpty { if (outgoing) null else chat }
        val parts = m.path("parts").filter { it.isObject }
        val quote = parts.firstOrNull { it.path("mediaType").asText() in setOf("quote", "forward") }
        val files = m.path("filesharing").filter { it.isObject && it.path("id").asText("").isNotEmpty() }
            .map { FileRef(it.path("id").asText(), it.path("name").asText(null), it.path("size").asText(null), it.path("mime").asText(null)) }
        val message = Message(
            id = msgId.toString(),
            chatId = chat,
            chatTitle = chatTitle,
            at = iso(m.path("time").asLong(0)),
            fromId = sender,
            fromName = sender?.let { names[it] ?: it },
            outgoing = outgoing,
            text = messageText(m).ifEmpty { null },
            mentions = m.path("mentions").takeIf { it.isArray }?.map { it.asText() }?.ifEmpty { null },
            replyToMessageId = quote?.path("msgId")?.asText("")?.ifEmpty { null },
            replyToSenderId = quote?.path("sn")?.asText("")?.ifEmpty { null },
            forwarded = quote?.path("mediaType")?.asText() == "forward",
            event = m.has("class") || m.has("eventTypeId"),
            threadId = m.path("thread").path("threadId").asText("").ifEmpty { null },
            files = files.ifEmpty { null },
        )
        return Projected(message, msgId, m.path("time").asLong(0))
    }

    private fun messageText(m: JsonNode): String {
        val text = m.path("text").asText("")
        if (text.isNotEmpty()) return text
        return m.path("parts").filter { it.isObject }.mapNotNull { p ->
            val type = p.path("mediaType").asText("text")
            when {
                type == "text" && p.path("text").asText("").isNotEmpty() -> p.path("text").asText()
                p.path("captionedContent").path("caption").asText("").isNotEmpty() -> p.path("captionedContent").path("caption").asText()
                else -> null
            }
        }.joinToString("\n")
    }

    private fun kindOf(sn: String, chatType: String?): String = when {
        sn.matches(Regex("^\\d+@chat\\.agent$")) -> if (chatType == "channel") "channel" else "group"
        '@' !in sn -> "bot"
        else -> "person"
    }

    // ---------------------------------------------------------------- time

    private fun iso(epochSeconds: Long?): String? =
        if (epochSeconds == null || epochSeconds <= 0) null
        else Instant.ofEpochSecond(epochSeconds).atZone(properties.zone).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    private fun parsePeriod(from: String, to: String): Pair<Long, Long> {
        val f = parseInstant(from, "from")
        val t = parseInstant(to, "to")
        if (t < f) throw VkTeamsException(ErrorKind.API_ERROR, "to is before from")
        return f to t
    }

    private fun parseInstant(value: String, name: String): Long {
        val v = value.trim()
        runCatching { return OffsetDateTime.parse(v).toEpochSecond() }
        runCatching { return ZonedDateTime.parse(v).toEpochSecond() }
        runCatching { return LocalDateTime.parse(v).atZone(properties.zone).toEpochSecond() }
        runCatching { return LocalDate.parse(v).atStartOfDay(properties.zone).toEpochSecond() }
        throw VkTeamsException(ErrorKind.API_ERROR, "$name must be ISO 8601, e.g. 2026-11-20T09:00:00+03:00 or 2026-11-20")
    }

    // ---------------------------------------------------------------- result envelope

    /** JSON text content on success; an MCP tool error (not a protocol error) when VK Teams or the input refuses. */
    private fun <T : Any> Mono<T>.toResult(): Mono<CallToolResult> =
        map { CallToolResult.builder().addTextContent(objectMapper.writeValueAsString(it)).isError(false).build() }
            .switchIfEmpty(Mono.error(IllegalStateException("the tool produced no result")))
            .onErrorResume { e ->
                val text = when (e) {
                    is VkTeamsException -> "${e.kind}: ${e.message}"
                    else -> {
                        log.warn("Tool failed: {}", e.toString())
                        "ERROR: ${e.javaClass.simpleName}: ${e.message}"
                    }
                }
                Mono.just(CallToolResult.builder().addTextContent(text).isError(true).build())
            }

    private companion object {
        /** How long one chat list serves the tool calls that follow it. */
        const val INDEX_TTL_SECONDS = 120L
        /** Minimum gap between fresh sessions opened only to read the full chat list. */
        const val FULL_SNAPSHOT_INTERVAL_SECONDS = 600L
    }
}
