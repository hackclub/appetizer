package com.fantamomo.slack.approver.utils

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import kotlin.time.Instant

// counts the warnings and errors and keeps the last ones, for the System tab of the App Home (see logback.xml)
class LogStatsAppender : AppenderBase<ILoggingEvent>() {

    data class Entry(val time: Instant, val level: String, val logger: String, val message: String)

    companion object {
        private const val KEEP = 10

        val warnings = RateCounter()
        val errors = RateCounter()

        private val recent = ArrayDeque<Entry>()

        fun recentEntries(): List<Entry> = synchronized(recent) { recent.toList().asReversed() }
    }

    override fun append(event: ILoggingEvent) {
        val level = event.level
        if (!level.isGreaterOrEqual(Level.WARN)) return
        if (level == Level.ERROR) errors.increment() else warnings.increment()

        val message = buildString {
            append(event.formattedMessage ?: "")
            event.throwableProxy?.let { append(" (").append(it.className.substringAfterLast('.')).append(": ").append(it.message ?: "").append(")") }
        }
        val entry = Entry(
            time = Instant.fromEpochMilliseconds(event.timeStamp),
            level = level.toString(),
            logger = event.loggerName.substringAfterLast('.'),
            // tokens must never end up in slack
            message = maskSlackTokens(message).take(300),
        )
        synchronized(recent) {
            recent.addLast(entry)
            while (recent.size > KEEP) recent.removeFirst()
        }
    }
}
