package ru.local.vkteams.mcp

import com.fasterxml.jackson.databind.JsonNode
import org.slf4j.LoggerFactory
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientResponseException
import reactor.core.publisher.Mono
import java.time.Instant
import java.util.UUID

/**
 * Read-only calls to the VK Teams client API on behalf of the signed-in user.
 *
 * Quirks hidden here: the `/api/v<N>` prefix; errors that arrive as HTTP 200 with the status inside
 * (`status.code` for rapi, `response.statusCode` for the event stream); `200xx` meaning success;
 * an expired `aimsid` (rapi `40200`, wim `401`) renewed once from the long-term token.
 */
@Component
class VkTeamsClient(
    private val webClient: WebClient,
    private val sessions: VkTeamsSessionProvider,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** `POST /rapi/<method>` with `{reqId, aimsid, params}`; returns `results`. */
    fun rapi(method: String, params: Map<String, Any?>): Mono<JsonNode> = withSession { session ->
        val body = mapOf(
            "reqId" to "${UUID.randomUUID().toString().take(12)}-${Instant.now().epochSecond}",
            "aimsid" to session.aimsid,
            "params" to params,
        )
        webClient.post()
            .uri("${session.base}/rapi/$method")
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(body)
            .retrieve()
            .bodyToMono(JsonNode::class.java)
            .onErrorMap { transportError(it) }
            .flatMap { json ->
                val code = json.path("status").path("code").asInt(-1)
                log.debug("rapi {} -> {}", method, code)
                when {
                    code / 100 == 200 -> Mono.just(json.path("results"))
                    code == 40200 -> Mono.error(Expired())
                    code == 40001 -> Mono.error(VkTeamsException(ErrorKind.API_ERROR, "VK Teams refused $method (40001)"))
                    code == 40400 || code == 40401 -> Mono.error(VkTeamsException(ErrorKind.API_ERROR, "VK Teams: not found ($method)"))
                    code >= 50000 -> Mono.error(VkTeamsException(ErrorKind.UNAVAILABLE, "VK Teams server error on $method ($code)"))
                    else -> Mono.error(VkTeamsException(ErrorKind.API_ERROR, "VK Teams $method failed: $code ${reason(json)}"))
                }
            }
    }

    /**
     * Events replayed from the session's stored `fetchBaseURL` without moving it: the chat list
     * (`buddylist`) and recent dialogs (`histDlgState`). The first batch is the state at session start;
     * the batches after it carry what happened since, so the stream is followed a few batches on.
     */
    fun snapshotEvents(): Mono<List<JsonNode>> = withSession { session ->
        if (session.fetchBaseUrl.isEmpty()) {
            return@withSession Mono.error<List<JsonNode>>(Expired())
        }
        poll(session.fetchBaseUrl).flatMap { first ->
            val events = first.path("events").toMutableList()
            follow(first.path("fetchBaseURL").asText(""), events, SNAPSHOT_FOLLOW).then(Mono.fromSupplier { events.toList() })
        }
    }

    private fun follow(url: String, into: MutableList<JsonNode>, left: Int): Mono<Void> {
        if (url.isEmpty() || left == 0) return Mono.empty()
        return poll(url)
            .onErrorResume(VkTeamsException::class.java) { Mono.empty() } // a partial snapshot still stands
            .flatMap { data ->
                val more = data.path("events").toList()
                if (more.isEmpty()) return@flatMap Mono.empty<Void>()
                into.addAll(more)
                val next = data.path("fetchBaseURL").asText("")
                if (next == url) Mono.empty() else follow(next, into, left - 1)
            }
    }

    /** One poll of the event stream; the URL carries the aimsid and is never logged. */
    private fun poll(fetchUrl: String): Mono<JsonNode> {
        val sep = if ('?' in fetchUrl) "&" else "?"
        return webClient.get()
            .uri("$fetchUrl${sep}f=json&timeout=1")
            .retrieve()
            .bodyToMono(JsonNode::class.java)
            .onErrorMap { transportError(it) }
            .flatMap { json ->
                val resp = json.path("response")
                when (val code = resp.path("statusCode").asInt(-1)) {
                    200 -> Mono.just(resp.path("data"))
                    401 -> Mono.error(Expired())
                    else -> Mono.error(VkTeamsException(ErrorKind.UNAVAILABLE, "VK Teams event stream answered $code"))
                }
            }
    }

    /** Runs `call` with the current session; on an expired `aimsid` renews once and runs it again. */
    private fun <T : Any> withSession(call: (VkTeamsSession) -> Mono<T>): Mono<T> =
        sessions.require().flatMap { session ->
            call(session).onErrorResume(Expired::class.java) {
                log.info("VK Teams session is stale, renewing")
                sessions.renew(session).flatMap { renewed ->
                    call(renewed).onErrorMap(Expired::class.java) {
                        VkTeamsException(ErrorKind.SESSION_EXPIRED, "VK Teams rejected the renewed session; sign in again")
                    }
                }
            }
        }

    private fun transportError(e: Throwable): Throwable = when (e) {
        is VkTeamsException, is Expired -> e
        is WebClientResponseException -> when {
            e.statusCode.value() == 429 -> VkTeamsException(ErrorKind.UNAVAILABLE, "VK Teams is throttling requests (429); try again later")
            e.statusCode.value() == 401 -> Expired()
            else -> VkTeamsException(ErrorKind.UNAVAILABLE, "VK Teams answered HTTP ${e.statusCode.value()}")
        }
        else -> VkTeamsException(ErrorKind.UNAVAILABLE, "VK Teams request failed: ${e.javaClass.simpleName}")
    }

    private fun reason(json: JsonNode): String =
        json.path("status").path("reason").asText("").split(Regex("\\s+")).joinToString(" ").take(160)

    /** The aimsid is no longer valid. */
    private class Expired : RuntimeException("session expired", null, false, false)

    companion object {
        const val SNAPSHOT_FOLLOW = 20
    }
}
