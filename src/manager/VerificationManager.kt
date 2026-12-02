package com.fantamomo.slack.approver.manager

import com.fantamomo.slack.approver.data.Config
import com.fantamomo.slack.approver.data.Constants.MARKETPLACE_URL
import com.fantamomo.slack.approver.data.RateLimits
import com.fantamomo.slack.approver.data.Settings
import com.fantamomo.slack.approver.data.SharedData
import com.fantamomo.slack.approver.db.CachedVerificationStatusTable
import com.fantamomo.slack.approver.db.InstallRequestTable
import com.fantamomo.slack.approver.decision.DecisionContext
import com.fantamomo.slack.approver.decision.DecisionEngine
import com.fantamomo.slack.approver.model.*
import com.fantamomo.slack.approver.slack.SlackWorkflowService
import com.fantamomo.slack.approver.utils.ExpiringCache
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.*
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.update
import org.jetbrains.exposed.v1.r2dbc.upsert
import org.slf4j.LoggerFactory
import java.net.ConnectException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

// manager to cache and store verifications status
object VerificationManager {
    private val logger = LoggerFactory.getLogger(VerificationManager::class.java)

    // bounded, so not every user who ever opened the app home stays in memory (the database is the real cache)
    private val cache = ExpiringCache<String, VerificationStatus>(maxSize = 5_000, defaultTtl = 10.minutes)

    private const val AUTH_EXTERNAL_CHECK = "https://auth.hackclub.com/api/external/check"
    private const val ALT_CHECK = "http://linkbot.kavyansh.org/check"

    private fun altCheckingEnabled() = SettingsManager.bool(Settings.ALT_CHECKING)

    suspend fun start() {
        while (true) {
            // periodically check verification status of users that have not been verified yet

            val usersToCheck = DatabaseManager.transaction {
                CachedVerificationStatusTable.select(CachedVerificationStatusTable.userId)
                    .where { CachedVerificationStatusTable.verified eq false }
                    .orderBy(CachedVerificationStatusTable.lastChecked, SortOrder.ASC)
                    .limit(50)
                    .map { it[CachedVerificationStatusTable.userId] }
                    .toList()
            }
            for (user in usersToCheck) {
                val status = checkVerificationStatus(user)
                if (status.verified) {
                    handleUserBecameVerified(user)
                    notifyVerificationRestored(user, status)
                }
                // apparently https://auth.hackclub.com/api/external/check does not have RATE-LIMITING???
                // so we still delay
                delay(1.seconds)
            }

            // a verified status was never checked again, so a revoked verification stayed verified forever.
            // Users with approved apps are re-checked regularly, so we notice if they lose their verification
            try {
                recheckVerifiedUsersWithApprovedApps()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to re-check verified users", e)
            }
            delay(5.minutes)
        }
    }

    suspend fun handleUserBecameVerified(userId: String) {
        val pendingRequests = InstallRequestRepository.findPendingOrBlockedRequestsForUser(userId)
        if (AppInfoManager.canBeUsed()) {
            for ((_, appId) in pendingRequests) {
                AppInfoManager.removeFromCache(appId)
            }
        }
        for (record in pendingRequests) {
            val dummyRequest = AppRequested(
                id = record.requestId,
                app = SlackApp(
                    id = record.appId,
                    name = record.appName,
                    description = record.appDescription,
                    helpUrl = "",
                    privacyPolicyUrl = "",
                    appHomepageUrl = record.appUrl ?: "",
                    appDirectoryUrl = record.appUrl ?: "",
                    isAppDirectoryApproved = false,
                    isInternal = false,
                    developerType = record.developerType.value,
                    socketModeEnabled = false,
                    icons = SlackAppIcons.EMPTY,
                    additionalInfo = ""
                ),
                user = SlackUser(id = record.userId, name = "", email = null),
                team = record.teamId?.let { SlackTeam(id = it, name = "", domain = "") },
                enterprise = record.enterpriseId?.let { SlackEnterprise(id = it, name = "", domain = "") },
                scopes = record.scopes.map {
                    SlackScope(
                        name = it.name,
                        description = "",
                        isSensitive = false,
                        tokenType = it.tokenType,
                        isOptional = it in record.optionalScopes,
                        isApproved = false
                    )
                },
                dateCreated = record.requestedAt,
                message = record.message,
                isUserAppCollaborator = record.isUserAppCollaborator,
                previousResolution = null,
                resolution = record.slackResolution?.value?.let { Resolution(it) },
            )

            val previousAltOwner = record.altOwner
            val altOwner = getAltOwner(userId)

            val resolutionMessage = when {
                previousAltOwner == null && altOwner == null -> "Automatically approved after user account verification"

                previousAltOwner == null && altOwner != null ->
                    "Automatically approved because <@$altOwner> (who is verified) claimed this user as an alt account"

                previousAltOwner != null && altOwner == null ->
                    "Automatically approved after the user is now verified and als no longer considered an alt account of <@$previousAltOwner>"

                previousAltOwner != altOwner ->
                    "Automatically approved because the alt account owner changed from <@$previousAltOwner> to <@$altOwner> (who is verified)"

                else ->
                    "Automatically approved after user account verification"
            }

            val scopeRules = InstallRequestRepository.getScopeRules()
            val userRules = InstallRequestRepository.getCustomUserRules(record.userId)
            val isAppRestricted = InstallRequestRepository.isAppRestricted(record.appId)
            val isAppProtected = InstallRequestRepository.isAppProtected(record.appId)
            val previousRequests =
                InstallRequestRepository.findPreviousRequests(record.appId, record.userId, record.requestId)
            val appInfo = if (AppInfoManager.canBeUsed()) runCatching {
                AppInfoManager.getAppInfo(record.appId)
            }.onFailure {
                if (it is kotlinx.coroutines.CancellationException) {
                    currentCoroutineContext().ensureActive()
                }
            }.getOrNull() else null
            val appCommands =
                if (AppCommandManager.isValid()) AppCommandManager.indexCommands(record.appId) else emptyList()
            val commandsAllReadyInUse =
                if (appCommands.isEmpty()) emptyMap()
                else AppCommandManager.findCommandConflicts(record.appId, appCommands.map { it.name })

            val decision = DecisionEngine.evaluate(
                DecisionContext(
                    request = dummyRequest,
                    isUserVerified = true,
                    scopeRules = scopeRules,
                    userRules = userRules,
                    isAppRestricted = isAppRestricted,
                    isAppProtected = isAppProtected,
                    previousRequests = previousRequests,
                    commandsAllReadyInUse = commandsAllReadyInUse,
                    commands = appCommands,
                    // unfurlDomains does currently not influence the decisions
                    unfurlDomains = emptySet(),
                    appInfo = appInfo
                )
            )

            if (decision.status == RequestStatus.APPROVED) {
                // only if nobody changed the request in the meantime (e.g. a team member denied it)
                val newStateId = InstallRequestRepository.updateResolutionIfState(
                    requestId = record.requestId,
                    expectedStateId = record.stateId,
                    newStatus = RequestStatus.APPROVED,
                    resolution = RequestDecision.APPROVED,
                    resolvedBy = "BOT",
                    resolutionMessage = resolutionMessage,
                    actorType = "BOT",
                    action = "AUTO_APPROVE_VERIFIED",
                    reason = RequestDecisionReason.USER_VERIFIED
                ) ?: run {
                    logger.info("Request ${record.requestId} was changed in the meantime, skipping the automatic approval")
                    continue
                }

                if (!SlackManager.approveApp(
                        record.appId,
                        record.teamId,
                        record.enterpriseId.takeIf { record.teamId == null },
                        record.requestId
                    )
                ) {
                    logger.error("Slack did not accept the automatic approval of request ${record.requestId} (${record.appId})")
                }

                SlackWorkflowService.updateReviewMessage(
                    record = record.copy(stateId = newStateId),
                    status = RequestStatus.APPROVED,
                    resolution = RequestDecision.APPROVED,
                    reason = RequestDecisionReason.USER_VERIFIED,
                    resolvedBy = null,
                    resolutionMessage = resolutionMessage
                )

                record.reviewMessageTs?.let { ts ->
                    SlackWorkflowService.postReviewThreadUpdate(
                        record.reviewChannelId ?: Config.SLACK_CHANNEL_REVIEW,
                        ts,
                        null,
                        resolutionMessage
                    )
                }

                SlackWorkflowService.sendDecisionDm(
                    userId = userId,
                    appName = record.appName,
                    requestId = record.requestId,
                    appId = record.appId,
                    status = RequestStatus.APPROVED,
                    reason = RequestDecisionReason.USER_VERIFIED,
                )

                val appText = if (record.appId.startsWith('A')) {
                    "<$MARKETPLACE_URL${record.appId}|${record.appName}>"
                } else {
                    "`${record.appName}`"
                }

                SlackManager.sendTextMessage(
                    Config.SLACK_CHANNEL_LOG,
                    ":white_check_mark: $appText requested by <@$userId> was automatically approved. $resolutionMessage."
                )
            } else if (decision.status == RequestStatus.PENDING_REVIEW && record.status != RequestStatus.PENDING_REVIEW) {
                val statusMessage = when {
                    previousAltOwner == null && altOwner != null ->
                        "Moved to manual review because <@$altOwner> claimed this user as an alt account"
                    previousAltOwner != null && altOwner == null ->
                        "Moved to manual review because the user is no verified and no longer considered an alt account of <@$previousAltOwner>"
                    previousAltOwner != altOwner ->
                        "Moved to manual review because the alt account owner changed from <@$previousAltOwner> to <@$altOwner> (who is verified)"
                    else -> "Moved to manual review after user account verification"
                }

                val stateId = InstallRequestRepository.updateStatusIfState(
                    requestId = record.requestId,
                    expectedStateId = record.stateId,
                    newStatus = RequestStatus.PENDING_REVIEW,
                    actorId = null,
                    actorType = "BOT",
                    action = "STATUS_UPDATE_VERIFIED",
                    reason = decision.reason,
                    message = statusMessage
                ) ?: run {
                    logger.info("Request ${record.requestId} was changed in the meantime, skipping the status update")
                    continue
                }

                SlackWorkflowService.updateReviewMessage(
                    record = record.copy(stateId = stateId),
                    status = RequestStatus.PENDING_REVIEW,
                    resolution = null,
                    reason = decision.reason,
                    resolvedBy = null,
                    resolutionMessage = statusMessage
                )

                record.reviewMessageTs?.let { ts ->
                    SlackWorkflowService.postReviewThreadUpdate(
                        record.reviewChannelId ?: Config.SLACK_CHANNEL_REVIEW,
                        ts,
                        null,
                        statusMessage
                    )
                }
            }
        }
    }

    // how long a verified status is trusted before it is checked again
    private val RECHECK_VERIFIED_AFTER = 1.days

    // how many verified users are re-checked per round (every 5 minutes)
    private const val RECHECK_BATCH_SIZE = 25

    private const val ACTION_VERIFICATION_REVOKED = "VERIFICATION_REVOKED"
    private const val ACTION_VERIFICATION_RESTORED = "VERIFICATION_RESTORED"

    // the new status of a user who was verified (previous), or null if it can not be decided (a check failed), then
    // the previous status is kept. Pure, so it can be tested.
    internal fun evaluateRecheck(
        previous: VerificationStatus,
        provider: VerificationStatus?,
        altCheckingEnabled: Boolean,
        alt: AltResult?,
        mainAccountStatus: VerificationStatus?,
    ): VerificationStatus? {
        // OVERRIDDEN is set manually for users the provider does not know (it would say not_found), so it stays
        if (previous == VerificationStatus.OVERRIDDEN) return VerificationStatus.OVERRIDDEN
        if (provider == null) return null
        if (provider.verified) return provider
        if (!altCheckingEnabled) {
            // we can not confirm the alt account anymore (an admin disabled it), so we don't revoke it either
            return if (previous == VerificationStatus.ALT) null else provider
        }
        if (alt == null) return null
        if (!alt.isAlt || alt.mainAccount == null) return provider
        if (mainAccountStatus == null) return null
        return if (mainAccountStatus.verified) VerificationStatus.ALT else provider
    }

    private suspend fun recheckVerifiedUsersWithApprovedApps() {
        val due = Clock.System.now() - RECHECK_VERIFIED_AFTER
        val users = DatabaseManager.transaction {
            CachedVerificationStatusTable.select(
                CachedVerificationStatusTable.userId,
                CachedVerificationStatusTable.verificationStatus
            )
                .where {
                    (CachedVerificationStatusTable.verified eq true) and
                            // manual overrides are never re-checked
                            (CachedVerificationStatusTable.verificationStatus neq VerificationStatus.OVERRIDDEN) and
                            (CachedVerificationStatusTable.lastChecked less due) and
                            (CachedVerificationStatusTable.userId inSubQuery InstallRequestTable
                                .select(InstallRequestTable.userId)
                                .where { InstallRequestTable.status eq RequestStatus.APPROVED })
                }
                .orderBy(CachedVerificationStatusTable.lastChecked, SortOrder.ASC)
                .limit(RECHECK_BATCH_SIZE)
                .map { it[CachedVerificationStatusTable.userId] to it[CachedVerificationStatusTable.verificationStatus] }
                .toList()
        }
        if (users.isEmpty()) return
        logger.info("Re-checking the verification of ${users.size} verified users with approved apps")
        for ((userId, previous) in users) {
            recheckVerifiedUser(userId, previous)
            delay(1.seconds)
        }
    }

    // checks a (previously) verified user again, stores the result and handles a lost verification.
    // Returns the new status, or null if it could not be checked (the previous status stays)
    private suspend fun recheckVerifiedUser(userId: String, previous: VerificationStatus): VerificationStatus? {
        if (previous == VerificationStatus.OVERRIDDEN) return previous
        val previousMainAccount = if (previous == VerificationStatus.ALT) getAltOwnerFromDatabase(userId) else null
        val altEnabled = altCheckingEnabled()

        val provider = fetchProviderStatus(userId)
        val alt = if (provider != null && !provider.verified && altEnabled) fetchAlt(userId) else null
        val mainAccountStatus = alt?.mainAccount?.takeIf { alt.isAlt && it != userId }?.let { fetchProviderStatus(it) }

        val status = evaluateRecheck(previous, provider, altEnabled, alt, mainAccountStatus)
        val now = Clock.System.now()

        if (status == null) {
            // try again in an hour, instead of on every round
            logger.warn("Could not re-check the verification of $userId, keeping $previous")
            DatabaseManager.transaction {
                CachedVerificationStatusTable.update({ CachedVerificationStatusTable.userId eq userId }) {
                    it[lastChecked] = now - RECHECK_VERIFIED_AFTER + 1.hours
                }
            }
            return null
        }

        val mainAccount = if (status == VerificationStatus.ALT) alt?.mainAccount else null
        DatabaseManager.transaction {
            CachedVerificationStatusTable.upsert(
                CachedVerificationStatusTable.userId,
                where = { CachedVerificationStatusTable.userId eq userId }
            ) {
                it[CachedVerificationStatusTable.userId] = userId
                it[CachedVerificationStatusTable.verificationStatus] = status
                it[CachedVerificationStatusTable.verified] = status.verified
                it[CachedVerificationStatusTable.mainAccount] = mainAccount
                it[CachedVerificationStatusTable.lastChecked] = now
            }
        }
        cache.put(userId, status, cacheDuration(status))

        if (!status.verified) {
            logger.warn("User $userId lost the verification ($previous -> $status)")
            try {
                handleUserLostVerification(userId, previous, previousMainAccount, status)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to handle the lost verification of $userId", e)
            }
        } else if (previous != status || previousMainAccount != mainAccount) {
            logger.info("Verification of $userId changed ($previous -> $status), still verified")
        }
        return status
    }

    private fun describeStatus(status: VerificationStatus, mainAccount: String?): String =
        if (status == VerificationStatus.ALT && mainAccount != null) "alt account of <@$mainAccount>"
        else "`${status.value}`"

    // the user was verified and is not anymore, every app approved for them is reported in its review thread (once).
    // Nothing is uninstalled automatically: the app may be used by others, so the team decides (Restrict / Undo)
    private suspend fun handleUserLostVerification(
        userId: String,
        previous: VerificationStatus,
        previousMainAccount: String?,
        status: VerificationStatus,
    ) {
        // one report per app (in the thread of its most recent approved request), not one per request
        val approved = InstallRequestRepository.findApprovedRequestsForUser(userId).distinctBy { it.appId }
        val reported = mutableListOf<InstallRequestRecord>()

        for (record in approved) {
            val last = InstallRequestRepository.latestHistoryAction(
                record.requestId,
                listOf(ACTION_VERIFICATION_REVOKED, ACTION_VERIFICATION_RESTORED)
            )
            // already reported, and not restored in the meantime
            if (last == ACTION_VERIFICATION_REVOKED) continue

            val approvedAutomatically = record.resolvedBy == null || record.resolvedBy == "BOT"
            val message = "Requester is no longer verified (${describeStatus(previous, previousMainAccount)} -> `${status.value}`)"
            InstallRequestRepository.addHistoryNote(
                record, "BOT", ACTION_VERIFICATION_REVOKED, RequestDecisionReason.USER_UNVERIFIED, message
            )
            reported += record

            val ts = record.reviewMessageTs ?: continue
            val text = buildString {
                append(":warning: <@$userId> is no longer verified (was ${describeStatus(previous, previousMainAccount)}, now `${status.value}`).")
                if (approvedAutomatically) {
                    append(" This app was approved automatically while the user was verified.")
                    append(" It stays installed: please check whether it should, and use *Restrict* or *Undo* on the request above if not.")
                } else {
                    append(" This app was approved manually by <@${record.resolvedBy}>, so it stays installed.")
                }
            }
            SlackWorkflowService.postReviewThreadUpdate(record.reviewChannelId ?: Config.SLACK_CHANNEL_REVIEW, ts, null, text)
        }

        if (reported.isNotEmpty()) {
            SlackManager.sendTextMessage(
                Config.SLACK_CHANNEL_LOG,
                ":warning: <@$userId> is no longer verified (now `${status.value}`). ${reported.size} approved " +
                        "app${if (reported.size == 1) "" else "s"} of this user should be checked: " +
                        reported.joinToString(", ") { appLink(it) }
            )
        }
    }

    // the user is verified again, the review threads where we reported the lost verification get an update
    private suspend fun notifyVerificationRestored(userId: String, status: VerificationStatus) {
        try {
            for (record in InstallRequestRepository.findApprovedRequestsForUser(userId).distinctBy { it.appId }) {
                val last = InstallRequestRepository.latestHistoryAction(
                    record.requestId,
                    listOf(ACTION_VERIFICATION_REVOKED, ACTION_VERIFICATION_RESTORED)
                )
                if (last != ACTION_VERIFICATION_REVOKED) continue
                InstallRequestRepository.addHistoryNote(
                    record, "BOT", ACTION_VERIFICATION_RESTORED, RequestDecisionReason.USER_VERIFIED,
                    "Requester is verified again (`${status.value}`)"
                )
                record.reviewMessageTs?.let { ts ->
                    SlackWorkflowService.postReviewThreadUpdate(
                        record.reviewChannelId ?: Config.SLACK_CHANNEL_REVIEW, ts, null,
                        ":white_check_mark: <@$userId> is verified again (`${status.value}`)."
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Failed to report the restored verification of $userId", e)
        }
    }

    private fun appLink(record: InstallRequestRecord): String =
        if (record.appId.startsWith('A')) "<$MARKETPLACE_URL${record.appId}|${record.appName}>" else "`${record.appName}`"

    fun isVerifiedCached(userId: String): Boolean {
        return cache[userId]?.verified == true
    }

    suspend fun isVerified(userId: String, ignoreCache: Boolean = false): Boolean {
        return getVerificationInfo(userId, ignoreCache).isVerified
    }

    suspend fun getAltOwner(userId: String): String? = checkAlt(userId).let { if (it.first) it.second else null }

    suspend fun getVerificationInfo(
        userId: String,
        ignoreCache: Boolean = false
    ): VerificationInfo {
        val cached = if (ignoreCache) null else cache[userId]
        if (cached != null) {
            return VerificationInfo(
                isVerified = cached.verified,
                altOwner = if (cached == VerificationStatus.ALT) getAltOwnerFromDatabase(userId) else null
            )
        }

        val status = checkVerificationStatus(userId, ignoreCache = ignoreCache)
        cache.put(userId, status, cacheDuration(status))

        return VerificationInfo(
            isVerified = status.verified,
            altOwner = if (status == VerificationStatus.ALT) getAltOwnerFromDatabase(userId) else null
        )
    }

    private suspend fun getAltOwnerFromDatabase(userId: String): String? {
        return DatabaseManager.transaction {
            CachedVerificationStatusTable
                .select(CachedVerificationStatusTable.mainAccount)
                .where { CachedVerificationStatusTable.userId eq userId }
                .singleOrNull()
                ?.get(CachedVerificationStatusTable.mainAccount)
        }
    }

    private suspend fun checkVerificationStatus(
        userId: String,
        ignoreCache: Boolean = false,
        users: MutableSet<String> = mutableSetOf()
    ): VerificationStatus {
        // used to prevent circular dependencies in the alt detection progress
        if (!users.add(userId)) {
            logger.warn("Detected circular dependency for user $userId in ${users.joinToString(", ")}")
            return VerificationStatus.NOT_FOUND
        }

        try {
            val databaseValue = DatabaseManager.transaction {
                CachedVerificationStatusTable.select(
                    CachedVerificationStatusTable.verificationStatus,
                    CachedVerificationStatusTable.lastChecked
                )
                    .where { CachedVerificationStatusTable.userId eq userId }
                    .singleOrNull()
                    ?.let { it[CachedVerificationStatusTable.verificationStatus] to it[CachedVerificationStatusTable.lastChecked] }
            }
            if (databaseValue != null) {
                val (status, lastChecked) = databaseValue
                if (status.verified) {
                    // a manual override is never checked again (the provider does not know about it)
                    if (status == VerificationStatus.OVERRIDDEN) return status
                    // a verified status does not stay valid forever, but a failed check must not take it away
                    if (Clock.System.now() < lastChecked + RECHECK_VERIFIED_AFTER) return status
                    return recheckVerifiedUser(userId, status) ?: status
                }
                if (!ignoreCache) {
                    val expiration = lastChecked + cacheDuration(status)
                    if (Clock.System.now() < expiration) return status
                }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) {
                currentCoroutineContext().ensureActive()
            }
            logger.warn("Failed to get verification status for user $userId from database: ${e.message}")
        }

        val provider = checkProvider(userId)
        // if the auth provider tells us that the account is not verified, we check if the account is an alt account
        if (!provider.verified) {
            // that is pretty crazy

            // so first check if the account is an alt account
            val alt = checkAlt(userId)
            // is it an alt account?
            if (alt.first) {
                // then check if the parent account is verified
                val parentAccount = checkVerificationStatus(alt.second, ignoreCache, users)
                if (parentAccount.verified) {
                    // only write to the database if the parent account is verified.
                    // It would be too complex to check the parent account always when the alt account is checked,
                    // so instead of rewriting the whole system, we set ALT as a verified status
                    // and only write to the database if the parent account is verified
                    DatabaseManager.transaction {
                        CachedVerificationStatusTable.upsert(
                            CachedVerificationStatusTable.userId,
                            where = { CachedVerificationStatusTable.userId eq userId }
                        ) {
                            it[CachedVerificationStatusTable.userId] = userId
                            it[CachedVerificationStatusTable.verificationStatus] = VerificationStatus.ALT
                            it[CachedVerificationStatusTable.verified] = VerificationStatus.ALT.verified
                            it[CachedVerificationStatusTable.mainAccount] = alt.second
                            it[CachedVerificationStatusTable.lastChecked] = Clock.System.now()
                        }
                    }
                    return VerificationStatus.ALT
                }
            }
        }
        // not an alt account or any other issue, so we just return the status from hca
        return provider
    }

    private suspend fun checkProvider(userId: String): VerificationStatus {
        val status = fetchProviderStatus(userId) ?: return VerificationStatus.NOT_FOUND
        DatabaseManager.transaction {
            CachedVerificationStatusTable.upsert(
                CachedVerificationStatusTable.userId,
                where = { CachedVerificationStatusTable.userId eq userId }
            ) {
                it[CachedVerificationStatusTable.userId] = userId
                it[CachedVerificationStatusTable.verificationStatus] = status
                it[CachedVerificationStatusTable.verified] = status.verified
                // the provider never says "alt", if it is still an alt, it is written again by checkVerificationStatus
                it[CachedVerificationStatusTable.mainAccount] = null
                it[CachedVerificationStatusTable.lastChecked] = Clock.System.now()
            }
        }
        return status
    }

    // the status from the auth provider, or null if we could not get it (network error, invalid response, ...),
    // so a failure is never confused with a real status
    // maybe I overreacted with the try-cache's in the following function
    private suspend fun fetchProviderStatus(userId: String): VerificationStatus? {
        val response = try {
            RateLimits.AUTH_CHECK.withLimit {
                SharedData.httpClient.get(AUTH_EXTERNAL_CHECK) {
                    parameter("slack_id", userId)
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Failed to check verification status for user $userId", e)
            return null
        }
        val text = try {
            response.bodyAsText()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Failed to receive body for user $userId", e)
            return null
        }
        val body = try {
            SharedData.json.parseToJsonElement(text)
        } catch (e: Exception) {
            logger.error("Failed to parse JSON for user $userId: $text", e)
            return null
        }
        val result = ((body as? JsonObject)?.get("result") as? JsonPrimitive)?.contentOrNull
        if (result == null) {
            logger.error("Failed to get result for user $userId from $text")
            return null
        }
        val parsedResult = VerificationStatus.entries.find { it.value.equals(result, true) }
        if (parsedResult == null) {
            logger.error("Failed to parse result for user $userId: $result")
            return null
        }
        return parsedResult
    }

    private suspend fun checkAlt(userId: String): Pair<Boolean, String> {
        if (!altCheckingEnabled()) return false to ""
        val result = fetchAlt(userId) ?: return false to ""
        return result.isAlt to (result.mainAccount ?: "")
    }

    internal data class AltResult(val isAlt: Boolean, val mainAccount: String?)

    // null if we could not find it out (the alt checker is not reachable, invalid response, ...)
    private suspend fun fetchAlt(userId: String): AltResult? {
        val notAlt = AltResult(false, null)
        val response = try {
            SharedData.httpClient.get(ALT_CHECK) {
                parameter("slack_id", userId)
            }
        } catch (_: ConnectException) {
            logger.warn("Failed to connect to $ALT_CHECK")
            return null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Failed to check alt for user $userId: $e")
            return null
        }
        if (response.status == HttpStatusCode.NotFound) return notAlt
        if (!response.status.isSuccess()) {
//            logger.warn("Failed to check alt for user $userId: ${response.status.description}")
            return null
        }
        val body = try {
            SharedData.json.parseToJsonElement(response.bodyAsText()).jsonObject
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) currentCoroutineContext().ensureActive()
            logger.error("Failed to parse alt check response for user $userId: $e")
            return null
        }
        if ((body["is_alt"] as? JsonPrimitive)?.booleanOrNull != true) {
            return notAlt
        }
        val mainAccount = ((body["object"] as? JsonObject)
            ?.get("parent_slack_id") as? JsonPrimitive)
            ?.contentOrNull
            ?: return null

        return AltResult(true, mainAccount)
    }

    private fun cacheDuration(status: VerificationStatus): Duration = when (status) {
        VerificationStatus.NEEDS_SUBMISSION -> 10.minutes
        VerificationStatus.PENDING -> 5.minutes
        VerificationStatus.VERIFIED_ELIGIBLE -> 1.days
        VerificationStatus.VERIFIED_BUT_OVER_18 -> 1.days
        VerificationStatus.REJECTED -> 10.minutes
        VerificationStatus.NOT_FOUND -> 10.minutes
        VerificationStatus.OVERRIDDEN -> 1.days
        VerificationStatus.ALT -> 1.days
    }
}