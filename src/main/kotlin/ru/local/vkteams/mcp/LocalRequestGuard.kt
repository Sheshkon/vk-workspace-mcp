package ru.local.vkteams.mcp

import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebFilterChain
import reactor.core.publisher.Mono
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Guards `/mcp` and the `/auth` endpoints, which act as the signed-in VK Teams user, against callers other than local MCP clients:
 *  - `Host` must be a local name ([VkTeamsProperties.allowedHosts]): defeats DNS rebinding from a web page;
 *  - a request with an `Origin` (i.e. from a browser) must come from [VkTeamsProperties.allowedOrigins];
 *  - with [VkTeamsProperties.accessToken] set, `Authorization: Bearer <token>` is required, which also covers
 *    other OS users of the machine and a port published beyond 127.0.0.1.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class LocalRequestGuard(properties: VkTeamsProperties) : WebFilter {
    private val log = LoggerFactory.getLogger(javaClass)
    private val hosts = properties.allowedHosts.map(::normalizeHost).filter { it.isNotEmpty() }.toSet()
    private val origins = properties.allowedOrigins.map(::normalizeOrigin).filter { it.isNotEmpty() }.toSet()
    private val token = properties.accessToken.trim().toByteArray(StandardCharsets.UTF_8)

    /**
     * In Docker the server listens on all interfaces and relies on the port being published on 127.0.0.1 only.
     * The `Host` check does not stop a direct connection from another machine; only the access token does.
     */
    @EventListener(ApplicationReadyEvent::class)
    fun warnIfExposed(event: ApplicationReadyEvent) {
        val address = event.applicationContext.environment.getProperty("server.address").orEmpty()
        val loopback = address.isNotEmpty() && runCatching { InetAddress.getByName(address).isLoopbackAddress }.getOrDefault(false)
        if (!loopback && token.isEmpty()) {
            log.warn(
                "Listening on {} without vkteams.access-token: publish the port on 127.0.0.1 only " +
                    "(docker -p 127.0.0.1:8765:8765) or set VKTEAMS_ACCESS_TOKEN",
                address.ifEmpty { "all interfaces" },
            )
        }
    }

    override fun filter(exchange: ServerWebExchange, chain: WebFilterChain): Mono<Void> {
        val headers = exchange.request.headers
        val host = headers.host?.hostString?.let(::normalizeHost)
        if (host == null || host !in hosts) {
            return refuse(exchange, HttpStatus.FORBIDDEN, "FORBIDDEN_HOST", "Host is not allowed; use http://127.0.0.1:<port>")
        }
        val origin = headers.origin
        if (origin != null && normalizeOrigin(origin) !in origins) {
            return refuse(exchange, HttpStatus.FORBIDDEN, "FORBIDDEN_ORIGIN", "Browser origin is not allowed (vkteams.allowed-origins)")
        }
        if (token.isNotEmpty() && !bearerMatches(headers.getFirst(HttpHeaders.AUTHORIZATION))) {
            return refuse(exchange, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Authorization: Bearer <vkteams.access-token> is required")
        }
        return chain.filter(exchange)
    }

    private fun bearerMatches(header: String?): Boolean {
        if (header == null || !header.startsWith(BEARER, ignoreCase = true)) return false
        val given = header.substring(BEARER.length).trim().toByteArray(StandardCharsets.UTF_8)
        return MessageDigest.isEqual(given, token) // constant time: no timing oracle on the token
    }

    private fun refuse(exchange: ServerWebExchange, status: HttpStatus, code: String, message: String): Mono<Void> {
        // The rejected values are attacker-controlled: log only what was refused and where.
        log.warn("Refused {} {}: {}", exchange.request.method, exchange.request.path.value(), code)
        val response = exchange.response
        response.statusCode = status
        response.headers.contentType = MediaType.APPLICATION_JSON
        if (status == HttpStatus.UNAUTHORIZED) response.headers.set(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
        val body = """{"error":"$code","message":"$message"}""".toByteArray(StandardCharsets.UTF_8)
        return response.writeWith(Mono.just(response.bufferFactory().wrap(body)))
    }

    private companion object {
        const val BEARER = "Bearer "

        /** `[::1]` -> `::1`, `LocalHost.` -> `localhost`. */
        fun normalizeHost(value: String): String = value.trim().removePrefix("[").removeSuffix("]").removeSuffix(".").lowercase()

        fun normalizeOrigin(value: String): String = value.trim().trimEnd('/').lowercase()
    }
}
