package com.deepstudent.features.chat.backend.application.tools

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock

/**
 * Mutually excludes work on the same canonical logical resource across concurrent rounds.
 *
 * Stripes are fixed so two rounds that mention the same resource always meet in the same stripe.
 * A stripe carries four permits: a read holds one, a write holds all four. The turnstile is held
 * only while permits are acquired, so a waiting write blocks later readers on that stripe instead
 * of starving, while the critical section itself runs outside the turnstile. After the permits are
 * acquired the caller's job is checked again; the same `finally` releases them when that check
 * throws, so a cancellation never strands permits.
 */
internal class ToolRoundResourceLocks {
    private val stripes = List(STRIPE_COUNT) { Stripe() }

    private class Stripe {
        val turnstile = Mutex()
        val permits = Semaphore(STRIPE_PERMITS)
    }

    suspend fun <T> read(key: String?, block: suspend () -> T): T {
        if (key == null) {
            currentCoroutineContext().ensureActive()
            return block()
        }
        return withPermits(stripeFor(key), READ_PERMITS, block)
    }

    suspend fun <T> write(key: String, block: suspend () -> T): T = withPermits(stripeFor(key), STRIPE_PERMITS, block)

    private suspend fun <T> withPermits(stripe: Stripe, count: Int, block: suspend () -> T): T {
        stripe.turnstile.withLock {
            var acquired = 0
            try {
                while (acquired < count) {
                    stripe.permits.acquire()
                    acquired++
                }
            } catch (throwable: Throwable) {
                repeat(acquired) { stripe.permits.release() }
                throw throwable
            }
        }
        try {
            currentCoroutineContext().ensureActive()
            return block()
        } finally {
            repeat(count) { stripe.permits.release() }
        }
    }

    private fun stripeFor(key: String): Stripe = stripes[key.hashCode().mod(STRIPE_COUNT)]

    private companion object {
        const val STRIPE_COUNT = 32
        const val STRIPE_PERMITS = 4
        const val READ_PERMITS = 1
    }
}
