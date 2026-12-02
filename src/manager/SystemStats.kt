package com.fantamomo.slack.approver.manager

import com.fantamomo.slack.approver.utils.LogStatsAppender
import com.fantamomo.slack.approver.utils.Metrics
import com.fantamomo.slack.approver.utils.RateCounter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import org.slf4j.LoggerFactory
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

// collects the numbers for the System tab of the App Home (admins only)
object SystemStats {
    private val logger = LoggerFactory.getLogger(SystemStats::class.java)

    data class Snapshot(
        val collectedAt: Instant,
        val startedAt: Instant,
        val uptime: Duration,
        val javaVersion: String,
        val jvmFlags: List<String>,
        // memory
        val heapUsed: Long,
        val heapCommitted: Long,
        val heapMax: Long,
        val nonHeapUsed: Long,
        val processRss: Long?,
        val containerMemoryUsed: Long?,
        val containerMemoryLimit: Long?,
        // cpu
        val availableProcessors: Int,
        val cpuLimitCores: Double?,
        // average cpu usage (in cores) since the last snapshot and since the start
        val cpuRecentCores: Double?,
        val cpuRecentWindow: Duration?,
        val cpuSinceStartCores: Double,
        val systemLoad: Double?,
        val throttledPeriods: Long?,
        val totalPeriods: Long?,
        val throttledTime: Duration?,
        // threads and gc
        val threads: Int,
        val peakThreads: Int,
        val gcCount: Long,
        val gcTime: Duration,
        // traffic
        val incomingPerSecond1m: Double,
        val incomingPerSecond15m: Double,
        val incomingTotal: Long,
        val outgoingPerSecond1m: Double,
        val outgoingPerSecond15m: Double,
        val outgoingTotal: Long,
        val outgoingFailedTotal: Long,
        val slackApiErrorsTotal: Long,
        // logs
        val warnings15m: Long,
        val warningsTotal: Long,
        val errors15m: Long,
        val errorsTotal: Long,
        val recentLogEntries: List<LogStatsAppender.Entry>,
        // database
        val databaseSize: Long?,
        val largestTables: List<Pair<String, Long>>,
        val databaseLatency: Duration?,
        // optional slack features
        val botScopes: Set<String>?,
    )

    private class CpuSample(val wallNanos: Long, val cpuNanos: Long)

    @Volatile
    private var lastCpuSample: CpuSample? = null

    suspend fun collect(): Snapshot {
        val runtime = ManagementFactory.getRuntimeMXBean()
        val memory = ManagementFactory.getMemoryMXBean()
        val threads = ManagementFactory.getThreadMXBean()
        val os = ManagementFactory.getOperatingSystemMXBean()
        val sunOs = os as? com.sun.management.OperatingSystemMXBean

        val heap = memory.heapMemoryUsage
        val uptime = runtime.uptime.milliseconds

        // cpu: the process cpu time, compared with the last time somebody looked at the tab
        val now = System.nanoTime()
        val cpuTime = sunOs?.processCpuTime?.takeIf { it >= 0 } ?: 0L
        val last = lastCpuSample
        lastCpuSample = CpuSample(now, cpuTime)
        val recentWindow = last?.let { (now - it.wallNanos).nanoseconds }?.takeIf { it >= 1.seconds }
        val recentCores = if (last != null && recentWindow != null) {
            (cpuTime - last.cpuNanos).toDouble() / (now - last.wallNanos)
        } else null

        val cpuStat = readCgroupCpuStat()
        val (dbSize, tables, latency) = databaseStats()

        return Snapshot(
            collectedAt = Clock.System.now(),
            startedAt = Instant.fromEpochMilliseconds(runtime.startTime),
            uptime = uptime,
            javaVersion = "${System.getProperty("java.vendor") ?: ""} ${System.getProperty("java.version") ?: ""}".trim(),
            jvmFlags = runtime.inputArguments.filter { it.startsWith("-X") },
            heapUsed = heap.used,
            heapCommitted = heap.committed,
            heapMax = heap.max,
            nonHeapUsed = memory.nonHeapMemoryUsage.used,
            processRss = readProcessRss(),
            containerMemoryUsed = readLong("/sys/fs/cgroup/memory.current") ?: readLong("/sys/fs/cgroup/memory/memory.usage_in_bytes"),
            containerMemoryLimit = (readLong("/sys/fs/cgroup/memory.max") ?: readLong("/sys/fs/cgroup/memory/memory.limit_in_bytes"))
                // v1 uses a huge number for "no limit"
                ?.takeIf { it < Long.MAX_VALUE / 2 },
            availableProcessors = Runtime.getRuntime().availableProcessors(),
            cpuLimitCores = readCpuLimit(),
            cpuRecentCores = recentCores,
            cpuRecentWindow = recentWindow,
            cpuSinceStartCores = if (uptime > Duration.ZERO) cpuTime.toDouble() / uptime.inWholeNanoseconds else 0.0,
            systemLoad = os.systemLoadAverage.takeIf { it >= 0 },
            throttledPeriods = cpuStat["nr_throttled"],
            totalPeriods = cpuStat["nr_periods"],
            throttledTime = cpuStat["throttled_usec"]?.let { (it * 1000).nanoseconds },
            threads = threads.threadCount,
            peakThreads = threads.peakThreadCount,
            gcCount = ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionCount.coerceAtLeast(0) },
            gcTime = ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionTime.coerceAtLeast(0) }.milliseconds,
            incomingPerSecond1m = Metrics.incomingSlack.perSecond(60),
            incomingPerSecond15m = Metrics.incomingSlack.perSecond(RateCounter.WINDOW_SECONDS - 1),
            incomingTotal = Metrics.incomingSlack.total,
            outgoingPerSecond1m = Metrics.outgoingHttp.perSecond(60),
            outgoingPerSecond15m = Metrics.outgoingHttp.perSecond(RateCounter.WINDOW_SECONDS - 1),
            outgoingTotal = Metrics.outgoingHttp.total,
            outgoingFailedTotal = Metrics.outgoingHttpFailed.total,
            slackApiErrorsTotal = Metrics.slackApiErrors.total,
            warnings15m = LogStatsAppender.warnings.count(RateCounter.WINDOW_SECONDS - 1),
            warningsTotal = LogStatsAppender.warnings.total,
            errors15m = LogStatsAppender.errors.count(RateCounter.WINDOW_SECONDS - 1),
            errorsTotal = LogStatsAppender.errors.total,
            recentLogEntries = LogStatsAppender.recentEntries(),
            databaseSize = dbSize,
            largestTables = tables,
            databaseLatency = latency,
            botScopes = SlackScopes.botScopes(),
        )
    }

    private suspend fun databaseStats(): Triple<Long?, List<Pair<String, Long>>, Duration?> {
        return try {
            val start = System.nanoTime()
            DatabaseManager.transaction {
                val size = exec("SELECT pg_database_size(current_database())") { row ->
                    (row.get(0) as? Number)?.toLong()
                }?.toList()?.firstOrNull()
                val latency = (System.nanoTime() - start).nanoseconds
                val tables = exec(
                    "SELECT relname, pg_total_relation_size(relid) FROM pg_catalog.pg_statio_user_tables " +
                            "ORDER BY pg_total_relation_size(relid) DESC LIMIT 5"
                ) { row ->
                    val name = row.get(0) as? String
                    val bytes = (row.get(1) as? Number)?.toLong()
                    if (name != null && bytes != null) name to bytes else null
                }?.toList()?.filterNotNull().orEmpty()
                Triple(size, tables, latency)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.info("Could not read the database size: ${e.message}")
            Triple(null, emptyList(), null)
        }
    }

    private fun readLong(path: String): Long? = try {
        Path.of(path).takeIf { it.exists() }?.readText()?.trim()?.toLongOrNull()
    } catch (_: Exception) {
        null
    }

    // "max period" in cgroup v2 (e.g. "25000 100000" = 0.25 cores), "max" means no limit
    private fun readCpuLimit(): Double? = try {
        val v2 = Path.of("/sys/fs/cgroup/cpu.max")
        if (v2.exists()) {
            val (quota, period) = v2.readText().trim().split(' ').let { it[0] to it.getOrNull(1) }
            if (quota == "max") null else quota.toDouble() / (period?.toDouble() ?: 100_000.0)
        } else {
            val quota = readLong("/sys/fs/cgroup/cpu/cpu.cfs_quota_us")
            val period = readLong("/sys/fs/cgroup/cpu/cpu.cfs_period_us")
            if (quota == null || period == null || quota <= 0) null else quota.toDouble() / period
        }
    } catch (_: Exception) {
        null
    }

    private fun readCgroupCpuStat(): Map<String, Long> = try {
        val path = listOf("/sys/fs/cgroup/cpu.stat", "/sys/fs/cgroup/cpu/cpu.stat").map { Path.of(it) }.firstOrNull { it.exists() }
        path?.let { Files.readAllLines(it) }.orEmpty().mapNotNull { line ->
            val parts = line.trim().split(' ')
            val value = parts.getOrNull(1)?.toLongOrNull() ?: return@mapNotNull null
            // cgroup v1 reports throttled_time in nanoseconds
            if (parts[0] == "throttled_time") "throttled_usec" to value / 1000 else parts[0] to value
        }.toMap()
    } catch (_: Exception) {
        emptyMap()
    }

    private fun readProcessRss(): Long? = try {
        val status = Path.of("/proc/self/status")
        if (!status.exists()) null
        else Files.readAllLines(status).firstOrNull { it.startsWith("VmRSS:") }
            ?.removePrefix("VmRSS:")?.trim()?.removeSuffix("kB")?.trim()?.toLongOrNull()?.times(1024)
    } catch (_: Exception) {
        null
    }
}
