package com.fantamomo.slack.approver.utils

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray

// a counter with a total and a per-second history of the last WINDOW_SECONDS seconds, lock free and cheap enough
// to be called for every request
class RateCounter {
    companion object {
        const val WINDOW_SECONDS = 15 * 60
    }

    private val totalCount = AtomicLong()
    private val counts = AtomicLongArray(WINDOW_SECONDS)
    // the second each bucket belongs to, a bucket of an older second is reset before it is used again
    private val seconds = AtomicLongArray(WINDOW_SECONDS)

    fun increment() {
        totalCount.incrementAndGet()
        val now = System.currentTimeMillis() / 1000
        val index = (now % WINDOW_SECONDS).toInt()
        val bucketSecond = seconds.get(index)
        if (bucketSecond != now && seconds.compareAndSet(index, bucketSecond, now)) {
            counts.set(index, 0)
        }
        counts.incrementAndGet(index)
    }

    val total: Long get() = totalCount.get()

    // the number of events in the last `windowSeconds` seconds (without the current, unfinished second)
    fun count(windowSeconds: Int): Long {
        require(windowSeconds in 1 until WINDOW_SECONDS)
        val now = System.currentTimeMillis() / 1000
        var sum = 0L
        for (second in now - windowSeconds until now) {
            val index = (second % WINDOW_SECONDS).toInt()
            if (seconds.get(index) == second) sum += counts.get(index)
        }
        return sum
    }

    fun perSecond(windowSeconds: Int): Double = count(windowSeconds).toDouble() / windowSeconds
}

// the runtime numbers shown in the System tab of the App Home
object Metrics {
    // requests and events slack sends us (HTTP and Socket Mode)
    val incomingSlack = RateCounter()

    // calls of the HTTP client (Slack API, marketplace, verification, ...)
    val outgoingHttp = RateCounter()

    // outgoing calls that failed (exception or a non 2xx status)
    val outgoingHttpFailed = RateCounter()

    // slack api calls that returned ok=false
    val slackApiErrors = RateCounter()
}
