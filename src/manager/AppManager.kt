package com.fantamomo.slack.approver.manager

import com.fantamomo.slack.approver.data.Config
import com.fantamomo.slack.approver.data.Constants.MARKETPLACE_URL
import com.fantamomo.slack.approver.data.RateLimits
import com.fantamomo.slack.approver.data.SharedData
import com.fantamomo.slack.approver.decision.DecisionContext
import com.fantamomo.slack.approver.decision.DecisionEngine
import com.fantamomo.slack.approver.model.AppRequested
import com.fantamomo.slack.approver.model.RequestDecision
import com.fantamomo.slack.approver.model.RequestDecisionReason
import com.fantamomo.slack.approver.model.RequestStatus
import com.fantamomo.slack.approver.slack.SlackWorkflowService
import com.fantamomo.slack.approver.utils.randomString
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.CancellationException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.minutes

// the class which gets the requests, forwards them to other classes
object AppManager {
    private val logger = LoggerFactory.getLogger(AppManager::class.java)

    private val requests = Channel<AppRequested>(Channel.UNLIMITED)
    private val running = CompletableDeferred<Unit>()

    private var firstListRequestRun: Boolean = true

    private val interval = 5.minutes

    private val domainRegex = Regex("""(?i)\b(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}\b""")

    @Suppress("PropertyName")
    @Serializable
    private class ResponseMetadata(val next_cursor: String)

    @Suppress("PropertyName")
    @Serializable
    private class Response(val app_requests: List<AppRequested>, val response_metadata: ResponseMetadata?)

    suspend fun start() = coroutineScope {
        launch {
            running.await()
            this@coroutineScope.cancel(null)
        }

        launch {
            while (true) {
                // get all pending requests, maybe we missed one
                val requests: MutableList<AppRequested> = mutableListOf()
                // only if every list call succeeded, we know the complete set of pending requests.
                // Otherwise, we would treat all requests we could not load as "resolved by a third party"
                var complete = true
                try {
                    requests.addAll(listAppRequests(null))
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    complete = false
                    logger.error("Error loading initial requests from Slack API", e)
                }
                for (workspace in SharedData.workspaces) {
                    try {
                        requests.addAll(listAppRequests(workspace))
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        complete = false
                        logger.error("Error loading requests from Slack API for workspace $workspace", e)
                    }
                }

                try {
                    // the same request can be returned by the enterprise and the workspace list
                    checkCurrentPendingRequests(requests.distinctBy { it.id }, complete)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    logger.error("Error checking the current pending requests", e)
                }

                firstListRequestRun = false

                delay(interval)
            }
        }

        while (isActive && !running.isCompleted) {
            val request = requests.receive()
            launch {
                // an exception must not cancel the whole AppManager (and with it the polling loop)
                try {
                    handleRequest(request)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    logger.error("Failed to handle request ${request.id}", e)
                }
            }
        }
    }

    private suspend fun checkCurrentPendingRequests(requests: List<AppRequested>, complete: Boolean) {
        val requestIds = requests.mapTo(HashSet(requests.size)) { it.id }
        val pendingRequests = InstallRequestRepository.allPendingRequests()

        if (requests.isEmpty() && pendingRequests.isEmpty()) return

        val newRequests = requests.filter { it.id !in pendingRequests }
        // if we could not load all pending requests from slack, we can not know which requests are no longer pending
        val noLongerRequests = if (complete) pendingRequests.filter { it !in requestIds } else emptyList()
        if (!complete) logger.warn("Could not load all pending requests from Slack, skipping the check for requests which are no longer pending")

        logger.info("Found ${newRequests.size} new requests and ${noLongerRequests.size} which are no longer pending (there are currently ${requests.size} pending requests)")
        incomingAppRequests(newRequests)

        // the problem is noLongerRequests, all those requests are no longer pending, and that means a third party has approved or rejected the request
        // we have NO good way to figure out what happened to those requests (if are now approved or rejected)
        // so we set them in our system as withdrawn, and close the threads for those requests

        for (request in noLongerRequests) {
            try {
                handleNoLongerPendingRequest(request)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                logger.warn("Error processing a no longer pending request: $request", e)
            }
        }
    }

    private suspend fun handleNoLongerPendingRequest(requestId: String) {
        val request = InstallRequestRepository.getRequest(requestId)

        if (request == null) {
            // this should be impossible to happen, but just in case
            logger.warn("No request found for requestId: $requestId")
            return
        }
        if (request.resolution != null) {
            // also impossible to happen, but just in case
            logger.warn("Request (no longer pending) already resolved for requestId: $requestId")
            return
        }

        val stateId = InstallRequestRepository.updateResolutionIfState(
            requestId = requestId,
            expectedStateId = request.stateId,
            newStatus = RequestStatus.WITHDRAWN,
            resolution = RequestDecision.WITHDRAWN,
            resolvedBy = "THIRD_PARTY",
            resolutionMessage = "The request was resolved by a third party ${if (firstListRequestRun) "while the program was offline" else "in the last $interval"}",
            actorType = "SLACK",
            action = "WITHDRAW",
            reason = RequestDecisionReason.THIRD_PARTY
        ) ?: run {
            // a team member resolved it in the meantime (which is probably why it is no longer pending)
            logger.info("Request $requestId was changed in the meantime, not marking it as resolved by a third party")
            return
        }

        SlackWorkflowService.updateReviewMessage(
            record = request.copy(stateId = stateId),
            status = RequestStatus.WITHDRAWN,
            resolution = RequestDecision.WITHDRAWN,
            reason = RequestDecisionReason.THIRD_PARTY,
            resolvedBy = null,
            resolutionMessage = null
        )

        request.reviewMessageTs?.let { ts ->
            SlackWorkflowService.postReviewThreadUpdate(
                request.reviewChannelId ?: Config.SLACK_CHANNEL_REVIEW,
                reviewMessageTs = ts,
                actorId = null,
                actionText = "resolved the request ${if (firstListRequestRun) "while the program was offline" else "in the last $interval"}",
                reason = null,
                actorName = "Someone"
            )
        }

        // we don't send the decision dm because it wasn't actually resolved by us
//        SlackWorkflowService.sendDecisionDm(
//            userId = request.userId,
//            appName = request.appName,
//            requestId = requestId,
//            appId = request.appId,
//            status = RequestStatus.APPROVED,
//            reason = null,
//            resolvedBy = "Someone"
//        )

        val appText =
            if (request.appId.startsWith('A')) "<$MARKETPLACE_URL${request.appId}|${request.appName}>" else "`${request.appName}`"


        SlackManager.sendTextMessage(
            Config.SLACK_CHANNEL_LOG,
            ":question: The request of <@${request.userId}> for $appText was resolved by someone"
        )
    }

    suspend fun listAppRequests(workspace: String?): List<AppRequested> {
        var cursor: String? = ""

        val foundRequests = mutableListOf<AppRequested>()

        while (cursor != null) {
            val response = RateLimits.ADMIN_APPS_REQUESTS_LIST.withLimit(low = true) {
                SharedData.httpClient.get("https://slack.com/api/admin.apps.requests.list") {
                    bearerAuth(Config.SLACK_USER_TOKEN)
                    parameter("limit", 100)
                    parameter("certified", true)
                    if (workspace != null) {
                        parameter("team_id", workspace)
                    } else {
                        parameter("enterprise_id", SharedData.enterpriseId)
                    }
                    if (cursor != "") {
                        parameter("cursor", cursor)
                    }
                }
            }
            if (response.status.isSuccess()) {
                val text = response.bodyAsText()
                val json = try {
                    SharedData.json.decodeFromString<Response>(text)
                } catch (e: SerializationException) {
                    // slack returns {"ok": false, "error": "..."} on errors, which can not be parsed as a Response
                    throw IllegalStateException("Failed to parse admin.apps.requests.list response: ${text.take(500)}", e)
                }
                val appRequests = json.app_requests
                if (appRequests.isEmpty()) break
                foundRequests.addAll(appRequests)
                if (json.response_metadata != null) {
                    cursor = json.response_metadata.next_cursor.ifBlank { null }
                } else {
                    break
                }
            } else {
                // previously this retried the same cursor forever, now the caller decides what to do
                throw IllegalStateException("Failed to load app requests (workspace=$workspace): ${response.status}")
            }
        }
        return foundRequests
    }

    // ids of requests which are currently handled, the same request can arrive via event and via polling at the same time
    private val inFlightRequests: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    suspend fun handleRequest(request: AppRequested) {
        if (!inFlightRequests.add(request.id)) {
            logger.info("Ignoring request {}, it is already being handled", request.id)
            return
        }
        try {
            handleRequestInternal(request)
        } finally {
            inFlightRequests.remove(request.id)
        }
    }

    private suspend fun handleRequestInternal(request: AppRequested) {
        if (InstallRequestRepository.exists(request.id)) {
            logger.info("Ignoring duplicate request: {}", request.id)
            return
        }
        logger.info("Handling request: {}", request.id)

        if (AppInfoManager.canBeUsed()) {
            AppInfoManager.removeFromCache(request.app.id)
        }

        val verificationInfo = VerificationManager.getVerificationInfo(request.user.id)
        val scopeRules = InstallRequestRepository.getScopeRules()
        val userRules = InstallRequestRepository.getCustomUserRules(request.user.id)
        val isAppRestricted = InstallRequestRepository.getAppRestriction(request.app.id)
            ?.blocksRequest(request.dateCreated) == true
        val isAppProtected = InstallRequestRepository.isAppProtected(request.app.id)
        val previousRequests =
            InstallRequestRepository.findPreviousRequests(request.app.id, request.user.id, request.id)
        val appInfo = if (AppInfoManager.canBeUsed()) AppInfoManager.getAppInfo(request.app.id) else null
        val appCommands =
            if (AppCommandManager.isValid()) AppCommandManager.indexCommands(request.app.id) else emptyList()
        val commandsAllReadyInUse =
            if (appCommands.isEmpty()) emptyMap()
            else AppCommandManager.findCommandConflicts(request.app.id, appCommands.map { it.name })

        // the app request has a domain field, but I didn't figure out what it does, because it seems always empty,
        // so I log if it is not empty to figure out what it does
        if (request.domains.isNotEmpty()) logger.info(
            "App request (${request.id} of ${request.app.id}) has domains: ${
                request.domains.joinToString(
                    ", "
                )
            }"
        )

        // because of that we're using a hacky way, which might break in the future, but it works now
        val unfurlDomains = request.scopes
            .asSequence()
            .filter { it.name.startsWith("links", ignoreCase = true) }
            .map { it.description }
            .flatMap { domainRegex.findAll(it) }
            .map { match -> match.value }
            .toSet()

        val decisionContext = DecisionContext(
            request = request,
            isUserVerified = verificationInfo.isVerified,
            scopeRules = scopeRules,
            userRules = userRules,
            isAppRestricted = isAppRestricted,
            isAppProtected = isAppProtected,
            previousRequests = previousRequests,
            commandsAllReadyInUse = commandsAllReadyInUse,
            commands = appCommands,
            unfurlDomains = unfurlDomains,
            appInfo = appInfo
        )
        val decision = DecisionEngine.evaluate(decisionContext)

        val stateId = randomString(20)

        val reviewTs =
            SlackWorkflowService.postInitialReviewMessage(request, verificationInfo.isVerified, verificationInfo.altOwner, decision, decisionContext, stateId)
        InstallRequestRepository.saveRequest(request, verificationInfo.isVerified, verificationInfo.altOwner, decision, reviewTs, stateId)

        if (decision.status == RequestStatus.APPROVED && decision.reason != RequestDecisionReason.SLACK_AUTOMATION) {
            if (!SlackManager.approveApp(request.app.id, request.team?.id, request.enterprise?.id, request.id)) {
                logger.error("Slack did not accept the automatic approval of request ${request.id} (${request.app.id})")
            }
        }

        SlackWorkflowService.sendDecisionDm(
            userId = request.user.id,
            appName = request.app.name,
            requestId = request.id,
            appId = request.app.id,
            status = decision.status,
            reason = decision.reason,
            relevantScopes = decision.relevantRestrictedScopes,
            relevantCommands = decision.relevantCommands,
            optionalReviewScopes = decision.optionalReviewScopes,
        )

        SlackWorkflowService.logInitialTransparencyEvent(request, decision)
    }

    suspend fun incomingAppRequest(request: AppRequested) {
        requests.send(request)
    }

    suspend fun incomingAppRequests(collection: Collection<AppRequested>) {
        for (request in collection) {
            requests.send(request)
        }
    }
}
