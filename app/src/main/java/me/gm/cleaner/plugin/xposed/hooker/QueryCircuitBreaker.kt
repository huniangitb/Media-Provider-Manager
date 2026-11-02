/*
 * Copyright 2021 Green Mushroom
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.gm.cleaner.plugin.xposed.hooker

import java.util.concurrent.ConcurrentHashMap

/**
 * Per-package query rate circuit breaker.
 *
 * A misbehaving third-party app can issue hundreds of MediaProvider queries per second; the
 * 2026-10-25 incident measured 380/s from a single package, every one of them paying the whole hook
 * path. The module cannot fix that app's bug, but it must not amplify it.
 *
 * This breaker counts calls per package inside a sliding one-minute window. Once a package crosses
 * the threshold it is tripped for a cooldown, and the entry/exit of that state is reported so the
 * user can see it in the log.
 *
 * What a trip suspends is only the expensive half of the hook path: query-argument normalization,
 * abusive-argument recovery and usage recording. Filtering rules keep applying, because a client
 * that queries in bulk is exactly the kind of client whose hidden directories would otherwise
 * reappear in bulk — dropping the rules under load trades a CPU incident for a privacy one.
 *
 * The breaker is allocation-free on the hot path: [record] returns an `Int` verdict and touches a
 * small per-package ring of bucket counters.
 *
 * Ported from upstream `mzdyl/Re` commit ec87988 ("stop amplifying runaway media query clients").
 */
internal class QueryCircuitBreaker(
    private val bucketMs: Long = DEFAULT_BUCKET_MS,
    private val bucketCount: Int = DEFAULT_BUCKET_COUNT,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    private val maxPackages: Int = MAX_PACKAGES,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Sliding window counters for one package. Mutated under its own monitor. */
    private class Window(val buckets: Int) {
        val counts = IntArray(buckets)
        var index = Long.MIN_VALUE
        var cursor = 0
        var trippedUntil = 0L
        var suppressed = 0L
        var tripWindowCount = 0

        fun advance(bucket: Long) {
            if (index == Long.MIN_VALUE) {
                index = bucket
                cursor = 0
                return
            }
            val delta = bucket - index
            if (delta <= 0) return
            if (delta >= buckets) {
                counts.fill(0)
                cursor = 0
            } else {
                repeat(delta.toInt()) {
                    cursor = (cursor + 1) % buckets
                    counts[cursor] = 0
                }
            }
            index = bucket
        }

        fun total(): Int = counts.sum()
    }

    @Volatile
    var enabled: Boolean = true

    /** Calls allowed inside one window before tripping. 0 (or negative) disables the breaker. */
    @Volatile
    var thresholdPerWindow: Int = DEFAULT_THRESHOLD_PER_MINUTE

    @Volatile
    var cooldownMillis: Long = cooldownMs

    private val windows = ConcurrentHashMap<String, Window>()

    /** Counts one query. Returns [PASS], [TRIPPED] or [RECOVERED]. */
    fun record(packageName: String): Int {
        if (!enabled) return PASS
        val threshold = thresholdPerWindow
        if (threshold <= 0) return PASS
        if (packageName.isEmpty() || packageName.length > MAX_PACKAGE_LENGTH) return PASS

        val now = clock()
        val bucket = floorDiv(now, bucketMs)
        val window = windows.computeIfAbsent(packageName) { Window(bucketCount) }
        if (windows.size > maxPackages) windows.clear()

        synchronized(window) {
            if (window.trippedUntil != 0L) {
                if (now < window.trippedUntil) {
                    window.suppressed++
                    return TRIPPED_NOW
                }
                window.trippedUntil = 0L
                window.counts.fill(0)
                window.index = Long.MIN_VALUE
                window.advance(bucket)
                window.counts[window.cursor]++
                return RECOVERED
            }
            window.advance(bucket)
            window.counts[window.cursor]++
            val total = window.total()
            if (total < threshold) return PASS

            window.trippedUntil = now + cooldownMillis
            window.counts.fill(0)
            window.index = Long.MIN_VALUE
            window.suppressed = 0
            window.tripWindowCount = total
            return TRIPPED
        }
    }

    /** Calls skipped by the current or most recent trip; reading resets the counter. */
    fun takeSuppressed(packageName: String): Long {
        val window = windows[packageName] ?: return 0L
        return synchronized(window) {
            val value = window.suppressed
            window.suppressed = 0L
            value
        }
    }

    /** Window total that caused the last trip, for the trip log. */
    fun takeTripWindowCount(packageName: String): Int {
        val window = windows[packageName] ?: return 0
        return synchronized(window) {
            val value = window.tripWindowCount
            window.tripWindowCount = 0
            value
        }
    }

    fun isTripped(packageName: String): Boolean {
        val window = windows[packageName] ?: return false
        return synchronized(window) { window.trippedUntil != 0L && clock() < window.trippedUntil }
    }

    fun clear() = windows.clear()

    companion object {
        const val PASS = 0
        const val TRIPPED = 1
        const val TRIPPED_NOW = 2
        const val RECOVERED = 3

        const val DEFAULT_THRESHOLD_PER_MINUTE = 600
        const val DEFAULT_COOLDOWN_MS = 30_000L
        const val DEFAULT_BUCKET_MS = 10_000L
        const val DEFAULT_BUCKET_COUNT = 6
        const val MAX_PACKAGES = 128
        const val MAX_PACKAGE_LENGTH = 256

        /**
         * Root preference: queries allowed per package inside one minute before its hook path is
         * bypassed. 0 turns the breaker off. Kept here (not in the hooker) so the settings screen
         * and [me.gm.cleaner.plugin.xposed.ManagerService] share one literal.
         */
        const val PREFERENCE_THRESHOLD_KEY = "query_rate_limit_per_minute"

        /** Root preference: cooldown seconds. Not exposed in the UI; edit the preference to change it. */
        const val PREFERENCE_COOLDOWN_SECONDS_KEY = "query_circuit_cooldown_seconds"

        /** Lower/upper bound applied to [cooldownMillis] read from preferences. */
        const val MIN_COOLDOWN_MS = 5_000L
        const val MAX_COOLDOWN_MS = 600_000L

        /** Bounds offered by the settings dialog, mirroring upstream. */
        const val MIN_THRESHOLD_PER_MINUTE = 30
        const val MAX_THRESHOLD_PER_MINUTE = 60_000

        private fun floorDiv(value: Long, divisor: Long): Long {
            val quotient = value / divisor
            return if (value % divisor != 0L && (value xor divisor) < 0) quotient - 1 else quotient
        }
    }
}
