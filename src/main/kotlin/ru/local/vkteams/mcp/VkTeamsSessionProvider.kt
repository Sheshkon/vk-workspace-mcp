package ru.local.vkteams.mcp

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.EnumSet
import java.util.concurrent.atomic.AtomicReference

enum class ErrorKind { NOT_AUTHORIZED, SESSION_EXPIRED, API_ERROR, UNAVAILABLE }

class VkTeamsException(val kind: ErrorKind, message: String) : RuntimeException(message)

/** One user's VK Teams session. Everything but the host is a secret or personal data: never log it. */
data class VkTeamsSession(
    val apiHost: String,
    val apiVersion: Int,
    val login: String,
    val tokenA: String,
    val sessionKey: String,
    val timeOffset: Long,
    val deviceId: String,
    val aimsid: String = "",
    val fetchBaseUrl: String = "",
    val mySn: String = "",
    val myName: String = "",
    /** The server refused to renew from the token: the user has to sign in again. */
    val expired: Boolean = false,
) {
    @get:JsonIgnore
    val base: String get() = "https://$apiHost/api/v$apiVersion"

    override fun toString(): String = "VkTeamsSession(apiHost=$apiHost, apiVersion=$apiVersion, expired=$expired)"
}

/** Keeps the session in memory and in a local JSON file readable by its owner only. */
@Component
class VkTeamsSessionProvider(
    private val properties: VkTeamsProperties,
    private val objectMapper: ObjectMapper,
    private val authClient: VkTeamsAuthClient,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val current = AtomicReference<VkTeamsSession?>(load())

    fun current(): VkTeamsSession? = current.get()

    /** The usable session, or an error telling the user to sign in. */
    fun require(): Mono<VkTeamsSession> = Mono.defer {
        val s = current.get()
        when {
            s == null -> Mono.error(VkTeamsException(ErrorKind.NOT_AUTHORIZED, "Not signed in: POST /auth/request-code, then POST /auth/confirm-code"))
            s.expired -> Mono.error(VkTeamsException(ErrorKind.SESSION_EXPIRED, "The VK Teams session has expired: sign in again via /auth/request-code"))
            s.aimsid.isEmpty() -> renew(s)
            else -> Mono.just(s)
        }
    }

    /**
     * A new `aimsid` from the long-term token for the session the caller saw as `stale`.
     * If another call renewed it meanwhile, that newer session is returned without a second `startSession`;
     * parallel callers share one `startSession` in flight.
     */
    fun renew(stale: VkTeamsSession): Mono<VkTeamsSession> = Mono.defer {
        val now = current.get()
        if (now != null && !now.expired && now.aimsid.isNotEmpty() && now.aimsid != stale.aimsid) {
            return@defer Mono.just(now)
        }
        renewals.share { startSession(stale) }
    }

    private val renewals = SingleFlight<VkTeamsSession>()

    /** A fresh `aimsid` (and event stream position) for the stored session: exactly one `startSession`. */
    fun renewCurrent(): Mono<VkTeamsSession> = Mono.defer {
        val s = current.get()
        when {
            s == null -> require()
            s.expired -> require()
            else -> renewals.share { startSession(s) }
        }
    }

    private fun startSession(stale: VkTeamsSession): Mono<VkTeamsSession> =
        authClient.startSession(stale)
            .flatMap { store(it) }
            .onErrorResume(VkTeamsException::class.java) { e ->
                val signedInAgain = current.get()?.let { it.tokenA != stale.tokenA } ?: false
                if (e.kind == ErrorKind.SESSION_EXPIRED && !signedInAgain) {
                    log.warn("VK Teams refused to renew the session: the user has to sign in again")
                    store(stale.copy(aimsid = "", fetchBaseUrl = "", expired = true)).then(Mono.error(e))
                } else {
                    // Transient (rate limit, 5xx), or the user signed in again meanwhile: keep the stored session.
                    Mono.error(e)
                }
            }

    fun store(session: VkTeamsSession): Mono<VkTeamsSession> =
        Mono.fromCallable {
            current.set(session)
            write(session)
            session
        }.subscribeOn(Schedulers.boundedElastic())

    private fun load(): VkTeamsSession? {
        val path = properties.sessionFile
        if (!Files.exists(path)) return null
        return runCatching { objectMapper.readValue(Files.readAllBytes(path), VkTeamsSession::class.java) }
            .onSuccess { log.info("Loaded VK Teams session from {} ({})", path, it) }
            .onFailure { log.warn("Session file {} could not be read: {}", path, it.message) }
            .getOrNull()
    }

    private fun write(session: VkTeamsSession) {
        val path = properties.sessionFile.toAbsolutePath()
        Files.createDirectories(path.parent)
        val tmp = path.resolveSibling(path.fileName.toString() + ".tmp")
        Files.write(tmp, objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(session))
        restrictToOwner(tmp)
        Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    /** `rw-------` on POSIX; on Windows an ACL with the owner as the only principal. */
    private fun restrictToOwner(path: Path) {
        if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
            return
        }
        val acl = Files.getFileAttributeView(path, AclFileAttributeView::class.java) ?: return
        val ownerOnly = AclEntry.newBuilder()
            .setType(AclEntryType.ALLOW)
            .setPrincipal(acl.owner)
            .setPermissions(EnumSet.allOf(AclEntryPermission::class.java))
            .build()
        acl.acl = listOf(ownerOnly)
    }
}
