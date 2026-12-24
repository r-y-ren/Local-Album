package com.renyxin.localalbum.core.storage

import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmbPriorityPermitGateTest {

    @Test
    fun backgroundSaturation_capsAt4Of8_andInteractiveAcquiresImmediately() = runBlocking {
        val gate = PriorityPermitGate(totalPermits = 8, interactiveReservedPermits = 4, prefetchInteractiveHeadroom = 2)
        assertEquals(8, gate.maxInteractive)
        assertEquals(4, gate.maxBackground)
        assertEquals(6, gate.maxPrefetch)

        val releaseBg = CompletableDeferred<Unit>()
        val peakBg = AtomicInteger(0)
        val runningBg = AtomicInteger(0)
        val bgJobs = (1..10).map {
            launch(Dispatchers.Default) {
                gate.acquire(SmbIoPriority.BACKGROUND)
                try {
                    val current = runningBg.incrementAndGet()
                    peakBg.accumulateAndGet(current, ::maxOf)
                    releaseBg.await()
                } finally {
                    runningBg.decrementAndGet()
                    gate.release(SmbIoPriority.BACKGROUND)
                }
            }
        }

        // Wait until background hits its 4-permit ceiling.
        withTimeout(2_000L) {
            while (runningBg.get() < 4) delay(10L)
        }
        delay(50L)
        assertEquals(4, peakBg.get())
        assertEquals(4, gate.activeTotalCount())

        // Interactive request acquires immediately without waiting for background release.
        withTimeout(1_000L) {
            gate.acquire(SmbIoPriority.INTERACTIVE)
            gate.release(SmbIoPriority.INTERACTIVE)
        }

        releaseBg.complete(Unit)
        bgJobs.forEach { it.join() }
        assertEquals(0, gate.activeTotalCount())
    }

    @Test
    fun wakeupOrder_strictlyInteractiveBeforePrefetchBeforeBackground() = runBlocking {
        val gate = PriorityPermitGate(totalPermits = 2, interactiveReservedPermits = 1, prefetchInteractiveHeadroom = 1)
        gate.acquire(SmbIoPriority.INTERACTIVE)
        gate.acquire(SmbIoPriority.INTERACTIVE)

        val order = Collections.synchronizedList(mutableListOf<String>())
        val bgWaiter = launch(start = CoroutineStart.UNDISPATCHED) {
            gate.acquire(SmbIoPriority.BACKGROUND)
            order += "BACKGROUND"
            gate.release(SmbIoPriority.BACKGROUND)
        }
        val prefetchWaiter = launch(start = CoroutineStart.UNDISPATCHED) {
            gate.acquire(SmbIoPriority.PREFETCH)
            order += "PREFETCH"
            gate.release(SmbIoPriority.PREFETCH)
        }
        val interactiveWaiter = launch(start = CoroutineStart.UNDISPATCHED) {
            gate.acquire(SmbIoPriority.INTERACTIVE)
            order += "INTERACTIVE"
            gate.release(SmbIoPriority.INTERACTIVE)
        }

        gate.release(SmbIoPriority.INTERACTIVE)
        gate.release(SmbIoPriority.INTERACTIVE)

        interactiveWaiter.join()
        prefetchWaiter.join()
        bgWaiter.join()

        assertEquals(listOf("INTERACTIVE", "PREFETCH", "BACKGROUND"), order)
        assertEquals(0, gate.activeTotalCount())
    }

    @Test
    fun cancellingQueuedWaiters_neverLeaksPermits() = runBlocking {
        val gate = PriorityPermitGate(totalPermits = 4, interactiveReservedPermits = 2, prefetchInteractiveHeadroom = 1)
        repeat(4) { gate.acquire(SmbIoPriority.INTERACTIVE) }

        val cancelledJobs = (1..6).map { idx ->
            val prio = when (idx % 3) {
                0 -> SmbIoPriority.INTERACTIVE
                1 -> SmbIoPriority.PREFETCH
                else -> SmbIoPriority.BACKGROUND
            }
            launch(start = CoroutineStart.UNDISPATCHED) {
                gate.acquire(prio)
            }
        }
        cancelledJobs.forEach { it.cancel() }
        cancelledJobs.forEach { it.join() }

        repeat(4) { gate.release(SmbIoPriority.INTERACTIVE) }
        assertEquals(0, gate.activeTotalCount())

        // All 4 permits remain acquirable cleanly.
        coroutineScope {
            val reacquired = (1..4).map {
                async {
                    gate.acquire(SmbIoPriority.INTERACTIVE)
                }
            }
            reacquired.forEach { it.await() }
        }
        assertEquals(4, gate.activeTotalCount())
        repeat(4) { gate.release(SmbIoPriority.INTERACTIVE) }
    }

    @Test
    fun smallPools_clampSafelyWithoutDeadlock() = runBlocking {
        for (total in listOf(1, 2)) {
            val gate = PriorityPermitGate(
                totalPermits = total,
                interactiveReservedPermits = 4,
                prefetchInteractiveHeadroom = 2,
            )
            assertTrue(gate.maxBackground >= 1)
            assertTrue(gate.maxPrefetch >= gate.maxBackground)
            assertTrue(gate.maxInteractive == total)
            for (prio in SmbIoPriority.entries) {
                withTimeout(1_000L) {
                    gate.acquire(prio)
                    gate.release(prio)
                }
            }
        }
    }
}
