package ru.local.vkteams.mcp

import reactor.core.publisher.Mono
import java.util.concurrent.atomic.AtomicReference

/**
 * At most one `load` runs at a time: callers arriving while it runs share its result (or error) instead of starting
 * their own. Used where parallel duplicates hurt, e.g. `startSession`, which VK Teams rate-limits with 430.
 */
class SingleFlight<T : Any> {
    private val inFlight = AtomicReference<Mono<T>?>(null)

    fun share(load: () -> Mono<T>): Mono<T> = Mono.defer {
        inFlight.get()?.let { return@defer it }
        val self = AtomicReference<Mono<T>>()
        val fresh = Mono.defer(load)
            .doFinally { inFlight.compareAndSet(self.get(), null) }
            .cache()
        self.set(fresh)
        // Lost the race: join the load another caller has just started.
        inFlight.compareAndExchange(null, fresh) ?: fresh
    }
}
