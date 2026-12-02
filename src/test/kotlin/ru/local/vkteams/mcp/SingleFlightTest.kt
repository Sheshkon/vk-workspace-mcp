package ru.local.vkteams.mcp

import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SingleFlightTest {

    @Test
    fun `parallel callers share one load`() {
        val flight = SingleFlight<String>()
        val loads = AtomicInteger()
        val gate = Sinks.one<String>()
        val load = { loads.incrementAndGet(); gate.asMono() }

        val results = Flux.range(1, 5).flatMap { flight.share(load) }.collectList().toFuture()
        gate.tryEmitValue("session")

        assertEquals(List(5) { "session" }, results.get())
        assertEquals(1, loads.get())
    }

    @Test
    fun `a finished load is not reused`() {
        val flight = SingleFlight<Int>()
        val loads = AtomicInteger()
        val load = { Mono.fromCallable { loads.incrementAndGet() } }

        assertEquals(1, flight.share(load).block())
        assertEquals(2, flight.share(load).block())
    }

    @Test
    fun `an error is shared and then cleared`() {
        val flight = SingleFlight<Int>()
        val loads = AtomicInteger()
        assertFailsWith<IllegalStateException> {
            flight.share { loads.incrementAndGet(); Mono.error(IllegalStateException("430")) }.block()
        }
        assertEquals(7, flight.share { Mono.just(7) }.block())
        assertEquals(1, loads.get())
    }
}
