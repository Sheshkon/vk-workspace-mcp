package ru.local.vkteams.mcp

import io.netty.channel.ChannelOption
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.ConfigurationPropertiesScan
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import org.springframework.http.client.reactive.ReactorClientHttpConnector
import org.springframework.web.reactive.function.client.WebClient
import reactor.netty.http.client.HttpClient
import reactor.netty.resources.ConnectionProvider
import java.time.Duration

@SpringBootApplication
@ConfigurationPropertiesScan
class VkWorkspaceMcpApplication {

    /**
     * The only HTTP client that talks to VK Teams. The connection pool caps how many requests
     * run in parallel; everything above the cap waits in the pool queue.
     */
    @Bean
    fun vkTeamsWebClient(properties: VkTeamsProperties, builder: WebClient.Builder): WebClient {
        val pool = ConnectionProvider.builder("vkteams")
            .maxConnections(properties.maxConcurrentRequests)
            .pendingAcquireMaxCount(-1)
            .pendingAcquireTimeout(Duration.ofMinutes(2))
            .build()
        val http = HttpClient.create(pool)
            .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10_000)
            .responseTimeout(Duration.ofSeconds(60))
            .followRedirect(false)
        return builder
            .clientConnector(ReactorClientHttpConnector(http))
            .codecs { it.defaultCodecs().maxInMemorySize(16 * 1024 * 1024) }
            .build()
    }
}

fun main(args: Array<String>) {
    runApplication<VkWorkspaceMcpApplication>(*args)
}
