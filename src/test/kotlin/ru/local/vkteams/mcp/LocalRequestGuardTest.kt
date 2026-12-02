package ru.local.vkteams.mcp

import org.springframework.http.HttpStatus
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.web.server.WebFilterChain
import reactor.core.publisher.Mono
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalRequestGuardTest {

    private fun props(token: String = "", origins: List<String> = emptyList()) =
        VkTeamsProperties(email = "user@example.com", sessionFile = Path.of("session.json"), accessToken = token, allowedOrigins = origins)

    /** Runs the guard; returns whether the request reached the handler and the response status. */
    private fun call(guard: LocalRequestGuard, vararg headers: Pair<String, String>): Pair<Boolean, HttpStatus?> {
        val request = MockServerHttpRequest.post("/mcp").apply { headers.forEach { (k, v) -> header(k, v) } }.build()
        val exchange = MockServerWebExchange.from(request)
        var passed = false
        guard.filter(exchange, WebFilterChain { passed = true; Mono.empty() }).block()
        return passed to exchange.response.statusCode?.let { HttpStatus.valueOf(it.value()) }
    }

    @Test
    fun `local hosts pass with any port`() {
        val guard = LocalRequestGuard(props())
        for (host in listOf("127.0.0.1:8765", "localhost:8765", "LOCALHOST", "[::1]:9000", "127.0.0.1")) {
            assertTrue(call(guard, "Host" to host).first, host)
        }
    }

    @Test
    fun `DNS rebinding host is refused`() {
        val (passed, status) = call(LocalRequestGuard(props()), "Host" to "evil.example.com:8765")
        assertFalse(passed)
        assertEquals(HttpStatus.FORBIDDEN, status)
    }

    @Test
    fun `missing host is refused`() {
        assertFalse(call(LocalRequestGuard(props())).first)
    }

    @Test
    fun `browser origin is refused unless allowed`() {
        val local = "Host" to "127.0.0.1:8765"
        assertFalse(call(LocalRequestGuard(props()), local, "Origin" to "http://evil.example.com").first)
        assertFalse(call(LocalRequestGuard(props()), local, "Origin" to "null").first)
        val guard = LocalRequestGuard(props(origins = listOf("http://localhost:6274/")))
        assertTrue(call(guard, local, "Origin" to "http://localhost:6274").first)
        assertFalse(call(guard, local, "Origin" to "http://localhost:3000").first)
    }

    @Test
    fun `token is required when configured`() {
        val guard = LocalRequestGuard(props(token = "s3cret"))
        val local = "Host" to "127.0.0.1:8765"
        assertEquals(false to HttpStatus.UNAUTHORIZED, call(guard, local))
        assertEquals(false to HttpStatus.UNAUTHORIZED, call(guard, local, "Authorization" to "Bearer wrong"))
        assertTrue(call(guard, local, "Authorization" to "Bearer s3cret").first)
        assertTrue(call(guard, local, "Authorization" to "bearer s3cret").first)
    }
}
