package com.fantamomo.slack.approver.slack.appinfo

import com.fantamomo.slack.approver.App
import com.fantamomo.slack.approver.data.SharedData
import com.fantamomo.slack.approver.manager.AppDirectoryManager
import com.fantamomo.slack.approver.manager.AppInfoManager
import com.fantamomo.slack.approver.manager.InstallRequestRepository
import com.fantamomo.slack.approver.model.*
import com.fantamomo.slack.approver.utils.ExpiringCache
import kotlinx.coroutines.*
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

// everything we know about an app, collected from our database and from Slack
data class AppDetails(
    val appId: String,
    // the request which was looked up (if the user looked up a request id)
    val focusRequestId: String?,
    // newest first, at most MAX_REQUESTS
    val requests: List<InstallRequestRecord>,
    val totalRequestCount: Long,
    val restriction: AppRestrictionInfo?,
    val protection: ProtectedApp?,
    // command -> active, from our command index
    val indexedCommands: Map<String, Boolean>,
    val scopeRules: List<ScopeRule>,
    // null if the client token is not configured or slack did not answer
    val marketplace: AppMarketplaceDetails?,
    // things that went wrong while collecting, shown in the modal so nobody thinks the data is complete
    val warnings: List<String>,
    // the history of historyRequestId (the focused request, or the newest one), oldest first
    val history: List<RequestHistoryEntry> = emptyList(),
    val historyRequestId: String? = null,
    // other apps which registered one of the commands of this app, command -> owners
    val otherCommandOwners: Map<String, List<CommandOwner>> = emptyMap(),
    // null if the app is not monitored for configuration changes (only approved apps are)
    val configMonitor: AppConfigMonitorState? = null,
    // when the data was collected (unix seconds), the cached details are shown for up to 15 minutes
    val collectedAt: Long = System.currentTimeMillis() / 1000,
    // whether the app is this bot (it can never restrict or uninstall itself)
    val isSelf: Boolean = false,
    // the entry of admin.apps.installed.list (null if the app is not installed or the list is not loaded yet)
    val installedEntry: InstalledAppEntry? = null,
    // the decision of the organisation as Slack has it (also decisions made outside this bot)
    val orgDecision: OrgDecision? = null,
    // the app which created and manages this app (e.g. ChatGPT), null if it is not managed
    val managerApp: ManagerApp? = null,
    // the apps this app manages (if it is a manager app like ChatGPT), as (appId, name)
    val managedApps: List<Pair<String, String>> = emptyList(),
) {
    val latestRequest: InstallRequestRecord? get() = requests.firstOrNull()
    val focusRequest: InstallRequestRecord? get() = focusRequestId?.let { id -> requests.firstOrNull { it.requestId == id } }

    // never blank: Slack rejects a header with an empty text, and app names can be anything
    val name: String
        get() = cleanLine(latestRequest?.appName) ?: cleanLine(marketplace?.name) ?: appId

    val description: String? get() = cleanText(latestRequest?.appDescription)
    val developerType: AppDevelopmentType? get() = latestRequest?.developerType
    val appUrl: String? get() = latestRequest?.appUrl?.trim()?.takeIf { it.isNotBlank() }

    // other names the app had in older requests or has on the marketplace (apps can be renamed at any time)
    val otherNames: List<String>
        get() {
            val current = name.lowercase()
            return (requests.map { it.appName } + listOfNotNull(marketplace?.name))
                .mapNotNull { cleanLine(it) }
                .distinctBy { it.lowercase() }
                .filter { it.lowercase() != current }
        }

    // the request which can still be approved/denied by the team (pending or automatically denied)
    val actionableRequest: InstallRequestRecord?
        get() = requests.firstOrNull {
            it.status == RequestStatus.PENDING_REVIEW || (it.status == RequestStatus.DENIED && it.resolution == null)
        }

    val lastApprovedRequest: InstallRequestRecord?
        get() = requests.firstOrNull { it.status == RequestStatus.APPROVED }

    val requesters: List<String> get() = requests.map { it.userId }.distinct()

    // apps.profile.get has the collaborators of our own apps, and every request tells us if the requester is one
    val knownCollaborators: List<String>
        get() = (marketplace?.profile?.collaboratorIds.orEmpty() +
                requests.filter { it.isUserAppCollaborator }.map { it.userId }).distinct()

    // who approved the app (manual approvals only, automatic approvals are shown as "automatically")
    val approvers: List<String>
        get() = requests
            .filter { it.resolution == RequestDecision.APPROVED }
            .mapNotNull { it.resolvedBy }
            .filter { isUserId(it) }
            .distinct()

    val teamIds: List<String> get() = requests.mapNotNull { it.teamId }.distinct()
    val enterpriseIds: List<String> get() = requests.mapNotNull { it.enterpriseId }.distinct()

    val isApproved: Boolean
        get() = requests.any { it.status == RequestStatus.APPROVED } || marketplace?.info?.isInstalled == true

    val firstRequestedAt: Long? get() = requests.mapNotNull { plausibleEpochSeconds(it.requestedAt) }.minOrNull()
    val lastRequestedAt: Long? get() = requests.mapNotNull { plausibleEpochSeconds(it.requestedAt) }.maxOrNull()

    // how the (distinct) requesters were verified at the time of their newest request
    val requesterStats: RequesterStats
        get() {
            val newestPerUser = requests.distinctBy { it.userId }
            return RequesterStats(
                verified = newestPerUser.count { it.userVerified && it.altOwner == null },
                unverified = newestPerUser.count { !it.userVerified && it.altOwner == null },
                altAccounts = newestPerUser.count { it.altOwner != null },
            )
        }

    // the scopes of the newest request, these are the scopes the app currently wants
    val currentScopes: List<ScopeIdentity> get() = latestRequest?.scopes.orEmpty()

    // every scope that was ever requested (by any request)
    val allRequestedScopes: List<ScopeIdentity>
        get() = requests.flatMap { it.scopes }.distinctBy { it.key() }

    // scopes of the newest request which were not granted by the last approval (null if there is nothing to compare)
    val scopesAddedSinceApproval: List<ScopeIdentity>?
        get() {
            val latest = latestRequest ?: return null
            val approved = lastApprovedRequest ?: return null
            if (latest.requestId == approved.requestId) return null
            val granted = approved.grantedScopes().map { it.key() }.toSet()
            return latest.scopes.filter { it.key() !in granted }
        }

    // whether we know anything at all about the app (if not, the id is probably wrong)
    val isKnown: Boolean
        get() = requests.isNotEmpty() || marketplace != null || restriction != null || protection != null ||
                indexedCommands.isNotEmpty() || configMonitor != null || installedEntry != null || orgDecision != null

    // evaluates a scope against the scope rules (as the latest requester would get it)
    fun scopeAction(scope: ScopeIdentity): RuleAction? {
        val verified = latestRequest?.userVerified ?: true
        return scopeRules
            .filter { it.matches(scope.name, scope.tokenType, verified) }
            .minWithOrNull(ScopeRulePrecedenceComparator)
            ?.action
    }

    fun isOptional(scope: ScopeIdentity): Boolean = latestRequest?.optionalScopes.orEmpty().any { it.key() == scope.key() }

    fun isExcluded(scope: ScopeIdentity): Boolean = latestRequest?.excludedScopes.orEmpty().any { it.key() == scope.key() }

    fun scopeDescription(scope: ScopeIdentity): String? =
        requests.firstNotNullOfOrNull { req -> req.scopeDescriptions.entries.firstOrNull { it.key.key() == scope.key() }?.value }
            ?.let { cleanLine(it, 200) }
}

data class RequesterStats(val verified: Int, val unverified: Int, val altAccounts: Int)

// scopes are compared case insensitive, slack is not always consistent with the token type ("bot" vs "BOT")
internal fun ScopeIdentity.key() = tokenType.lowercase() to name.lowercase()

// collects AppDetails and caches them, so the detail views (users, channels, ...) open instantly
object AppDetailsService {
    private val logger = LoggerFactory.getLogger(AppDetailsService::class.java)

    private const val MAX_REQUESTS = 100
    private const val MAX_HISTORY = 50

    // slack sometimes takes very long (or never answers), the modal must not wait forever
    private val SLACK_TIMEOUT = 20.seconds

    // our own database should answer fast, if it does not, something is wrong and the modal shows an error
    private val DATABASE_TIMEOUT = 15.seconds

    // details collected this recently are reused even if fresh data was requested,
    // so a double click (or two reviewers looking at the same app) does not load everything twice
    private const val FRESH_ENOUGH_SECONDS = 5

    // bounded and expiring, the details of an app can be large (e.g. thousands of channel ids).
    // The ttl is refreshed every time the details are used, so an open modal keeps its data.
    private val CACHE_TTL = 15.minutes
    private val cache = ExpiringCache<String, AppDetails>(maxSize = 25, defaultTtl = CACHE_TTL)

    // loads which are currently running, key is appId|focusRequestId
    private val inFlight = ConcurrentHashMap<String, Deferred<AppDetails>>()

    // returns the cached details without loading anything (or null)
    fun getCached(appId: String, focusRequestId: String? = null): AppDetails? {
        val cached = cache[appId] ?: return null
        cache.put(appId, cached, CACHE_TTL)
        return cached.copy(focusRequestId = focusRequestId)
    }

    suspend fun get(
        appId: String,
        focusRequestId: String? = null,
        forceRefresh: Boolean = false,
        progress: AppInfoProgress? = null
    ): AppDetails {
        val cached = getCached(appId, focusRequestId)
        if (cached != null) {
            val age = System.currentTimeMillis() / 1000 - cached.collectedAt
            // the focused request (and its history) must be part of the cached data
            val hasFocus = focusRequestId == null || cached.historyRequestId == focusRequestId
            if (hasFocus && (!forceRefresh || age in 0..FRESH_ENOUGH_SECONDS)) {
                progress?.markAll(StepState.DONE)
                return cached
            }
        }

        val key = "$appId|${focusRequestId ?: ""}"
        val running = inFlight[key]
        if (running != null && running.isActive) {
            // someone else is already loading the same app, wait for it instead of asking slack twice
            progress?.markAll(StepState.RUNNING)
            val details = running.await()
            progress?.markAll(StepState.DONE)
            return details.copy(focusRequestId = focusRequestId)
        }

        // runs in the application scope, so a cancelled caller does not cancel the load of the others
        val deferred = App.scope.async(start = CoroutineStart.LAZY) { collect(appId, focusRequestId, progress) }
        val existing = inFlight.putIfAbsent(key, deferred)
        if (existing != null && existing.isActive) {
            deferred.cancel()
            progress?.markAll(StepState.RUNNING)
            return existing.await().also { progress?.markAll(StepState.DONE) }.copy(focusRequestId = focusRequestId)
        }
        if (existing != null) inFlight[key] = deferred

        try {
            val details = deferred.await()
            cache[appId] = details
            return details
        } finally {
            inFlight.remove(key, deferred)
        }
    }

    fun invalidate(appId: String) {
        cache.remove(appId)
        AppInfoManager.removeFromCache(appId)
    }

    private fun AppInfoProgress.markAll(state: StepState) {
        val snapshot = snapshot()
        for (step in CollectStep.entries) {
            if (step == CollectStep.LOOKUP) continue
            if (snapshot[step] != StepState.SKIPPED && snapshot[step] != StepState.FAILED) this[step] = state
        }
    }

    private suspend fun collect(appId: String, focusRequestId: String?, progress: AppInfoProgress?): AppDetails = coroutineScope {
        val warnings = java.util.concurrent.CopyOnWriteArrayList<String>()

        // runs a required step and reports its state, if it fails the whole modal fails
        // (e.g. showing "not restricted" because the restriction could not be loaded would be wrong)
        suspend fun <T> step(step: CollectStep, block: suspend () -> T): T {
            progress?.set(step, StepState.RUNNING)
            return try {
                (withTimeoutOrNull(DATABASE_TIMEOUT) { block() }
                    ?: throw IllegalStateException("Step $step of $appId timed out"))
                    .also { progress?.set(step, StepState.DONE) }
            } catch (e: Exception) {
                progress?.set(step, StepState.FAILED)
                throw e
            }
        }

        // runs an optional step, if it fails the modal is still shown (with a warning)
        suspend fun <T> optionalStep(step: CollectStep, fallback: T, warning: String, block: suspend () -> T): T {
            progress?.set(step, StepState.RUNNING)
            return try {
                val result = withTimeoutOrNull(DATABASE_TIMEOUT) { block() }
                if (result == null) {
                    progress?.set(step, StepState.FAILED)
                    warnings += "$warning (timed out)."
                    fallback
                } else {
                    progress?.set(step, StepState.DONE)
                    result
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("Optional step $step failed for $appId", e)
                progress?.set(step, StepState.FAILED)
                warnings += "$warning."
                fallback
            }
        }

        val marketplaceDeferred = async {
            if (!AppInfoManager.canBeUsed()) {
                warnings += "No client token is configured, so only data from our own database is shown."
                progress?.set(CollectStep.PROFILE, StepState.SKIPPED)
                progress?.set(CollectStep.MARKETPLACE, StepState.SKIPPED)
                return@async null
            }
            progress?.set(CollectStep.PROFILE, StepState.RUNNING)
            progress?.set(CollectStep.MARKETPLACE, StepState.RUNNING)
            try {
                val result = withTimeoutOrNull(SLACK_TIMEOUT) {
                    AppInfoManager.getAppDetails(appId) { part, success ->
                        val step = when (part) {
                            AppInfoManager.Part.PROFILE -> CollectStep.PROFILE
                            AppInfoManager.Part.MARKETPLACE -> CollectStep.MARKETPLACE
                        }
                        progress?.set(step, if (success) StepState.DONE else StepState.FAILED)
                    }
                }
                when {
                    result != null -> result
                    else -> {
                        // either a timeout or slack returned nothing
                        progress?.let {
                            val snapshot = it.snapshot()
                            for (s in listOf(CollectStep.PROFILE, CollectStep.MARKETPLACE)) {
                                if (snapshot[s] == StepState.RUNNING) it[s] = StepState.FAILED
                            }
                        }
                        warnings += "Slack did not return marketplace data for this app in time (it may be deleted or private)."
                        null
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("Failed to load marketplace details of $appId", e)
                warnings += "Loading the marketplace data failed."
                progress?.set(CollectStep.PROFILE, StepState.FAILED)
                progress?.set(CollectStep.MARKETPLACE, StepState.FAILED)
                null
            }
        }

        val requests = async {
            step(CollectStep.REQUESTS) {
                val count = InstallRequestRepository.countRequestsForApp(appId)
                var loaded = InstallRequestRepository.getRequestsForApp(appId, MAX_REQUESTS)
                // the focused request may be older than the newest MAX_REQUESTS requests
                if (focusRequestId != null && loaded.none { it.requestId == focusRequestId }) {
                    InstallRequestRepository.getRequest(focusRequestId)
                        // a request id of another app must never be shown as part of this app
                        ?.takeIf { it.appId == appId }
                        ?.let { loaded = loaded + it }
                }
                count to loaded
            }
        }
        val policy = async {
            step(CollectStep.POLICY) {
                Triple(
                    InstallRequestRepository.getAppRestriction(appId),
                    InstallRequestRepository.getProtectedApp(appId),
                    InstallRequestRepository.getScopeRules().filter { it.enabled }
                )
            }
        }
        val commands = async {
            optionalStep(CollectStep.COMMANDS, emptyMap<String, Boolean>() to emptyMap(), "The command index could not be loaded") {
                val own = InstallRequestRepository.getIndexedCommands(appId)
                own to InstallRequestRepository.findOtherCommandOwners(own.keys, appId)
            }
        }
        val directory = async {
            optionalStep(CollectStep.DIRECTORY, DirectoryInfo(), "The manager app and the apps managed by this app could not be loaded") {
                loadDirectoryInfo(appId)
            }
        }
        val monitor = async {
            optionalStep(CollectStep.MONITOR, Optional.EMPTY, "The configuration monitoring state could not be loaded") {
                Optional(InstallRequestRepository.getConfigMonitorState(appId))
            }
        }

        val [count, loadedRequests] = requests.await()
        val [restriction, protection, rules] = policy.await()

        // the history of the focused request, or of the newest one
        val historyRequestId = focusRequestId?.takeIf { id -> loadedRequests.any { it.requestId == id } }
            ?: loadedRequests.firstOrNull()?.requestId
        val history = if (historyRequestId == null) {
            progress?.set(CollectStep.HISTORY, StepState.SKIPPED)
            emptyList()
        } else {
            optionalStep(CollectStep.HISTORY, emptyList(), "The history of the request could not be loaded") {
                InstallRequestRepository.getRequestHistory(historyRequestId, MAX_HISTORY)
            }
        }

        if (focusRequestId != null && loadedRequests.none { it.requestId == focusRequestId }) {
            warnings += "The request `$focusRequestId` does not belong to this app."
        }

        val [ownCommands, otherOwners] = commands.await()
        val marketplace = marketplaceDeferred.await()
        val directoryInfo = directory.await()
        if (AppDirectoryManager.canListInstalled() && !AppDirectoryManager.isInstalledListLoaded()) {
            warnings += "The list of installed apps is still loading, so the manager app may be missing."
        }

        AppDetails(
            appId = appId,
            focusRequestId = focusRequestId,
            requests = loadedRequests,
            totalRequestCount = count.coerceAtLeast(loadedRequests.size.toLong()),
            restriction = restriction,
            protection = protection,
            indexedCommands = ownCommands,
            scopeRules = rules,
            marketplace = marketplace,
            warnings = warnings.toList(),
            history = history,
            historyRequestId = historyRequestId,
            otherCommandOwners = otherOwners,
            configMonitor = monitor.await().value,
            isSelf = isSelf(appId),
            installedEntry = directoryInfo.entry,
            orgDecision = directoryInfo.decision,
            // the requests know the id of the manager (manager_app_id), the installed list knows its name
            managerApp = directoryInfo.manager(loadedRequests),
            managedApps = directoryInfo.managedApps,
        )
    }

    private class DirectoryInfo(
        val entry: InstalledAppEntry? = null,
        val decision: OrgDecision? = null,
        val managerFromDirectory: ManagerApp? = null,
        val managedApps: List<Pair<String, String>> = emptyList(),
    ) {
        suspend fun manager(requests: List<InstallRequestRecord>): ManagerApp? {
            val requestManagerId = requests.firstNotNullOfOrNull { it.managerAppId }
            if (requestManagerId == null) return managerFromDirectory
            return AppDirectoryManager.resolveManager(entry?.id, requestManagerId)
        }
    }

    // everything from the app directory (in memory) and the apps requested through this app (database)
    private suspend fun loadDirectoryInfo(appId: String): DirectoryInfo {
        val entry = AppDirectoryManager.installedApp(appId)
        val managed = LinkedHashMap<String, String>()
        InstallRequestRepository.findAppsRequestedVia(appId).forEach { [id, name] -> managed.putIfAbsent(id, name) }
        // the installed list only has the name of the manager, so only a unique name is trusted
        if (entry != null && AppDirectoryManager.appIdByName(entry.name) == appId) {
            AppDirectoryManager.appsManagedBy(entry.name).forEach { managed.putIfAbsent(it.id, it.name) }
        }
        return DirectoryInfo(
            entry = entry,
            decision = AppDirectoryManager.decision(appId),
            managerFromDirectory = if (entry?.isManaged == true) AppDirectoryManager.resolveManager(appId, null) else null,
            managedApps = managed.entries.map { it.key to it.value },
        )
    }

    // SharedData.appId is only set after the startup checks, and is null if the bot token is not an app token
    private fun isSelf(appId: String): Boolean = runCatching { SharedData.appId == appId }.getOrDefault(false)

    // withTimeoutOrNull can not distinguish "no value" from "timed out", so nullable results are wrapped
    private class Optional<T>(val value: T?) {
        companion object {
            val EMPTY = Optional<AppConfigMonitorState>(null)
        }
    }
}
