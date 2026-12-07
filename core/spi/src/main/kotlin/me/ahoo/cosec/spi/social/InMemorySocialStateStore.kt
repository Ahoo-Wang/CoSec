/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.cosec.spi.social

import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * A [SocialStateStore] in this JVM's memory: for tests, and a single instance that issues and receives every callback.
 *
 * Anyone can start a sign-in, so [put] must stay cheap: it drops the expired states only once the store holds twice
 * what it held after the last sweep, and at least [sweepFloor], which keeps a put constant time on average.
 */
class InMemorySocialStateStore(private val sweepFloor: Int = SWEEP_FLOOR) : SocialStateStore {
    init {
        require(sweepFloor >= 1) { "The sweep floor is positive, not $sweepFloor." }
    }

    /** The clock the states expire by; tests move it. */
    internal var nanoTime: () -> Long = System::nanoTime

    /** The maximum number of live states this store holds before rejecting new states; tests lower it. */
    internal var maxCapacity: Int = maxOf(DEFAULT_MAX_CAPACITY, sweepFloor)
        set(value) {
            require(value >= 1) { "The max capacity is positive, not $value." }
            field = value
        }

    private class Entry(val bindingHash: String, val expiresAt: Long)

    private val states = ConcurrentHashMap<String, Entry>()
    private val sweepAt = AtomicInteger(sweepFloor)
    private val sweepCount = AtomicInteger()

    /** How many states the store holds, expired ones included. */
    internal val size: Int get() = states.size

    /** How many times [put] has scanned the store. */
    internal val sweeps: Int get() = sweepCount.get()

    /** Next size threshold at which [put] sweeps; for tests. */
    internal val nextSweepAt: Int get() = sweepAt.get()

    override suspend fun put(state: String, bindingHash: String, lifetime: Duration) {
        val now = nanoTime()
        if (states.size >= maxCapacity && !states.containsKey(state)) {
            sweepExpired(now)
            check(states.size < maxCapacity) {
                "In-memory social state store reached its capacity of $maxCapacity live states."
            }
        }
        states[state] = Entry(bindingHash, now + lifetime.toNanos())
        val threshold = sweepAt.get()
        // One caller claims the sweep; the others go on.
        if (states.size >= threshold && sweepAt.compareAndSet(threshold, Int.MAX_VALUE)) {
            sweep(now)
        }
    }

    private fun sweep(now: Long) {
        try {
            sweepCount.incrementAndGet()
            states.values.removeIf { it.expiresAt - now <= 0 }
        } finally {
            sweepAt.set((states.size.toLong() * 2).coerceIn(sweepFloor.toLong(), Int.MAX_VALUE.toLong()).toInt())
        }
    }

    private fun sweepExpired(now: Long) {
        val threshold = sweepAt.get()
        if (threshold != Int.MAX_VALUE && sweepAt.compareAndSet(threshold, Int.MAX_VALUE)) {
            sweep(now)
        } else {
            sweepCount.incrementAndGet()
            states.values.removeIf { it.expiresAt - now <= 0 }
        }
    }

    override suspend fun take(state: String): String? =
        states.remove(state)?.takeIf { it.expiresAt - nanoTime() > 0 }?.bindingHash

    companion object {
        /** The size below which a put never sweeps. */
        const val SWEEP_FLOOR: Int = 1024

        private const val DEFAULT_MAX_CAPACITY: Int = 65_536
    }
}
