package ru.local.vkteams.mcp

import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import reactor.core.publisher.Mono

/** First-time sign-in over plain HTTP on localhost: request the e-mailed code, confirm it, check the state. */
@RestController
@RequestMapping("/auth")
class AuthController(
    private val properties: VkTeamsProperties,
    private val authClient: VkTeamsAuthClient,
    private val sessions: VkTeamsSessionProvider,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    data class ConfirmRequest(val code: String?)

    @PostMapping("/request-code")
    fun requestCode(): Mono<Map<String, Any?>> =
        authClient.discover()
            .flatMap { inst -> authClient.requestCode(inst).thenReturn(inst) }
            .map { inst ->
                log.info("One-time code requested from {}", inst.apiHost)
                mapOf("status" to "code_sent", "email" to properties.email, "apiHost" to inst.apiHost, "apiVersion" to inst.apiVersion)
            }

    @PostMapping("/confirm-code")
    fun confirmCode(@RequestBody body: ConfirmRequest): Mono<Map<String, Any?>> =
        authClient.discover()
            .flatMap { inst -> authClient.confirmCode(inst, body.code.orEmpty()) }
            .flatMap { sessions.store(it) }
            .map { s ->
                log.info("Signed in to VK Teams; session stored in {}", properties.sessionFile)
                mapOf("status" to "authorized", "user" to s.mySn, "name" to s.myName)
            }

    @GetMapping("/status")
    fun status(): Map<String, Any?> {
        val s = sessions.current()
        return mapOf(
            "authorized" to (s != null && !s.expired),
            "expired" to (s?.expired ?: false),
            "email" to properties.email,
            "host" to properties.host,
            "apiHost" to s?.apiHost,
            "apiVersion" to s?.apiVersion,
            "user" to s?.mySn,
            "name" to s?.myName,
            "sessionFile" to properties.sessionFile.toString(),
        )
    }

    @ExceptionHandler(VkTeamsException::class)
    fun onVkTeamsError(e: VkTeamsException): ResponseEntity<Map<String, String?>> {
        val status = when (e.kind) {
            ErrorKind.NOT_AUTHORIZED, ErrorKind.SESSION_EXPIRED -> HttpStatus.UNAUTHORIZED
            ErrorKind.API_ERROR -> HttpStatus.BAD_REQUEST
            ErrorKind.UNAVAILABLE -> HttpStatus.BAD_GATEWAY
        }
        return ResponseEntity.status(status).body(mapOf("error" to e.kind.name, "message" to e.message))
    }
}
