package com.renyxin.localalbum.core.storage

import java.util.ArrayDeque
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine

enum class SmbIoPriority {
    INTERACTIVE,
    PREFETCH,
    BACKGROUND,
}

class SmbPriorityContext(
    val priority: SmbIoPriority,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SmbPriorityContext>
}

/**
 * Cancellation-safe 3-tier permit gate preventing background SMB traffic from starving
 * interactive Viewer/grid opens or adjacent prefetch.
 *
 * Wakeup priority is strictly `INTERACTIVE` -> `PREFETCH` -> `BACKGROUND`.
 * Interactive requests can burst to `totalPermits`; prefetch reserves headroom for interactive;
 * background is capped so interactive permits stay immediately available.
 */
class PriorityPermitGate(
    val totalPermits: Int,
    interactiveReservedPermits: Int = DEFAULT_INTERACTIVE_RESERVED,
    prefetchInteractiveHeadroom: Int = DEFAULT_PREFETCH_HEADROOM,
) {
    init {
        require(totalPermits >= 1) { "totalPermits must be >= 1" }
        require(interactiveReservedPermits >= 0) { "interactiveReservedPermits must be >= 0" }
        require(prefetchInteractiveHeadroom >= 0) { "prefetchInteractiveHeadroom must be >= 0" }
    }

    val maxInteractive: Int = totalPermits
    val maxBackground: Int = if (totalPermits == 1) {
        1
    } else {
        val raw = totalPermits - interactiveReservedPermits
        val upper = if (interactiveReservedPermits > 0) totalPermits - 1 else totalPermits
        raw.coerceIn(1, upper)
    }
    val maxPrefetch: Int = if (totalPermits == 1) {
        1
    } else {
        val raw = totalPermits - prefetchInteractiveHeadroom
        val upper = if (prefetchInteractiveHeadroom > 0) totalPermits - 1 else totalPermits
        raw.coerceIn(maxBackground, upper)
    }

    private class Waiter(
        val priority: SmbIoPriority,
        val cont: CancellableContinuation<Unit>,
        var granted: Boolean = false,
    )

    private val lock = Any()
    private var activeTotal: Int = 0
    private var activePrefetch: Int = 0
    private var activeBackground: Int = 0

    private val interactiveWaiters = ArrayDeque<Waiter>()
    private val prefetchWaiters = ArrayDeque<Waiter>()
    private val backgroundWaiters = ArrayDeque<Waiter>()

    internal fun activeTotalCount(): Int = synchronized(lock) { activeTotal }

    internal fun activeBackgroundCount(): Int = synchronized(lock) { activeBackground }

    suspend fun acquire(priority: SmbIoPriority) {
        val acquiredImmediately = synchronized(lock) {
            if (canAdmitLocked(priority)) {
                markAcquiredLocked(priority)
                true
            } else {
                false
            }
        }
        if (acquiredImmediately) return

        suspendCancellableCoroutine<Unit> { cont ->
            val waiter = Waiter(priority = priority, cont = cont)
            val admittedUnderLock = synchronized(lock) {
                if (canAdmitLocked(priority)) {
                    markAcquiredLocked(priority)
                    true
                } else {
                    queueFor(priority).addLast(waiter)
                    false
                }
            }
            if (admittedUnderLock) {
                cont.resume(Unit)
                return@suspendCancellableCoroutine
            }
            cont.invokeOnCancellation {
                val needRelease = synchronized(lock) {
                    if (waiter.granted) {
                        true
                    } else {
                        queueFor(priority).remove(waiter)
                        false
                    }
                }
                if (needRelease) {
                    release(priority)
                }
            }
        }
    }

    fun release(priority: SmbIoPriority) {
        val toResume = ArrayList<Waiter>(2)
        synchronized(lock) {
            activeTotal = (activeTotal - 1).coerceAtLeast(0)
            when (priority) {
                SmbIoPriority.INTERACTIVE -> Unit
                SmbIoPriority.PREFETCH -> activePrefetch = (activePrefetch - 1).coerceAtLeast(0)
                SmbIoPriority.BACKGROUND -> activeBackground = (activeBackground - 1).coerceAtLeast(0)
            }
            drainEligibleLocked(toResume)
        }
        for (waiter in toResume) {
            if (!waiter.cont.isActive) {
                // Waiter cancelled right before resume; return its permit immediately.
                release(waiter.priority)
            } else {
                runCatching { waiter.cont.resume(Unit) }.onFailure {
                    release(waiter.priority)
                }
            }
        }
    }

    private fun canAdmitLocked(priority: SmbIoPriority): Boolean = when (priority) {
        SmbIoPriority.INTERACTIVE -> activeTotal < maxInteractive
        SmbIoPriority.PREFETCH ->
            activeTotal < maxPrefetch && interactiveWaiters.isEmpty()
        SmbIoPriority.BACKGROUND ->
            activeTotal < maxBackground && interactiveWaiters.isEmpty() && prefetchWaiters.isEmpty()
    }

    private fun markAcquiredLocked(priority: SmbIoPriority) {
        activeTotal++
        when (priority) {
            SmbIoPriority.INTERACTIVE -> Unit
            SmbIoPriority.PREFETCH -> activePrefetch++
            SmbIoPriority.BACKGROUND -> activeBackground++
        }
    }

    private fun drainEligibleLocked(out: MutableList<Waiter>) {
        while (true) {
            val next = popNextEligibleLocked() ?: break
            next.granted = true
            markAcquiredLocked(next.priority)
            out += next
        }
    }

    private fun popNextEligibleLocked(): Waiter? {
        while (interactiveWaiters.isNotEmpty() && activeTotal < maxInteractive) {
            val w = interactiveWaiters.removeFirst()
            if (w.cont.isActive) return w
        }
        while (prefetchWaiters.isNotEmpty() && activeTotal < maxPrefetch && interactiveWaiters.isEmpty()) {
            val w = prefetchWaiters.removeFirst()
            if (w.cont.isActive) return w
        }
        while (
            backgroundWaiters.isNotEmpty() &&
            activeTotal < maxBackground &&
            interactiveWaiters.isEmpty() &&
            prefetchWaiters.isEmpty()
        ) {
            val w = backgroundWaiters.removeFirst()
            if (w.cont.isActive) return w
        }
        return null
    }

    private fun queueFor(priority: SmbIoPriority): ArrayDeque<Waiter> = when (priority) {
        SmbIoPriority.INTERACTIVE -> interactiveWaiters
        SmbIoPriority.PREFETCH -> prefetchWaiters
        SmbIoPriority.BACKGROUND -> backgroundWaiters
    }

    companion object {
        const val DEFAULT_INTERACTIVE_RESERVED = 4
        const val DEFAULT_PREFETCH_HEADROOM = 2
    }
}
