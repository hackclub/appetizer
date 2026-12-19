package com.fantamomo.slack.approver.slack

import com.fantamomo.slack.approver.data.Config
import com.fantamomo.slack.approver.manager.ApprovalsChannelManager
import com.fantamomo.slack.approver.manager.ReviewAnchorManager
import com.fantamomo.slack.approver.manager.CommandManager
import com.fantamomo.slack.approver.manager.CommandOwnership
import com.fantamomo.slack.approver.manager.InstallRequestRepository
import com.fantamomo.slack.approver.manager.SlackManager
import com.fantamomo.slack.approver.manager.SlackScopeCatalog
import com.fantamomo.slack.approver.manager.VerificationManager
import com.fantamomo.slack.approver.model.*
import com.fantamomo.slack.approver.slack.appinfo.AppDetailsService
import com.fantamomo.slack.approver.slack.appinfo.AppInfoHandler
import com.fantamomo.slack.approver.slack.appinfo.CommandAppsHandler
import com.fantamomo.slack.approver.slack.appinfo.UserAppsHandler
import com.fantamomo.slack.approver.slack.appinfo.AppInfoViews
import com.fantamomo.slack.approver.slack.appinfo.AppLookup
import com.fantamomo.slack.approver.utils.ExpiringCache
import io.ktor.http.*
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Clock

// handler for managing interactions from slack and response to them
object SlackInteractionHandler {
    private val logger = LoggerFactory.getLogger(SlackInteractionHandler::class.java)

    fun isAdmin(userId: String): Boolean = userId in Config.ADMIN_USERS

    // the rule patterns an admin was warned about (they match no known scope), submitting the same pattern again
    // saves it anyway (Slack may have added a scope that is not in our list yet)
    private val patternWarnings = ExpiringCache<String, String>(maxSize = 200, defaultTtl = 10.minutes)

    // Checks a view submission before Slack gets its answer, which is the only moment errors can be shown on the
    // inputs of a modal. Returns the response for Slack (response_action: errors), or null if the submission is
    // fine and is handled as usual. Must be fast (Slack waits at most 3 seconds) and does no I/O.
    fun validateViewSubmission(payload: String): JsonObject? = try {
        validateViewSubmission(Json.parseToJsonElement(payload).jsonObject)
    } catch (e: Exception) {
        logger.warn("Could not validate view submission", e)
        null
    }

    fun validateViewSubmission(payload: JsonObject): JsonObject? {
        try {
            if (payload["type"]?.jsonPrimitive?.contentOrNull != "view_submission") return null
            val view = payload["view"] as? JsonObject ?: return null
            val callbackId = view["callback_id"]?.jsonPrimitive?.contentOrNull ?: return null
            if (callbackId != "modal_scope_rule_submit" && callbackId != "modal_user_rule_submit") return null
            val userId = (payload["user"] as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull ?: return null
            if (!isAdmin(userId)) return null

            val values = view["state"]?.jsonObject?.get("values") as? JsonObject
            val raw = extractInputValue(values, "pattern_block", "pattern_input")?.trim()
            // user rules use * for an empty pattern
            val pattern = if (raw.isNullOrEmpty() && callbackId == "modal_user_rule_submit") "*" else raw.orEmpty()
            val scopeType = extractSelectedOption(values, "scope_type_block", "scope_type_input")
                ?.let { runCatching { ScopeType.valueOf(it) }.getOrNull() } ?: ScopeType.BOTH

            val problem = SlackScopeCatalog.validatePattern(pattern, scopeType) ?: return null
            val key = "$userId:$callbackId"
            if (!problem.invalid) {
                // the second submission of the same pattern is saved anyway
                if (patternWarnings[key] == "$pattern|$scopeType") {
                    patternWarnings.remove(key)
                    logger.info("User $userId saves the pattern $pattern although it matches no known scope")
                    return null
                }
                patternWarnings[key] = "$pattern|$scopeType"
            }
            val message = if (problem.invalid) problem.message else "${problem.message} Submit again to save it anyway."
            return buildJsonObject {
                put("response_action", "errors")
                putJsonObject("errors") {
                    put("pattern_block", message)
                }
            }
        } catch (e: Exception) {
            logger.warn("Could not validate view submission", e)
            return null
        }
    }

    suspend fun handlePayload(payloadJsonString: String, type: String? = null) {
        val element = Json.parseToJsonElement(payloadJsonString)
        val jsonObject = element.jsonObject
        handlePayload(jsonObject, type)
    }

    suspend fun handlePayload(jsonObject: JsonObject, type: String? = null) {
        try {
            val type = type ?: jsonObject["type"]?.jsonPrimitive?.content ?: return

            logger.info("Received slack payload of type $type")

            when (type) {
                "block_actions" -> handleBlockActions(jsonObject)
                "view_submission" -> handleViewSubmission(jsonObject)
                "slash_commands" -> handleSlashCommands(jsonObject)
                else -> logger.warn("Unhandled Slack interaction type: $type")
            }
        } catch (e: Exception) {
            logger.error("Error processing Slack interaction payload", e)
        }
    }

    private suspend fun handleSlashCommands(jsonObject: JsonObject) {
        val command = jsonObject["command"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("command is missing")
        val responseUrl = jsonObject["response_url"]?.jsonPrimitive?.contentOrNull
            ?.let { Url(it) }
            ?: throw IllegalArgumentException("response_url is missing")
        // we post replies to the response url, so it must point to slack (and nowhere else)
        if (responseUrl.protocol != URLProtocol.HTTPS || responseUrl.host != "hooks.slack.com") {
            logger.warn("Ignoring slash command with an unexpected response_url host: ${responseUrl.host}")
            return
        }
        if (command != Config.SLACK_SLASH_COMMAND) {
            logger.warn("Received slash command with unexpected command '$command'. Command must be '${Config.SLACK_SLASH_COMMAND}', maybe check the config or the app's slash command configuration.")
            SlackWorkflowService.sendUnknownCommandMessage(responseUrl)
            return
        }
        val userId = jsonObject["user_id"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("user_id is missing")
        val text = jsonObject["text"]?.jsonPrimitive?.contentOrNull ?: throw IllegalArgumentException("text is missing")

        // "info" and "command" are the only subcommands team members can use, everything else is for admins only
        val subcommand = text.trim().substringBefore(' ').lowercase()
        if (subcommand == "command" || subcommand == "cmd") {
            if (!isAdmin(userId) && !InstallRequestRepository.isTeamMemberAuthorized(userId)) {
                logger.warn("Unauthorized user attempted to use the command command: $userId")
                openUnauthorizedError(responseUrl)
                return
            }
            val slashCommand = CommandOwnership.parseCommand(text.trim().split(Regex("\\s+")).getOrNull(1))
            if (slashCommand == null) {
                SlackManager.sendEphemeral(responseUrl) {
                    section { markdownText(":information_source: Usage: `${Config.SLACK_SLASH_COMMAND} command </command>`, e.g. `${Config.SLACK_SLASH_COMMAND} command /remind`") }
                }
                return
            }
            val triggerId = jsonObject["trigger_id"]?.jsonPrimitive?.contentOrNull
            if (triggerId.isNullOrBlank()) {
                logger.warn("Slash command without trigger_id, can not open the command apps modal")
                return
            }
            CommandAppsHandler.open(userId, triggerId, slashCommand)
            return
        }
        if (subcommand == "info") {
            if (!isAdmin(userId) && !InstallRequestRepository.isTeamMemberAuthorized(userId)) {
                logger.warn("Unauthorized user attempted to use the info command: $userId")
                openUnauthorizedError(responseUrl)
                return
            }
            val input = text.trim().substringAfter(' ', "").trim()
            if (input.isEmpty()) {
                SlackManager.sendEphemeral(responseUrl) {
                    section { markdownText(":information_source: Usage: `${Config.SLACK_SLASH_COMMAND} info <app>`\n${AppLookup.USAGE}") }
                }
                return
            }
            val triggerId = jsonObject["trigger_id"]?.jsonPrimitive?.contentOrNull
            if (triggerId.isNullOrBlank()) {
                logger.warn("Slash command without trigger_id, can not open the info modal")
                return
            }
            AppInfoHandler.open(userId, triggerId, input)
            return
        }

        if (userId !in Config.ADMIN_USERS) {
            logger.warn("Unauthorized user attempted to use slash command: $userId")
            openUnauthorizedError(responseUrl)
            return
        }
        if (text.isBlank()) {
            SlackWorkflowService.sendHelpMessage(responseUrl)
            return
        }
        logger.debug("Received slash command: $text")
        if (subcommand == "user" || subcommand == "apps") {
            val target = CommandManager.parseUser(text.trim().split(Regex("\\s+")).getOrNull(1))
            if (target == null) {
                SlackManager.sendEphemeral(responseUrl) {
                    section { markdownText("${CommandManager.USER_USAGE} Usage: `${Config.SLACK_SLASH_COMMAND} user <user>`") }
                }
                return
            }
            val triggerId = jsonObject["trigger_id"]?.jsonPrimitive?.contentOrNull
            if (triggerId.isNullOrBlank()) {
                logger.warn("Slash command without trigger_id, can not open the user apps modal")
                return
            }
            UserAppsHandler.open(userId, triggerId, target)
            return
        }
        CommandManager.execute(responseUrl, text.trim().split(Regex("\\s+")), userId)
    }

    private suspend fun handleBlockActions(json: JsonObject) {
        val userObj = json["user"]?.jsonObject
        val userId = userObj?.get("id")?.jsonPrimitive?.content ?: return
        val triggerId = json["trigger_id"]?.jsonPrimitive?.content ?: run {
            logger.error("trigger_id is missing in $json")
            return
        }
        val actions = json["actions"]?.jsonArray ?: return

        for (actionElement in actions) {
            val action = actionElement.jsonObject
            val actionId = action["action_id"]?.jsonPrimitive?.content ?: continue
            val value = action["value"]?.jsonPrimitive?.content ?: ""
            val parts = value.split(":")
            val requestId = parts[0]
            val stateId = parts.getOrNull(1)

            if (AppInfoHandler.handleBlockAction(userId, triggerId, actionId, value, json["view"] as? JsonObject)) {
                continue
            }
            if (UserAppsHandler.handleBlockAction(userId, triggerId, actionId, action, json["view"] as? JsonObject)) {
                continue
            }
            if (CommandAppsHandler.handleBlockAction(userId, triggerId, actionId, action)) {
                continue
            }

            when (actionId) {
                "review_approve" -> handleReviewApprove(userId, requestId, stateId, triggerId)
                "review_deny" -> handleReviewDeny(userId, requestId, stateId, triggerId)
                "review_restrict" -> handleReviewRestrict(userId, requestId, stateId, triggerId)
                "review_undo" -> handleReviewUndo(userId, requestId, stateId, triggerId)
                "user_check_verification" -> handleUserCheckVerification(userId, value)
                "user_request_review" -> handleUserRequestReview(userId, value)
                "user_withdraw_request" -> handleUserWithdrawRequest(userId, value)
                "user_skip_optional_scopes" -> handleUserSkipOptionalScopes(userId, value)
                "home_team" -> SlackWorkflowService.setHomeView(
                    userId,
                    SlackWorkflowService.HomeView.TEAM,
                    updateHome = false
                )

                "home_admin" -> SlackWorkflowService.setHomeView(
                    userId,
                    SlackWorkflowService.HomeView.ADMIN,
                    updateHome = false
                )

                "admin_add_scope_rule" -> handleAdminAddScopeRule(userId, triggerId)
                "admin_edit_scope_rule" -> handleAdminEditScopeRule(userId, value, triggerId)
                "admin_toggle_scope_rule" -> handleAdminToggleScopeRule(userId, value)
                "admin_delete_scope_rule" -> handleAdminDeleteScopeRule(userId, value, triggerId)
                "home_requests" -> SlackWorkflowService.setHomeView(
                    userId,
                    SlackWorkflowService.HomeView.REQUESTS,
                    updateHome = false
                )

                "home_info" -> SlackWorkflowService.setHomeView(
                    userId,
                    SlackWorkflowService.HomeView.INFO,
                    updateHome = false
                )

                "home_system" -> SlackWorkflowService.setHomeView(
                    userId,
                    SlackWorkflowService.HomeView.SYSTEM,
                    updateHome = false
                )

                ReviewAnchorManager.ACTION_THREAD_DONE -> handleThreadDone(userId, value, json)

                "admin_add_user_rule" -> handleAdminAddUserRule(userId, triggerId)
                "admin_user_rule_menu" -> {
                    val selected =
                        action["selected_option"]?.jsonObject?.get("value")?.jsonPrimitive?.content ?: continue
                    val (op, id) = selected.split(":", limit = 2)
                    when (op) {
                        "edit" -> handleAdminEditUserRule(userId, id, triggerId)
                        "toggle" -> handleAdminToggleUserRule(userId, id)
                        "delete" -> handleAdminDeleteUserRule(userId, id, triggerId)
                    }
                }

                "admin_add_protected_app" -> handleAdminAddProtectedApp(userId, triggerId)
                "admin_protected_app_menu" -> {
                    val selected =
                        action["selected_option"]?.jsonObject?.get("value")?.jsonPrimitive?.content ?: continue
                    val (op, appId) = selected.split(":", limit = 2)
                    when (op) {
                        "info" -> AppInfoHandler.open(userId, triggerId, appId)
                        "remove" -> handleAdminRemoveProtectedApp(userId, appId, triggerId)
                    }
                }

                "admin_test_scope" -> SlackWorkflowService.openScopeTestModal(userId, triggerId)
                "admin_test_clear" -> SlackWorkflowService.clearScopeTest(userId)
                "admin_rule_menu" -> {
                    val selected =
                        action["selected_option"]?.jsonObject?.get("value")?.jsonPrimitive?.content ?: continue
                    val (op, id) = selected.split(":", limit = 2)
                    when (op) {
                        "edit" -> handleAdminEditScopeRule(userId, id, triggerId)
                        "toggle" -> handleAdminToggleScopeRule(userId, id)
                        "delete" -> handleAdminDeleteScopeRule(userId, id, triggerId)
                    }
                }
            }
        }

        // if the action came from the app home, we need to republish the home, because the state may have changed
        if ((json["view"] as? JsonObject)?.get("type")?.jsonPrimitive?.content == "home") {
            SlackWorkflowService.publishAppHome(userId)
        }
    }

    // the "Done" button of a thread in the anchor message of the review channel
    private suspend fun handleThreadDone(userId: String, threadTs: String, json: JsonObject) {
        val channel = (json["channel"] as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull ?: Config.SLACK_CHANNEL_REVIEW
        if (!isAdmin(userId) && !InstallRequestRepository.isTeamMemberAuthorized(userId)) {
            logger.info("User $userId is not allowed to mark review thread $threadTs as done")
            SlackManager.sendEphemeral(channel, userId) {
                section { markdownText(":no_entry_sign: Only team members can mark threads as done.") }
            }
            return
        }
        if (!ReviewAnchorManager.finishThread(channel, threadTs, userId)) {
            // someone else was faster, the anchor is updated anyway
            logger.info("Review thread $threadTs was already done when $userId clicked done")
        }
    }

    // checks if the user can approve the request, opens an error modal and returns null if not
    private suspend fun checkCanApprove(
        userId: String,
        requestId: String,
        stateId: String?,
        triggerId: String
    ): InstallRequestRecord? {
        if (!InstallRequestRepository.isTeamMemberAuthorized(userId)) {
            logger.warn("User $userId is not authorized to approve request $requestId")
            openUnauthorizedError(triggerId)
            return null
        }

        val record = InstallRequestRepository.getRequest(requestId) ?: return null
        if (stateId != record.stateId) {
            logger.warn("State ID mismatch for request $requestId of $userId ($stateId != ${record.stateId})")
            openStateMismatchError(triggerId)
            return null
        }

        // only open requests can be approved (pending review, or automatically denied and overridden)
        if (record.resolution != null || (record.status != RequestStatus.PENDING_REVIEW && record.status != RequestStatus.DENIED)) {
            logger.warn("User $userId tried to approve request $requestId, but it is already resolved (${record.status}/${record.resolution})")
            openAlreadyResolvedError(triggerId)
            return null
        }

        if (!isAdmin(userId) && InstallRequestRepository.isAppProtected(record.appId)) {
            logger.warn("User $userId tried to approve the protected app ${record.appId}")
            SlackManager.openView(
                triggerId,
                SlackWorkflowService.buildInfoModal(
                    "Protected app",
                    ":shield: *${record.appName}* is a protected app. Only admins can approve it."
                )
            )
            return null
        }

        if (record.userId == userId && !Config.ALLOW_APPROVING_OWN) {
            val teamMemberCount = runCatching { InstallRequestRepository.teamMemberCount() }.getOrNull()

            val view = SlackWorkflowService.buildInfoModal(
                title = "Not allowed",
                message = ":no_entry_sign: Since you submitted this request, another team member will need to approve it." +
                        when {
                            teamMemberCount == null -> ""
                            teamMemberCount == 0L -> "\n\nSeams like there are no tea*m members, that is interesting."
                            teamMemberCount == 1L -> "\n\nSeams like there is only *one* team member, ... *you*! Well you need another one to approve this request"
                            teamMemberCount == 2L -> "\n\nSeams like there are only *two* team members, ... you and one other person! Well ask them to approve this request"
                            teamMemberCount > 2L -> ""
                            else -> "\n\nSeams like there are *negative (???)* team members, that is interesting."
                        }
            )

            val opened = SlackManager.openView(triggerId, view)
            if (!opened) logger.warn("Failed to open view for request owner approval")
            return null
        }
        return record
    }

    // the approve button always opens a modal with the requested scopes, in which optional scopes can be deselected
    private suspend fun handleReviewApprove(
        userId: String,
        requestId: String,
        stateId: String?,
        triggerId: String
    ) {
        val record = checkCanApprove(userId, requestId, stateId, triggerId) ?: return

        val view = SlackWorkflowService.buildApproveModal(
            record = record,
            metadata = stateId?.let { "$requestId:$it" } ?: requestId,
            ownRequest = record.userId == userId
        )
        if (!SlackManager.openView(triggerId, view)) {
            // without the modal we don't know which scopes should be granted, so nothing is approved
            logger.warn("Could not open the approve modal for request $requestId of $userId")
        }
    }

    // the approve modal was submitted
    private suspend fun executeApprove(
        userId: String,
        requestId: String,
        stateId: String?,
        values: JsonObject?,
        note: String?,
        triggerId: String
    ) {
        val record = checkCanApprove(userId, requestId, stateId, triggerId) ?: return

        // all optional scopes which are not selected in the modal are left out
        val selected = values.orEmpty()
            .filterKeys { it.startsWith(SlackWorkflowService.APPROVE_SCOPES_BLOCK_PREFIX) }
            .values
            .flatMap { block ->
                val element = (block as? JsonObject)?.get(SlackWorkflowService.APPROVE_SCOPES_ACTION_ID) as? JsonObject
                (element?.get("selected_options") as? JsonArray).orEmpty().mapNotNull { option ->
                    ((option as? JsonObject)?.get("value") as? JsonPrimitive)?.contentOrNull
                        ?.let(SlackWorkflowService::parseScopeOptionValue)
                }
            }
            .toSet()
        val excluded = record.optionalScopes.filterTo(LinkedHashSet()) { it !in selected }

        if (!performApprove(userId, record, note?.trim()?.ifBlank { null }, excluded)) {
            openStateMismatchError(triggerId)
        }
    }

    // approves the request (database, slack, review message, dm and log), the caller has to check the permissions.
    // Returns false if the request was changed in the meantime (the state id of the record is outdated)
    // excludedScopes: optional scopes of the request which are not granted
    internal suspend fun performApprove(
        userId: String,
        record: InstallRequestRecord,
        note: String?,
        excludedScopes: Set<ScopeIdentity> = emptySet()
    ): Boolean {
        val requestId = record.requestId
        // only optional scopes can be left out
        val excludedScopes = excludedScopes.filterTo(LinkedHashSet()) { it in record.optionalScopes }
        val stateId = InstallRequestRepository.updateResolutionIfState(
            requestId = requestId,
            expectedStateId = record.stateId,
            newStatus = RequestStatus.APPROVED,
            resolution = RequestDecision.APPROVED,
            resolvedBy = userId,
            resolutionMessage = note,
            actorType = "ADMIN",
            action = "APPROVE",
            reason = RequestDecisionReason.MANUAL_OVERRIDE,
            excludedScopes = excludedScopes
        ) ?: run {
            logger.warn("Request $requestId was changed while $userId approved it")
            return false
        }

        val slackOk = SlackManager.approveApp(
            record.appId,
            record.teamId,
            record.enterpriseId.takeIf { record.teamId == null },
            record.requestId,
            grantedScopes = if (excludedScopes.isEmpty()) null else record.grantedScopes(excludedScopes)
        )
        if (!slackOk) reportSlackFailure(record, "approval")

        SlackWorkflowService.updateReviewMessage(
            record = record.copy(stateId = stateId, excludedScopes = excludedScopes),
            status = RequestStatus.APPROVED,
            resolution = RequestDecision.APPROVED,
            reason = RequestDecisionReason.MANUAL_OVERRIDE,
            resolvedBy = userId,
            resolutionMessage = note
        )

        record.reviewMessageTs?.let { ts ->
            SlackWorkflowService.postReviewThreadUpdate(
                record.reviewChannelId ?: Config.SLACK_CHANNEL_REVIEW,
                ts,
                userId,
                if (excludedScopes.isEmpty()) "approved the request."
                else "approved the request without the optional scopes ${SlackWorkflowService.formatScopes(excludedScopes)}.",
                note
            )
        }

        SlackWorkflowService.sendDecisionDm(
            userId = record.userId,
            appName = record.appName,
            requestId = requestId,
            appId = record.appId,
            status = RequestStatus.APPROVED,
            reason = null,
            customMessage = note,
            resolvedBy = userId,
            excludedScopes = excludedScopes
        )

        SlackWorkflowService.logManualTransparencyEvent(
            appName = record.appName,
            userId = record.userId,
            actorId = userId,
            appId = record.appId,
            action = RequestDecision.APPROVED
        )
        ApprovalsChannelManager.postActor(record, userId, ApprovalsChannelManager.Action.APPROVED)
        return true
    }

    // the database was updated, but slack did not accept the change, so the team must check it manually
    private suspend fun reportSlackFailure(record: InstallRequestRecord, what: String) {
        logger.error("Slack did not accept the $what of request ${record.requestId} (${record.appId})")
        val text = ":warning: Slack did not accept the $what of this request (it may have been resolved in the meantime). Please check the request in the Slack admin dashboard."
        val ts = record.reviewMessageTs
        if (ts != null) {
            SlackWorkflowService.postReviewThreadUpdate(record.reviewChannelId ?: Config.SLACK_CHANNEL_REVIEW, ts, null, text)
        } else {
            SlackManager.sendTextMessage(Config.SLACK_CHANNEL_LOG, "$text (request `${record.requestId}`)")
        }
    }

    private suspend fun openAlreadyResolvedError(triggerId: String) {
        SlackManager.openView(
            triggerId,
            SlackWorkflowService.buildInfoModal(
                "Already resolved",
                ":information_source: This request was already resolved, this action is no longer possible."
            )
        )
    }

    private suspend fun handleReviewDeny(userId: String, requestId: String, stateId: String?, triggerId: String) {
        if (!InstallRequestRepository.isTeamMemberAuthorized(userId)) {
            logger.warn("User $userId is not authorized to deny request $requestId")
            openUnauthorizedError(triggerId)
            return
        }

        val modal = SlackWorkflowService.buildReasonModal(
            "Deny Request",
            "modal_deny_submit",
            stateId?.let { "$requestId:$it" } ?: requestId,
            "Deny"
        )
        val opened = SlackManager.openView(triggerId, modal)
        if (opened) return

        executeDeny(userId, requestId, stateId, null, triggerId)
    }

    private suspend fun handleReviewRestrict(userId: String, requestId: String, stateId: String?, triggerId: String) {
        if (!InstallRequestRepository.isTeamMemberAuthorized(userId)) {
            logger.warn("User $userId is not authorized to restrict request $requestId")
            openUnauthorizedError(triggerId)
            return
        }

        if (openProtectedRestrictError(requestId, triggerId)) return

        val modal = SlackWorkflowService.buildReasonModal(
            "Restrict App",
            "modal_restrict_submit",
            stateId?.let { "$requestId:$it" } ?: requestId,
            "Restrict",
            includeRestrictionType = true,
        )
        SlackManager.openView(triggerId, modal)
    }

    private suspend fun handleReviewUndo(
        userId: String,
        requestId: String,
        stateId: String?,
        triggerId: String,
        fromModal: Boolean = false
    ) {
        if (!InstallRequestRepository.isTeamMemberAuthorized(userId)) {
            logger.warn("User $userId is not authorized to undo resolution for request $requestId")
            openUnauthorizedError(triggerId)
            return
        }
        logger.info("Received request to undo resolution for request $requestId")

        val record = InstallRequestRepository.getRequest(requestId) ?: return

        if (record.resolution == RequestDecision.WITHDRAWN) {
            logger.warn("Cannot undo resolution for request $requestId: request is withdrawn")
            return
        }

        // only resolved requests (or automatically approved ones) can be undone
        val undoable = record.resolution == RequestDecision.APPROVED ||
                record.resolution == RequestDecision.DENIED ||
                record.resolution == RequestDecision.RESTRICTED ||
                (record.resolution == null && record.status == RequestStatus.APPROVED)
        if (!undoable) {
            logger.warn("Cannot undo resolution for request $requestId: nothing to undo (${record.status}/${record.resolution})")
            openAlreadyResolvedError(triggerId)
            return
        }

        if (record.stateId != stateId) {
            logger.warn("State ID mismatch for request $requestId: expected $stateId, got ${record.stateId}")
            openStateMismatchError(triggerId)
            return
        }

        if (!fromModal) {
            val view = SlackWorkflowService.buildAreYouSureModal(
                title = "Are you sure?",
                callbackId = "request_undo_sure",
                message = ":warning: This clears the resolution of the app and any previous approvals or denials are undone",
                metadata = stateId?.let { "$requestId:$it" } ?: requestId,
            )

            val opened = SlackManager.openView(triggerId, view)
            if (opened) return
            logger.warn("Could not opened view, just clearing ")
        }

        val stateId = InstallRequestRepository.updateResolutionIfState(
            requestId = requestId,
            expectedStateId = record.stateId,
            newStatus = RequestStatus.DENIED,
            resolution = RequestDecision.UNDONE,
            resolvedBy = userId,
            resolutionMessage = "Resolution undone by <@$userId>",
            actorType = "ADMIN",
            action = "UNDO",
            reason = RequestDecisionReason.RESOLUTION_UNDONE
        ) ?: run {
            logger.warn("Request $requestId was changed while $userId undid it")
            openStateMismatchError(triggerId)
            return
        }

        // exactly one of team id and enterprise id must be passed (like for approve/cancel/restrict)
        val cleared = SlackManager.clearResolution(
            record.appId,
            record.teamId,
            record.enterpriseId.takeIf { record.teamId == null }
        )
        if (!cleared) reportSlackFailure(record, "undo")
        if (InstallRequestRepository.isAppRestricted(record.appId)) {
            InstallRequestRepository.unrestrictApp(record.appId)
        }

        SlackWorkflowService.updateReviewMessage(
            record = record.copy(stateId = stateId),
            status = RequestStatus.DENIED,
            resolution = RequestDecision.UNDONE,
            reason = RequestDecisionReason.RESOLUTION_UNDONE,
            resolvedBy = userId,
            resolutionMessage = "Resolution undone. User must submit a new request."
        )

        record.reviewMessageTs?.let { ts ->
            SlackWorkflowService.postReviewThreadUpdate(
                record.reviewChannelId ?: Config.SLACK_CHANNEL_REVIEW,
                ts,
                userId,
                "undone the Slack resolution. The previous resolution has been cleared and this request is closed. A new request must be submitted if needed."
            )
        }

        SlackWorkflowService.sendUndoDm(
            userId = record.userId,
            appName = record.appName,
            adminId = userId
        )

        SlackWorkflowService.logManualTransparencyEvent(
            appName = record.appName,
            userId = record.userId,
            actorId = userId,
            appId = record.appId,
            action = RequestDecision.UNDONE
        )
    }

    private suspend fun handleViewSubmission(json: JsonObject) {
        val userObj = json["user"]?.jsonObject
        val userId = userObj?.get("id")?.jsonPrimitive?.contentOrNull
        if (userId == null) {
            logger.warn("Missing user id in view submission: $json")
            return
        }
        logger.info("Handling view submission from user $userId")
        val triggerId = json["trigger_id"]?.jsonPrimitive?.contentOrNull
        if (triggerId == null) {
            logger.warn("Missing trigger_id in view submission: $json")
            return
        }
        val view = json["view"]?.jsonObject ?: return
        val callbackId = view["callback_id"]?.jsonPrimitive?.content ?: return
        val privateMetadata = view["private_metadata"]?.jsonPrimitive?.content ?: return
        val parts = privateMetadata.split(":")
        val requestId = parts[0]
        val stateId = parts.getOrNull(1)

        val values = view["state"]?.jsonObject?.get("values")?.jsonObject
        val reasonInput = values?.get("reason_block")?.jsonObject?.get("reason_input")?.jsonObject
        val reason = reasonInput?.get("value")?.jsonPrimitive?.contentOrNull

        when (callbackId) {
            "modal_approve_submit" -> executeApprove(userId, requestId, stateId, values, reason, triggerId)
            "modal_deny_submit" -> executeDeny(userId, requestId, stateId, reason, triggerId)
            "modal_restrict_submit" -> executeRestrict(userId, requestId, stateId, reason, RestrictionInput.read(values), triggerId)
            // modals opened before the approve modal existed, the approve modal has the warning for own requests now
            "request_owner_approve" -> handleReviewApprove(userId, requestId, stateId, triggerId)

            "request_undo_sure" -> {
                handleReviewUndo(userId, requestId, stateId, triggerId, fromModal = true)
            }

            "modal_scope_rule_submit" -> executeScopeRuleSubmit(userId, view, privateMetadata, triggerId)
            "modal_delete_scope_rule_submit" -> executeDeleteScopeRuleSubmit(userId, privateMetadata, triggerId)
            "modal_user_rule_submit" -> executeUserRuleSubmit(userId, view, privateMetadata, triggerId)
            "modal_delete_user_rule_submit" -> executeDeleteUserRuleSubmit(userId, privateMetadata, triggerId)
            AppInfoViews.CALLBACK_LOOKUP -> AppInfoHandler.handleLookupSubmit(userId, triggerId, values)
            AppInfoViews.CALLBACK_ACTION -> AppInfoHandler.handleActionSubmit(userId, privateMetadata, reason, RestrictionInput.read(values))
            "modal_protect_app_submit" -> executeProtectAppSubmit(userId, values, triggerId)
            "modal_unprotect_app_submit" -> executeUnprotectAppSubmit(userId, privateMetadata, triggerId)
            "modal_scope_test_submit" -> {
                val scope = extractInputValue(values, "test_scope_block", "test_scope_input") ?: return
                val type = extractSelectedOption(values, "test_type_block", "test_type_input") ?: "BOT"
                val kind = extractSelectedOption(values, "test_user_block", "test_user_input") ?: "VERIFIED"
                SlackWorkflowService.submitScopeTest(userId, scope, type, kind)
            }

            else -> logger.warn("Received unknown callback id $callbackId from user $userId")
        }
    }

    private suspend fun executeDeny(
        userId: String,
        requestId: String,
        stateId: String?,
        reason: String?,
        triggerId: String?
    ) {
        if (!InstallRequestRepository.isTeamMemberAuthorized(userId)) {
            logger.warn("User $userId is not authorized to deny request $requestId")
            if (triggerId != null) {
                openUnauthorizedError(triggerId)
            } else {
                logger.warn("Failed to open unauthorized error message because trigger_id is missing")
            }
            return
        }

        val record = InstallRequestRepository.getRequest(requestId) ?: return

        if (stateId != record.stateId) {
            logger.warn("State mismatch: $stateId != ${record.stateId}")
            if (triggerId != null) {
                SlackWorkflowService.openStateMismatchMessage(triggerId)
            } else {
                logger.warn("Failed to open state mismatch message because trigger_id is missing")
            }
            return
        }

        // only open requests can be denied: waiting for a review, or automatically denied (an automatic denial does
        // not cancel the request in slack, the user could still withdraw it or request a manual review)
        if (record.resolution != null || (record.status != RequestStatus.PENDING_REVIEW && record.status != RequestStatus.DENIED)) {
            logger.warn("User $userId tried to deny request $requestId, but it is not pending (${record.status}/${record.resolution})")
            if (triggerId != null) openAlreadyResolvedError(triggerId)
            return
        }

        val newStateId = InstallRequestRepository.updateResolutionIfState(
            requestId = requestId,
            expectedStateId = record.stateId,
            newStatus = RequestStatus.DENIED,
            resolution = RequestDecision.DENIED,
            resolvedBy = userId,
            resolutionMessage = reason,
            actorType = "ADMIN",
            action = "DENY",
            reason = RequestDecisionReason.MANUAL_OVERRIDE
        ) ?: run {
            logger.warn("Request $requestId was changed while $userId denied it")
            if (triggerId != null) SlackWorkflowService.openStateMismatchMessage(triggerId)
            return
        }

        val cancelled = SlackManager.cancelAppRequest(
            record.appId,
            record.teamId,
            record.enterpriseId.takeIf { record.teamId == null },
            record.requestId
        )
        if (!cancelled) reportSlackFailure(record, "denial")

        SlackWorkflowService.updateReviewMessage(
            record = record.copy(stateId = newStateId),
            status = RequestStatus.DENIED,
            resolution = RequestDecision.DENIED,
            reason = RequestDecisionReason.MANUAL_OVERRIDE,
            resolvedBy = userId,
            resolutionMessage = reason
        )

        record.reviewMessageTs?.let { ts ->
            SlackWorkflowService.postReviewThreadUpdate(
                record.reviewChannelId ?: Config.SLACK_CHANNEL_REVIEW,
                ts,
                userId,
                "denied the request.",
                reason
            )
        }

        SlackWorkflowService.sendDecisionDm(
            userId = record.userId,
            appName = record.appName,
            requestId = requestId,
            appId = record.appId,
            status = RequestStatus.DENIED,
            reason = null,
            customMessage = reason,
            resolvedBy = userId
        )

        SlackWorkflowService.logManualTransparencyEvent(
            appName = record.appName,
            userId = record.userId,
            actorId = userId,
            appId = record.appId,
            action = RequestDecision.DENIED
        )
        ApprovalsChannelManager.postActor(record, userId, ApprovalsChannelManager.Action.DENIED)
    }

    private suspend fun executeRestrict(
        userId: String,
        requestId: String,
        stateId: String?,
        reason: String?,
        type: AppRestrictionType,
        triggerId: String?
    ) {
        if (!InstallRequestRepository.isTeamMemberAuthorized(userId)) {
            logger.warn("User $userId is not authorized to restrict request $requestId")
            if (triggerId != null) {
                openUnauthorizedError(triggerId)
            } else {
                logger.warn("Failed to open unauthorized error message because trigger_id is missing")
            }
            return
        }

        val record = InstallRequestRepository.getRequest(requestId) ?: return

        if (stateId != record.stateId) {
            logger.warn("State mismatch: $stateId != ${record.stateId}")
            if (triggerId != null) {
                SlackWorkflowService.openStateMismatchMessage(triggerId)
            } else {
                logger.warn("Failed to open state mismatch message because trigger_id is missing")
            }
            return
        }

        if (InstallRequestRepository.isAppProtected(record.appId)) {
            logger.warn("User $userId tried to restrict the protected app ${record.appId}")
            if (triggerId != null) openProtectedRestrictError(requestId, triggerId)
            return
        }

        if (record.resolution == RequestDecision.RESTRICTED) {
            logger.warn("User $userId tried to restrict request $requestId, but it is already restricted")
            if (triggerId != null) openAlreadyResolvedError(triggerId)
            return
        }

        if (!performRestrict(userId, record, reason, type)) {
            if (triggerId != null) SlackWorkflowService.openStateMismatchMessage(triggerId)
        }
    }

    // restricts the app of the request (database, slack, review message, dm and log), the caller has to check the permissions.
    // Returns false if the request was changed in the meantime (the state id of the record is outdated)
    internal suspend fun performRestrict(
        userId: String,
        record: InstallRequestRecord,
        reason: String?,
        type: AppRestrictionType,
    ): Boolean {
        val requestId = record.requestId
        val stateId = InstallRequestRepository.updateResolutionIfState(
            requestId = requestId,
            expectedStateId = record.stateId,
            newStatus = RequestStatus.DENIED,
            resolution = RequestDecision.RESTRICTED,
            resolvedBy = userId,
            resolutionMessage = reason,
            actorType = "ADMIN",
            action = "RESTRICT",
            reason = RequestDecisionReason.RESTRICTED_APPLICATION,
            appRestriction = AppRestrictionInfo(record.appId, record.appName, userId, Clock.System.now(), reason, type),
        ) ?: run {
            logger.warn("Request $requestId was changed while $userId restricted it")
            return false
        }

        AppDetailsService.invalidate(record.appId)

        val restricted = SlackManager.restrictApp(
            record.appId,
            record.teamId,
            record.enterpriseId.takeIf { record.teamId == null },
            record.requestId
        )
        if (!restricted) reportSlackFailure(record, "restriction")

        SlackWorkflowService.updateReviewMessage(
            record = record.copy(stateId = stateId),
            status = RequestStatus.DENIED,
            resolution = RequestDecision.RESTRICTED,
            reason = RequestDecisionReason.RESTRICTED_APPLICATION,
            resolvedBy = userId,
            resolutionMessage = reason,
            restrictionType = type,
        )

        record.reviewMessageTs?.let { ts ->
            SlackWorkflowService.postReviewThreadUpdate(
                record.reviewChannelId ?: Config.SLACK_CHANNEL_REVIEW,
                ts,
                userId,
                "applied a ${type.label.lowercase()} to the application.",
                reason
            )
        }

        SlackWorkflowService.sendDecisionDm(
            userId = record.userId,
            appName = record.appName,
            requestId = requestId,
            appId = record.appId,
            status = RequestStatus.DENIED,
            reason = RequestDecisionReason.RESTRICTED_APPLICATION,
            customMessage = reason,
            resolvedBy = userId
        )

        SlackWorkflowService.logManualTransparencyEvent(
            appName = record.appName,
            userId = record.userId,
            actorId = userId,
            appId = record.appId,
            action = RequestDecision.RESTRICTED,
            restrictionType = type,
        )
        ApprovalsChannelManager.postActor(record, userId, ApprovalsChannelManager.Action.RESTRICTED)
        return true
    }

    private suspend fun handleUserCheckVerification(userId: String, requestId: String) {
        val record = InstallRequestRepository.getRequest(requestId) ?: return
        if (record.userId != userId) return

        val isVerified = VerificationManager.isVerified(userId, ignoreCache = true)
        if (!isVerified) {
            SlackManager.sendDm(userId) {
                section {
                    markdownText(":no_entry_sign: Your account is still not verified. Please complete verification at <https://auth.hackclub.com|Hack Club Auth> and try again, or click *Request Manual Review*.")
                }
            }
            return
        }

        VerificationManager.handleUserBecameVerified(userId)
    }

    private suspend fun handleUserRequestReview(userId: String, requestId: String) {
        val record = InstallRequestRepository.getRequest(requestId) ?: return
        if (record.userId != userId) return

        if (record.status != RequestStatus.DENIED) {
            SlackWorkflowService.sendNotAbleToRequestReviewDm(
                userId = userId,
                appName = record.appName,
                status = record.status,
            )
            return
        } else {
            // it is denied, but we need to figure out if it is completely denied or still review able, yeah don't ask
            if (record.resolution != null) {
                SlackWorkflowService.sendNotAbleToRequestReviewDm(
                    userId = userId,
                    appName = record.appName,
                    status = RequestStatus.DENIED,
                )
                return
            }
        }

        val stateId = InstallRequestRepository.updateStatusIfState(
            requestId = requestId,
            expectedStateId = record.stateId,
            newStatus = RequestStatus.PENDING_REVIEW,
            actorId = userId,
            actorType = "USER",
            action = "REQUEST_REVIEW",
            reason = RequestDecisionReason.USER_REQUESTED_REVIEW,
            message = "User requested manual review"
        ) ?: run {
            logger.warn("Request $requestId was changed while $userId requested a review")
            return
        }

        SlackWorkflowService.updateReviewMessage(
            record = record.copy(stateId = stateId),
            status = RequestStatus.PENDING_REVIEW,
            resolution = null,
            reason = RequestDecisionReason.USER_REQUESTED_REVIEW,
            resolvedBy = null,
            resolutionMessage = null
        )

        record.reviewMessageTs?.let { ts ->
            SlackWorkflowService.postReviewThreadUpdate(
                record.reviewChannelId ?: Config.SLACK_CHANNEL_REVIEW,
                ts,
                userId,
                "requested a manual review for this request."
            )
        }

        SlackWorkflowService.sendDecisionDm(
            userId = userId,
            appName = record.appName,
            requestId = requestId,
            appId = record.appId,
            status = RequestStatus.PENDING_REVIEW,
            reason = RequestDecisionReason.USER_REQUESTED_REVIEW
        )

        SlackWorkflowService.logUserActionTransparencyEvent(
            appName = record.appName,
            userId = userId,
            action = "REQUEST_REVIEW",
            appId = record.appId
        )
    }

    private suspend fun handleUserWithdrawRequest(userId: String, requestId: String) {
        val record = InstallRequestRepository.getRequest(requestId) ?: return
        if (record.userId != userId) return

        if (record.status != RequestStatus.PENDING_REVIEW) {
            if (record.status != RequestStatus.DENIED || record.resolution != null) {
                SlackWorkflowService.sendNotAbleToWithdrawDm(
                    userId = userId,
                    appName = record.appName,
                    status = record.status,
                )
                return
            }
        }

        val stateId = InstallRequestRepository.updateStatusIfState(
            requestId = requestId,
            expectedStateId = record.stateId,
            newStatus = RequestStatus.WITHDRAWN,
            actorId = userId,
            actorType = "USER",
            action = "WITHDRAW",
            reason = RequestDecisionReason.USER_WITHDRAWN,
            message = "User withdrew request"
        ) ?: run {
            logger.warn("Request $requestId was changed while $userId withdrew it")
            return
        }

        SlackWorkflowService.updateReviewMessage(
            record = record.copy(stateId = stateId),
            status = RequestStatus.WITHDRAWN,
            resolution = RequestDecision.WITHDRAWN,
            reason = RequestDecisionReason.USER_WITHDRAWN,
            resolvedBy = null,
            resolutionMessage = null
        )

        SlackManager.cancelAppRequest(
            record.appId,
            record.teamId,
            record.enterpriseId.takeIf { record.teamId == null },
            record.requestId
        )

        record.reviewMessageTs?.let { ts ->
            SlackWorkflowService.postReviewThreadUpdate(
                record.reviewChannelId ?: Config.SLACK_CHANNEL_REVIEW,
                ts,
                userId,
                "withdrew the installation request."
            )
        }

        SlackWorkflowService.sendDecisionDm(
            userId = userId,
            appName = record.appName,
            requestId = requestId,
            appId = record.appId,
            status = RequestStatus.WITHDRAWN,
            reason = RequestDecisionReason.USER_WITHDRAWN
        )

        SlackWorkflowService.logUserActionTransparencyEvent(
            appName = record.appName,
            userId = userId,
            action = "WITHDRAW",
            appId = record.appId
        )
    }

    // the requester continues without the optional scopes which need a review, the rest of the request was approved
    // automatically by the decision engine, so it is approved without them
    private suspend fun handleUserSkipOptionalScopes(userId: String, requestId: String) {
        val record = InstallRequestRepository.getRequest(requestId) ?: return
        if (record.userId != userId) return

        val skipped = record.optionalReviewScopes
        if (record.status != RequestStatus.PENDING_REVIEW || record.resolution != null || skipped.isEmpty()) {
            SlackManager.sendDm(userId) {
                section {
                    markdownText(":warning: Your installation request for *${record.appName}* can no longer be continued without the optional scopes, it is not waiting for a review (anymore).")
                }
            }
            return
        }

        // these could have changed since the request was evaluated
        val restriction = InstallRequestRepository.getAppRestriction(record.appId)
        if (restriction?.blocksRequest(record.requestedAt) == true || InstallRequestRepository.isAppProtected(record.appId)) {
            logger.info("User $userId tried to skip the optional scopes of request $requestId, but the app is restricted or protected now")
            SlackManager.sendDm(userId) {
                section {
                    markdownText(":warning: Your installation request for *${record.appName}* can not be approved without a review anymore, please wait for the approval team.")
                }
            }
            return
        }

        val message = "Continued without the optional scopes ${skipped.joinToString(", ") { "${it.name} (${it.tokenType})" }}"
        val stateId = InstallRequestRepository.updateResolutionIfState(
            requestId = requestId,
            expectedStateId = record.stateId,
            newStatus = RequestStatus.APPROVED,
            resolution = RequestDecision.APPROVED,
            resolvedBy = userId,
            resolutionMessage = message.take(2000),
            actorType = "USER",
            action = "SKIP_OPTIONAL_SCOPES",
            reason = RequestDecisionReason.OPTIONAL_SCOPES_SKIPPED,
            excludedScopes = skipped
        ) ?: run {
            logger.warn("Request $requestId was changed while $userId skipped its optional scopes")
            return
        }

        val slackOk = SlackManager.approveApp(
            record.appId,
            record.teamId,
            record.enterpriseId.takeIf { record.teamId == null },
            record.requestId,
            grantedScopes = record.grantedScopes(skipped)
        )
        if (!slackOk) reportSlackFailure(record, "approval without the optional scopes")

        SlackWorkflowService.updateReviewMessage(
            record = record.copy(stateId = stateId, excludedScopes = skipped),
            status = RequestStatus.APPROVED,
            resolution = RequestDecision.APPROVED,
            reason = RequestDecisionReason.OPTIONAL_SCOPES_SKIPPED,
            resolvedBy = null,
            resolutionMessage = null
        )

        record.reviewMessageTs?.let { ts ->
            SlackWorkflowService.postReviewThreadUpdate(
                record.reviewChannelId ?: Config.SLACK_CHANNEL_REVIEW,
                ts,
                userId,
                "continued without the optional scopes ${SlackWorkflowService.formatScopes(skipped)}. The rest of the request was approved automatically."
            )
        }

        SlackWorkflowService.sendDecisionDm(
            userId = userId,
            appName = record.appName,
            requestId = requestId,
            appId = record.appId,
            status = RequestStatus.APPROVED,
            reason = RequestDecisionReason.OPTIONAL_SCOPES_SKIPPED,
            excludedScopes = skipped
        )

        SlackWorkflowService.logUserActionTransparencyEvent(
            appName = record.appName,
            userId = userId,
            action = "SKIP_OPTIONAL_SCOPES",
            appId = record.appId
        )
    }

    private suspend fun handleAdminAddScopeRule(userId: String, triggerId: String) {
        if (!isAdmin(userId)) {
            logger.warn("User $userId is not authorized to add scope rules")
            openUnauthorizedError(triggerId)
            return
        }
        val modal = SlackWorkflowService.buildScopeRuleModal(
            title = "Add Scope Rule",
            callbackId = "modal_scope_rule_submit",
            rule = null
        )
        SlackManager.openView(triggerId, modal)
    }

    private suspend fun handleAdminEditScopeRule(userId: String, ruleIdStr: String, triggerId: String) {
        if (!isAdmin(userId)) {
            logger.warn("User $userId is not authorized to edit scope rules")
            openUnauthorizedError(triggerId)
            return
        }
        val ruleId = ruleIdStr.toLongOrNull() ?: return
        val rule = InstallRequestRepository.getScopeRule(ruleId) ?: return
        val modal = SlackWorkflowService.buildScopeRuleModal(
            title = "Edit Scope Rule",
            callbackId = "modal_scope_rule_submit",
            rule = rule
        )
        SlackManager.openView(triggerId, modal)
    }

    private suspend fun handleAdminToggleScopeRule(userId: String, ruleIdStr: String) {
        if (!isAdmin(userId)) {
            logger.warn("User $userId is not authorized to toggle scope rules")
            return
        }
        val ruleId = ruleIdStr.toLongOrNull() ?: return
        InstallRequestRepository.toggleScopeRule(ruleId)
        SlackWorkflowService.publishAppHome(userId)
    }

    private suspend fun handleAdminDeleteScopeRule(userId: String, ruleIdStr: String, triggerId: String) {
        if (!isAdmin(userId)) {
            logger.warn("User $userId is not authorized to delete scope rules")
            openUnauthorizedError(triggerId)
            return
        }
        val ruleId = ruleIdStr.toLongOrNull() ?: return
        val rule = InstallRequestRepository.getScopeRule(ruleId) ?: return
        val modal = SlackWorkflowService.buildAreYouSureModal(
            title = "Delete Scope Rule",
            callbackId = "modal_delete_scope_rule_submit",
            metadata = rule.id.toString(),
            submitButton = "Delete",
            cancelButton = "Cancel",
            message = "Are you sure you want to delete the scope rule for pattern `${rule.pattern}`? This action cannot be undone."
        )
        SlackManager.openView(triggerId, modal)
    }

    private fun extractInputValue(values: JsonObject?, blockId: String, actionId: String): String? {
        val block = values?.get(blockId) as? JsonObject ?: return null
        val element = block[actionId] as? JsonObject ?: return null
        return (element["value"] as? JsonPrimitive)?.contentOrNull
    }

    private fun extractSelectedOption(values: JsonObject?, blockId: String, actionId: String): String? {
        val block = values?.get(blockId) as? JsonObject ?: return null
        val element = block[actionId] as? JsonObject ?: return null
        val option = element["selected_option"] as? JsonObject ?: return null
        return (option["value"] as? JsonPrimitive)?.contentOrNull
    }

    private suspend fun executeScopeRuleSubmit(
        userId: String,
        view: JsonObject,
        privateMetadata: String,
        triggerId: String?
    ) {
        if (!isAdmin(userId)) {
            logger.warn("User $userId is not authorized to submit scope rules")
            if (triggerId != null) openUnauthorizedError(triggerId)
            return
        }

        val values = view["state"]?.jsonObject?.get("values") as? JsonObject
        val pattern = extractInputValue(values, "pattern_block", "pattern_input")?.trim()
        if (pattern.isNullOrBlank()) {
            logger.warn("Scope rule submission missing pattern")
            return
        }
        // an invalid regex can not be stored (validateViewSubmission already showed the error in the modal)
        if (runCatching { ScopeMatcher.fromString(pattern) }.isFailure) {
            logger.warn("Scope rule submission by $userId has an invalid pattern: $pattern")
            return
        }

        val actionStr = extractSelectedOption(values, "action_block", "action_input")
        val action = actionStr?.let { runCatching { RuleAction.valueOf(it) }.getOrNull() } ?: RuleAction.ALLOW

        val targetStr = extractSelectedOption(values, "target_block", "target_input")
        val userTarget = targetStr?.let { runCatching { RuleUserTarget.valueOf(it) }.getOrNull() } ?: RuleUserTarget.ALL

        val scopeTypeStr = extractSelectedOption(values, "scope_type_block", "scope_type_input")
        val scopeType = scopeTypeStr?.let { runCatching { ScopeType.valueOf(it) }.getOrNull() } ?: ScopeType.BOTH

        val description = extractInputValue(values, "description_block", "description_input")?.trim()

        val publicDescription =
            extractInputValue(values, "public_description_block", "public_description_input")?.trim()

        val existingId = privateMetadata.toLongOrNull()
        if (existingId != null && existingId > 0) {
            val existing = InstallRequestRepository.getScopeRule(existingId)
            val updated = ScopeRule(
                id = existingId,
                pattern = pattern,
                action = action,
                userTarget = userTarget,
                scopeType = scopeType,
                enabled = existing?.enabled ?: true,
                description = description,
                publicDescription = publicDescription,
            )
            InstallRequestRepository.updateScopeRule(updated)
            logger.info("Updated scope rule $existingId by user $userId")
        } else {
            val newRule = ScopeRule(
                pattern = pattern,
                action = action,
                userTarget = userTarget,
                scopeType = scopeType,
                enabled = true,
                description = description,
                publicDescription = publicDescription
            )
            InstallRequestRepository.addScopeRule(newRule)
            logger.info("Created new scope rule for pattern $pattern by user $userId")
        }

        SlackWorkflowService.publishAppHome(userId)
    }

    private suspend fun executeDeleteScopeRuleSubmit(
        userId: String,
        privateMetadata: String,
        triggerId: String?
    ) {
        if (!isAdmin(userId)) {
            logger.warn("User $userId is not authorized to delete scope rule")
            if (triggerId != null) openUnauthorizedError(triggerId)
            return
        }

        val ruleId = privateMetadata.toLongOrNull() ?: return
        InstallRequestRepository.deleteScopeRule(ruleId)
        logger.info("Deleted scope rule $ruleId by user $userId")
        SlackWorkflowService.publishAppHome(userId)
    }

    private suspend fun handleAdminAddUserRule(userId: String, triggerId: String) {
        if (!isAdmin(userId)) {
            logger.warn("User $userId is not authorized to add user rules")
            openUnauthorizedError(triggerId)
            return
        }
        val modal = SlackWorkflowService.buildUserRuleModal(
            title = "Add User Rule",
            callbackId = "modal_user_rule_submit",
            rule = null
        )
        SlackManager.openView(triggerId, modal)
    }

    private suspend fun handleAdminEditUserRule(userId: String, ruleIdStr: String, triggerId: String) {
        if (!isAdmin(userId)) {
            logger.warn("User $userId is not authorized to edit user rules")
            openUnauthorizedError(triggerId)
            return
        }
        val ruleId = ruleIdStr.toLongOrNull() ?: return
        val rule = InstallRequestRepository.getCustomUserRule(ruleId) ?: return
        val modal = SlackWorkflowService.buildUserRuleModal(
            title = "Edit User Rule",
            callbackId = "modal_user_rule_submit",
            rule = rule
        )
        SlackManager.openView(triggerId, modal)
    }

    private suspend fun handleAdminToggleUserRule(userId: String, ruleIdStr: String) {
        if (!isAdmin(userId)) {
            logger.warn("User $userId is not authorized to toggle user rules")
            return
        }
        val ruleId = ruleIdStr.toLongOrNull() ?: return
        InstallRequestRepository.toggleCustomUserRule(ruleId, userId)
        logger.info("Toggled user rule $ruleId by user $userId")
        SlackWorkflowService.publishAppHome(userId)
    }

    private suspend fun handleAdminDeleteUserRule(userId: String, ruleIdStr: String, triggerId: String) {
        if (!isAdmin(userId)) {
            logger.warn("User $userId is not authorized to delete user rules")
            openUnauthorizedError(triggerId)
            return
        }
        val ruleId = ruleIdStr.toLongOrNull() ?: return
        val rule = InstallRequestRepository.getCustomUserRule(ruleId) ?: return
        val modal = SlackWorkflowService.buildAreYouSureModal(
            title = "Delete User Rule",
            callbackId = "modal_delete_user_rule_submit",
            metadata = rule.id.toString(),
            submitButton = "Delete",
            cancelButton = "Cancel",
            message = "Are you sure you want to delete the user rule for <@${rule.userId}> with pattern `${rule.pattern}`? This action cannot be undone."
        )
        SlackManager.openView(triggerId, modal)
    }

    private fun extractSelectedUser(values: JsonObject?, blockId: String, actionId: String): String? {
        val block = values?.get(blockId) as? JsonObject ?: return null
        val element = block[actionId] as? JsonObject ?: return null
        return (element["selected_user"] as? JsonPrimitive)?.contentOrNull
    }

    private suspend fun executeUserRuleSubmit(
        userId: String,
        view: JsonObject,
        privateMetadata: String,
        triggerId: String?
    ) {
        if (!isAdmin(userId)) {
            logger.warn("User $userId is not authorized to submit user rules")
            if (triggerId != null) openUnauthorizedError(triggerId)
            return
        }

        val values = view["state"]?.jsonObject?.get("values") as? JsonObject
        val targetUser = extractSelectedUser(values, "user_block", "user_input")
        if (targetUser.isNullOrBlank()) {
            logger.warn("User rule submission missing user")
            return
        }

        val pattern = extractInputValue(values, "pattern_block", "pattern_input")?.trim()?.ifBlank { null } ?: "*"
        // an invalid regex would break the decision engine for this user, so we refuse to store it
        if (runCatching { ScopeMatcher.fromString(pattern) }.isFailure) {
            logger.warn("User rule submission by $userId has an invalid pattern: $pattern")
            return
        }

        val actionStr = extractSelectedOption(values, "action_block", "action_input")
        val action = actionStr?.let { runCatching { UserRuleAction.valueOf(it) }.getOrNull() } ?: UserRuleAction.REVIEW

        val scopeTypeStr = extractSelectedOption(values, "scope_type_block", "scope_type_input")
        val scopeType = scopeTypeStr?.let { runCatching { ScopeType.valueOf(it) }.getOrNull() } ?: ScopeType.BOTH

        val description = extractInputValue(values, "description_block", "description_input")?.trim()

        val existingId = privateMetadata.toLongOrNull()
        if (existingId != null && existingId > 0) {
            val existing = InstallRequestRepository.getCustomUserRule(existingId)
            val updated = CustomUserRule(
                id = existingId,
                userId = targetUser,
                pattern = pattern,
                action = action,
                scopeType = scopeType,
                enabled = existing?.enabled ?: true,
                description = description,
            )
            InstallRequestRepository.updateCustomUserRule(updated, userId)
            logger.info("Updated user rule $existingId for user $targetUser by user $userId")
        } else {
            val newRule = CustomUserRule(
                userId = targetUser,
                pattern = pattern,
                action = action,
                scopeType = scopeType,
                enabled = true,
                description = description,
            )
            InstallRequestRepository.addCustomUserRule(newRule, userId)
            logger.info("Created new user rule for user $targetUser with pattern $pattern by user $userId")
        }

        SlackWorkflowService.publishAppHome(userId)
    }

    private suspend fun executeDeleteUserRuleSubmit(
        userId: String,
        privateMetadata: String,
        triggerId: String?
    ) {
        if (!isAdmin(userId)) {
            logger.warn("User $userId is not authorized to delete user rules")
            if (triggerId != null) openUnauthorizedError(triggerId)
            return
        }

        val ruleId = privateMetadata.toLongOrNull() ?: return
        InstallRequestRepository.deleteCustomUserRule(ruleId)
        logger.info("Deleted user rule $ruleId by user $userId")
        SlackWorkflowService.publishAppHome(userId)
    }

    // opens an error modal and returns true if the app of the request is protected (and can therefore not be restricted)
    private suspend fun openProtectedRestrictError(requestId: String, triggerId: String): Boolean {
        val record = InstallRequestRepository.getRequest(requestId) ?: return false
        if (!InstallRequestRepository.isAppProtected(record.appId)) return false
        SlackManager.openView(
            triggerId,
            SlackWorkflowService.buildInfoModal(
                "Protected app",
                ":shield: *${record.appName}* is a protected app. It can not be restricted by anyone."
            )
        )
        return true
    }

    private suspend fun handleAdminAddProtectedApp(userId: String, triggerId: String) {
        if (!isAdmin(userId)) {
            logger.warn("User $userId is not authorized to protect apps")
            openUnauthorizedError(triggerId)
            return
        }
        SlackManager.openView(triggerId, SlackWorkflowService.buildProtectAppModal())
    }

    private suspend fun handleAdminRemoveProtectedApp(userId: String, appId: String, triggerId: String) {
        if (!isAdmin(userId)) {
            logger.warn("User $userId is not authorized to unprotect apps")
            openUnauthorizedError(triggerId)
            return
        }
        val app = InstallRequestRepository.getProtectedApp(appId) ?: return
        val modal = SlackWorkflowService.buildAreYouSureModal(
            title = "Remove Protection",
            callbackId = "modal_unprotect_app_submit",
            metadata = app.appId,
            submitButton = "Remove",
            cancelButton = "Cancel",
            message = "Remove the protection of *${app.appName ?: app.appId}* (`${app.appId}`)? Team members can then approve and restrict it again."
        )
        SlackManager.openView(triggerId, modal)
    }

    private suspend fun executeProtectAppSubmit(userId: String, values: JsonObject?, triggerId: String) {
        if (!isAdmin(userId)) {
            logger.warn("User $userId is not authorized to protect apps")
            openUnauthorizedError(triggerId)
            return
        }
        val input = extractInputValue(values, "protect_app_block", "protect_app_input")?.trim() ?: return
        val reason = extractInputValue(values, "protect_reason_block", "protect_reason_input")?.trim()?.ifBlank { null }

        when (val result = AppLookup.resolve(input)) {
            is AppLookup.Result.NotFound -> {
                SlackManager.openView(triggerId, SlackWorkflowService.buildInfoModal("App not found", ":mag: ${result.message}"))
            }

            is AppLookup.Result.Found -> {
                val appName = InstallRequestRepository.getRequestsForApp(result.appId, limit = 1).firstOrNull()?.appName
                val added = InstallRequestRepository.protectApp(result.appId, appName, userId, reason)
                if (added) {
                    val appText = "<${com.fantamomo.slack.approver.data.Constants.MARKETPLACE_URL}${result.appId}|${appName ?: result.appId}>"
                    SlackManager.sendTextMessage(
                        Config.SLACK_CHANNEL_LOG,
                        ":shield: $appText is now protected by <@$userId>. It can no longer be restricted or uninstalled."
                    )
                    if (InstallRequestRepository.isAppRestricted(result.appId)) {
                        SlackManager.openView(
                            triggerId,
                            SlackWorkflowService.buildInfoModal(
                                "App protected",
                                ":warning: The app is protected now, but it is still restricted. Approve it to remove the restriction."
                            )
                        )
                    }
                }
                SlackWorkflowService.publishAppHome(userId)
            }
        }
    }

    private suspend fun executeUnprotectAppSubmit(userId: String, appId: String, triggerId: String) {
        if (!isAdmin(userId)) {
            logger.warn("User $userId is not authorized to unprotect apps")
            openUnauthorizedError(triggerId)
            return
        }
        if (InstallRequestRepository.unprotectApp(appId)) {
            SlackManager.sendTextMessage(
                Config.SLACK_CHANNEL_LOG,
                ":unlock: The protection of `$appId` was removed by <@$userId>."
            )
        }
        SlackWorkflowService.publishAppHome(userId)
    }

    private suspend fun openUnauthorizedError(triggerId: String) {
        SlackWorkflowService.openUnauthorizedMessage(triggerId)
    }

    private suspend fun openStateMismatchError(triggerId: String) {
        SlackWorkflowService.openStateMismatchMessage(triggerId)
    }


    private suspend fun openUnauthorizedError(responseUrl: Url) {
        require(responseUrl.host == "hooks.slack.com") { "Invalid response URL: $responseUrl" }
        SlackWorkflowService.sendUnauthorizedMessage(responseUrl)
    }
}
