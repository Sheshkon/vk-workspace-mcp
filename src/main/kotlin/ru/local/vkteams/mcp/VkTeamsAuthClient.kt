package ru.local.vkteams.mcp

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.util.LinkedMultiValueMap
import org.springframework.web.reactive.function.BodyInserters
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Mono
import java.net.URI
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Where the VK Teams API lives, as `GET https://<host>/myteam-config.json` describes it. */
data class VkTeamsInstallation(val apiHost: String, val apiVersion: Int)

/**
 * Sign-in by the one-time code VK Teams e-mails, as the desktop client does it:
 *  1. `clientLogin s=<email> pwd=none tokenType=otp_via_email` -> 200 with an empty token: the code is sent.
 *  2. `clientLogin s=<email> pwd=<CODE>` -> `token.a`, `sessionSecret`, `hostTime`.
 *  3. `startSession` signed with HMAC(sessionKey) -> `aimsid`, `fetchBaseURL`, `myInfo`.
 * Step 2 must NOT send `tokenType=otp_via_email` again: that would e-mail a new code and burn the typed one.
 */
@Component
class VkTeamsAuthClient(
    private val properties: VkTeamsProperties,
    private val webClient: WebClient,
    private val objectMapper: ObjectMapper,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** The API location: from `vkteams.api-host`/`api-version` when set, otherwise from `myteam-config.json`. */
    fun discover(): Mono<VkTeamsInstallation> {
        if (properties.apiHost.isNotBlank() && properties.apiVersion != null) {
            return Mono.just(VkTeamsInstallation(properties.apiHost.trim(), properties.apiVersion))
        }
        if (properties.host.isBlank()) {
            return Mono.error(VkTeamsException(ErrorKind.UNAVAILABLE, "Set vkteams.host (on-premise) or vkteams.api-host and vkteams.api-version (cloud)"))
        }
        return webClient.get()
            .uri("https://${properties.host}/myteam-config.json")
            .retrieve()
            .bodyToMono(String::class.java)
            .onErrorMap { VkTeamsException(ErrorKind.UNAVAILABLE, "VK Teams server ${properties.host} did not answer: ${it.message}") }
            .map { body ->
                val cfg = runCatching { objectMapper.readTree(body) }.getOrNull()
                    ?: throw VkTeamsException(ErrorKind.UNAVAILABLE, "${properties.host} serves no myteam-config.json; for the public VK WorkSpace cloud set vkteams.api-host and vkteams.api-version")
                val version = cfg.path("api-version").takeIf { it.isInt }?.intValue()
                val mainApi = cfg.path("api-urls").path("main-api").takeIf { it.isTextual }?.textValue()
                if (version == null || mainApi == null) {
                    throw VkTeamsException(ErrorKind.UNAVAILABLE, "${properties.host}: myteam-config.json has no api-version or api-urls.main-api")
                }
                val host = URI(mainApi).host
                    ?: throw VkTeamsException(ErrorKind.UNAVAILABLE, "${properties.host}: api-urls.main-api is not a URL")
                log.info("VK Teams installation: api host {}, api version {}", host, version)
                VkTeamsInstallation(host, version)
            }
    }

    fun requestCode(inst: VkTeamsInstallation): Mono<Void> =
        clientLogin(inst, mapOf("pwd" to "none", "tokenType" to "otp_via_email"))
            .flatMap { resp ->
                if (resp.path("statusCode").asInt() == 200) Mono.empty()
                else Mono.error(VkTeamsException(ErrorKind.API_ERROR, "VK Teams did not send a code: ${statusText(resp)}"))
            }

    /** Exchanges the e-mailed code for a long-term token and opens the first session. */
    fun confirmCode(inst: VkTeamsInstallation, rawCode: String): Mono<VkTeamsSession> {
        val code = rawCode.filterNot { it.isWhitespace() }.uppercase()
        if (code.isEmpty()) return Mono.error(VkTeamsException(ErrorKind.API_ERROR, "The code is empty"))
        return clientLogin(inst, mapOf("pwd" to code)).flatMap { resp ->
            val data = resp.path("data")
            val tokenA = data.path("token").path("a").asText("")
            val secret = data.path("sessionSecret").asText("")
            if (resp.path("statusCode").asInt() != 200 || tokenA.isEmpty() || secret.isEmpty()) {
                return@flatMap Mono.error<VkTeamsSession>(
                    VkTeamsException(
                        ErrorKind.API_ERROR,
                        "The code was not accepted (${statusText(resp)}). No new code was sent; check the latest e-mail.",
                    )
                )
            }
            val hostTime = data.path("hostTime").asLong(Instant.now().epochSecond)
            val session = VkTeamsSession(
                apiHost = inst.apiHost,
                apiVersion = inst.apiVersion,
                login = properties.email,
                tokenA = tokenA,
                sessionKey = deriveSessionKey(code, secret),
                timeOffset = hostTime - Instant.now().epochSecond,
                deviceId = UUID.randomUUID().toString().replace("-", ""),
                mySn = data.path("loginId").asText(properties.email),
            )
            startSession(session)
        }
    }

    /** `startSession` from the long-term token: a new `aimsid` without asking the user. */
    fun startSession(session: VkTeamsSession): Mono<VkTeamsSession> {
        val url = "${session.base}/wim/aim/startSession"
        val params = sortedMapOf(
            "a" to session.tokenA,
            "f" to "json",
            "k" to properties.devId,
            "ts" to (Instant.now().epochSecond + session.timeOffset).toString(),
            "view" to "online",
            "events" to START_EVENTS,
            "clientName" to "VKTeams",
            "language" to "ru-RU",
            "deviceId" to session.deviceId,
            "sessionTimeout" to "2592000",
            "rawMsg" to "0",
            "mobile" to "0",
            "includePresenceFields" to "aimId,displayId,friendly,state,userType,statusMsg",
        )
        params["sig_sha256"] = sign("POST", url, params, session.sessionKey)
        return postForm(url, params).flatMap { resp ->
            val code = resp.path("statusCode").asInt()
            if (code != 200) {
                log.info("startSession refused with status {}", code)
                // 429/430 are rate limits, not a revoked token: marking the session expired would force a new code.
                val kind = if (code >= 500 || code == 429 || code == 430) ErrorKind.UNAVAILABLE else ErrorKind.SESSION_EXPIRED
                return@flatMap Mono.error<VkTeamsSession>(VkTeamsException(kind, "startSession refused: ${statusText(resp)}"))
            }
            val d = resp.path("data")
            val aimsid = d.path("aimsid").asText("")
            if (aimsid.isEmpty()) {
                return@flatMap Mono.error<VkTeamsSession>(VkTeamsException(ErrorKind.UNAVAILABLE, "startSession answered without aimsid"))
            }
            Mono.just(
                session.copy(
                    aimsid = aimsid,
                    fetchBaseUrl = d.path("fetchBaseURL").asText(session.fetchBaseUrl),
                    mySn = d.path("myInfo").path("aimId").asText(session.mySn),
                    myName = d.path("myInfo").path("friendly").asText(session.myName),
                    expired = false,
                )
            )
        }
    }

    private fun clientLogin(inst: VkTeamsInstallation, form: Map<String, String>): Mono<JsonNode> =
        postForm(
            "https://${inst.apiHost}/api/v${inst.apiVersion}/wim/auth/clientLogin",
            mapOf(
                "f" to "json",
                "idType" to "ICQ",
                "clientName" to "VKTeams",
                "devId" to properties.devId,
                "s" to properties.email.trim(),
            ) + form,
        )

    /** POSTs a form and returns `response` of the wim envelope. The body is never logged: it may carry tokens. */
    private fun postForm(url: String, form: Map<String, String>): Mono<JsonNode> {
        val body = LinkedMultiValueMap<String, String>().apply { form.forEach { (k, v) -> add(k, v) } }
        return webClient.post()
            .uri(url)
            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
            .body(BodyInserters.fromFormData(body))
            .retrieve()
            .bodyToMono(JsonNode::class.java)
            .onErrorMap { VkTeamsException(ErrorKind.UNAVAILABLE, "VK Teams request failed: ${it.javaClass.simpleName}") }
            .map { it.path("response") }
    }

    private fun statusText(resp: JsonNode): String =
        "${resp.path("statusCode").asText("?")} ${resp.path("statusText").asText("")}".trim()

    companion object {
        const val START_EVENTS =
            "myInfo,presence,buddylist,typing,dataIM,userAddedToBuddyList,mchat,hist,hiddenChat,diff,permitDeny,imState,notification,apps"

        /** `sessionKey = b64(HMAC-SHA256(key = code, msg = sessionSecret))`. */
        fun deriveSessionKey(code: String, sessionSecret: String): String = hmacBase64(code, sessionSecret)

        /** `sig_sha256 = b64(HMAC-SHA256(key = sessionKey, msg = METHOD&pct(url)&pct(sorted query)))`. */
        fun sign(method: String, url: String, params: Map<String, String>, sessionKey: String): String {
            val query = params.toSortedMap().entries.joinToString("&") { (k, v) -> "$k=${pct(v)}" }
            return hmacBase64(sessionKey, "$method&${pct(url)}&${pct(query)}")
        }

        private fun hmacBase64(key: String, message: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
            return Base64.getEncoder().encodeToString(mac.doFinal(message.toByteArray(StandardCharsets.UTF_8)))
        }

        /** Percent-encoding with nothing reserved, like Python's `quote(value, safe="")`. */
        fun pct(value: String): String {
            val sb = StringBuilder()
            for (b in value.toByteArray(StandardCharsets.UTF_8)) {
                val c = b.toInt() and 0xff
                val ch = c.toChar()
                val unreserved = (c < 128 && ch.isLetterOrDigit()) || ch == '_' || ch == '.' || ch == '-' || ch == '~'
                if (unreserved) sb.append(ch) else sb.append('%').append("%02X".format(c))
            }
            return sb.toString()
        }
    }
}
