package com.fantamomo.slack.approver.manager

import com.fantamomo.slack.approver.App
import com.fantamomo.slack.approver.db.AppAuthorizationCheckTable
import com.fantamomo.slack.approver.db.AppAuthorizationTable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.r2dbc.batchInsert
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.upsert
import org.slf4j.LoggerFactory
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

// Slack can not tell which apps a user authorized. The Configuration tab of an app's marketplace page lists the users who
// authorized it (AppDirectoryAuthorizations, loaded from the page's configPanelUrl, see AppInfoManager), so this reads the page of every installed app in the background, slowly and one page
// at a time, and stores app -> users in app_authorization. The `user` command asks it for one user, together with
// admin.apps.installed.list?user_id=... which is asked on demand (see AppDirectoryManager.installedAppsForUser).
// When a page was read is stored in app_authorization_check: there are more than 7000 installed apps (one round takes
// hours), so after a restart the index continues with the apps that were never read or were read the longest ago.
object UserAppsIndex {
    private val logger = LoggerFactory.getLogger(UserAppsIndex::class.java)

    private val PAGE_DELAY = 2.seconds

    // an app is read again when it was read longer ago than this
    private val RECHECK_AFTER = 12.hours

    // how long to wait when nothing is due (or a round stopped because of errors)
    private val IDLE_DELAY = 10.minutes
    private val INSTALLED_EVENT_DELAY = 1.minutes

    // this many failed pages in a row (e.g. the client session expired) end the round, the next one tries again
    private const val MAX_FAILURES_IN_A_ROW = 25

    // apps are deleted in chunks, so a query never has thousands of parameters
    private const val DELETE_CHUNK = 500

    // the page is not ours, only real user ids are stored (the column has 20 characters)
    private val USER_ID = Regex("^[UW][A-Z0-9]{2,19}$")

    data class Authorization(val appId: String, val date: Long?)

    // how much of the installed apps the index covers
    data class Status(
        // installed apps whose page was read at least once
        val checked: Int,
        // installed apps
        val total: Int,
        // the oldest read of an installed app (how old the data is at most)
        val oldestCheck: Instant?,
        // true while a round is reading pages
        val running: Boolean,
    )

    @Volatile
    private var running = false

    fun canBeUsed() = AppInfoManager.canBeUsed()

    // the apps the user authorized, as far as the index knows (newest first)
    suspend fun authorizationsOf(userId: String): List<Authorization> = DatabaseManager.transaction {
        AppAuthorizationTable.selectAll()
            .where { AppAuthorizationTable.userId eq userId }
            .orderBy(AppAuthorizationTable.authorizedAt, SortOrder.DESC_NULLS_LAST)
            .map { Authorization(it[AppAuthorizationTable.appId], it[AppAuthorizationTable.authorizedAt]) }
            .toList()
    }

    suspend fun status(): Status {
        val installed = AppDirectoryManager.installedAppIds()
        val checks = loadChecks().filterKeys { it in installed }
        return Status(checks.size, installed.size, checks.values.minOrNull(), running)
    }

    suspend fun start() {
        if (!canBeUsed()) {
            logger.info("No valid client tokens, the index of authorized apps is not built")
            return
        }
        // the pages to read come from the installed list, which AppDirectoryManager loads a few minutes after startup
        while (!AppDirectoryManager.isInstalledListLoaded()) delay(1.minutes)
        while (true) {
            try {
                round()
            } catch (e: Exception) {
                if (e is CancellationException) currentCoroutineContext().ensureActive()
                logger.error("Indexing the authorized apps failed", e)
            } finally {
                running = false
            }
            delay(IDLE_DELAY)
        }
    }

    // an app was installed (app_installed event): its page is read again a bit later, Slack needs a moment to show it
    fun refreshSoon(appId: String) {
        if (!canBeUsed() || !appId.startsWith('A')) return
        App.scope.launch {
            delay(INSTALLED_EVENT_DELAY)
            try {
                check(appId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("Could not update the authorizations of the installed app {}", appId, e)
            }
        }
    }

    // reads every installed app that is due: never read first, then the ones read the longest ago
    private suspend fun round() {
        val installed = AppDirectoryManager.installedAppIds()
        if (installed.isEmpty()) return
        val checks = loadChecks()
        removeApps(checks.keys - installed)

        val now = Clock.System.now()
        val due = installed
            .filter { id -> checks[id]?.let { now - it >= RECHECK_AFTER } ?: true }
            .sortedBy { checks[it] ?: Instant.DISTANT_PAST }
        if (due.isEmpty()) return

        running = true
        logger.info("Reading the authorizations of {} of {} installed apps ({} never read)",
            due.size, installed.size, due.count { it !in checks })
        var checked = 0
        var failedInARow = 0
        for (id in due) {
            if (check(id)) {
                checked++
                failedInARow = 0
            } else if (++failedInARow >= MAX_FAILURES_IN_A_ROW) {
                logger.warn("{} marketplace pages in a row could not be read, stopping this round", failedInARow)
                break
            }
            delay(PAGE_DELAY)
        }
        logger.info("Read the authorizations of {} installed apps", checked)
    }

    private suspend fun loadChecks(): Map<String, Instant> = DatabaseManager.transaction {
        AppAuthorizationCheckTable.selectAll()
            .map { it[AppAuthorizationCheckTable.appId] to it[AppAuthorizationCheckTable.checkedAt] }
            .toList()
            .toMap()
    }

    // apps that are not installed anymore
    private suspend fun removeApps(appIds: Collection<String>) {
        if (appIds.isEmpty()) return
        for (chunk in appIds.chunked(DELETE_CHUNK)) {
            DatabaseManager.transaction {
                AppAuthorizationTable.deleteWhere { AppAuthorizationTable.appId inList chunk }
                AppAuthorizationCheckTable.deleteWhere { AppAuthorizationCheckTable.appId inList chunk }
            }
        }
        logger.info("Removed the authorizations of {} apps that are not installed anymore", appIds.size)
    }

    // false if the page could not be read (then the stored authorizations are kept, and the app is tried again later)
    private suspend fun check(appId: String): Boolean {
        val authorizations = try {
            AppInfoManager.getAuthorizations(appId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.debug("Could not read the authorizations of {}", appId, e)
            null
        } ?: return false

        val users = authorizations
            .mapNotNull { auth -> auth.userId?.takeIf { USER_ID.matches(it) }?.let { it to auth.date } }
            .toMap()
        val now = Clock.System.now()
        DatabaseManager.transaction {
            AppAuthorizationTable.deleteWhere { AppAuthorizationTable.appId eq appId }
            if (users.isNotEmpty()) {
                AppAuthorizationTable.batchInsert(users.entries) { (userId, date) ->
                    this[AppAuthorizationTable.appId] = appId
                    this[AppAuthorizationTable.userId] = userId
                    this[AppAuthorizationTable.authorizedAt] = date
                }
            }
            AppAuthorizationCheckTable.upsert {
                it[AppAuthorizationCheckTable.appId] = appId
                it[AppAuthorizationCheckTable.checkedAt] = now
            }
        }
        return true
    }
}
