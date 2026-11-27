package ru.local.vkteams.mcp

import org.springframework.boot.context.properties.ConfigurationProperties
import java.nio.file.Path
import java.time.ZoneId

@ConfigurationProperties("vkteams")
data class VkTeamsProperties(
    /** Host the VK Teams web/desktop client is opened on; serves `/myteam-config.json` (on-premise). */
    val host: String = "",
    /** API host and version set by hand when the host serves no `myteam-config.json` (public VK WorkSpace cloud). */
    val apiHost: String = "",
    val apiVersion: Int? = null,
    /** The e-mail the one-time code is sent to. */
    val email: String,
    /** Developer id sent as `devId`/`k`; the desktop client's public one by default. */
    val devId: String = "ic1DcTU-u6i6jrDP",
    /** Local JSON file with the user session. */
    val sessionFile: Path,
    val maxConcurrentRequests: Int = 4,
    val historyPageSize: Int = 50,
    val zone: ZoneId = ZoneId.systemDefault(),
)
