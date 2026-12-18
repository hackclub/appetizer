package com.fantamomo.slack.approver.slack.appinfo

import com.fantamomo.slack.approver.data.Config
import com.fantamomo.slack.approver.data.Constants.MARKETPLACE_URL
import com.fantamomo.slack.approver.data.SharedData
import com.fantamomo.slack.approver.manager.AppDirectoryManager
import com.fantamomo.slack.approver.manager.InstallRequestRepository
import com.fantamomo.slack.approver.manager.SlackManager
import com.fantamomo.slack.approver.model.AppRestrictionType
import com.fantamomo.slack.approver.slack.SlackInteractionHandler
import com.fantamomo.slack.approver.slack.SlackWorkflowService
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import com.google.gson.JsonObject as GsonObject

// handles everything around the app info modal (opened via "/app-approver info <app>" or the button in the review queue)
//
// Views are shown instantly if the app is already in the cache (AppDetailsService).
// Otherwise a loading view with a to-do list is shown first (the trigger id is only valid for 3 seconds),
// which is updated while the data is collected and replaced by the real view at the end.
object AppInfoHandler {
    private val logger = LoggerFactory.getLogger(AppInfoHandler::class.java)

    private const val ERROR_MESSAGE = ":no_entry_sign: Something went wrong while collecting the app information. Please try again."

    private suspend fun viewer(userId: String): AppInfoViewer {
        val isAdmin = SlackInteractionHandler.isAdmin(userId)
        val isTeam = isAdmin || InstallRequestRepository.isTeamMemberAuthorized(userId)
        return AppInfoViewer(userId, isAdmin, isTeam)
    }

    // the review queue button, opens a modal where the user can enter the app
    suspend fun openLookupModal(userId: String, triggerId: String) {
        if (!viewer(userId).isTeam) {
            SlackWorkflowService.openUnauthorizedMessage(triggerId)
            return
        }
        SlackManager.openView(triggerId, AppInfoViews.lookupModal())
    }

    // opens the info modal for the given input (from the slash command or the lookup modal), always with fresh data
    suspend fun open(userId: String, triggerId: String, input: String) {
        val viewer = viewer(userId)
        if (!viewer.isTeam) {
            SlackWorkflowService.openUnauthorizedMessage(triggerId)
            return
        }

        val target = input.trim().take(100)
        val viewId = SlackManager.openViewForId(
            triggerId,
            AppInfoViews.progressModal(target, AppInfoProgress.initialStates(appKnown = false))
        )
        if (viewId.isNullOrEmpty()) {
            logger.warn("Could not open the app info modal for $userId")
            return
        }

        showWithProgress(viewId, target, appKnown = false) { progress ->
            when (val result = AppLookup.resolve(input)) {
                is AppLookup.Result.NotFound -> {
                    progress[CollectStep.LOOKUP] = StepState.FAILED
                    AppInfoViews.messageModal("App not found", result.message)
                }

                is AppLookup.Result.Found -> {
                    progress[CollectStep.LOOKUP] = StepState.DONE
                    val details = AppDetailsService.get(result.appId, result.requestId, forceRefresh = true, progress = progress)
                    // a typo in an app id is not an error, but there is nothing useful to show
                    if (details.isKnown) AppInfoViews.mainModal(details, viewer)
                    else AppInfoViews.unknownAppModal(details.appId, details.warnings)
                }
            }
        }
    }

    // pushes the info modal of the app on top of another modal (e.g. the user apps modal)
    suspend fun push(userId: String, triggerId: String, appId: String) {
        val cached = AppDetailsService.getCached(appId)
        val viewer = viewer(userId)
        if (!viewer.isTeam) {
            SlackWorkflowService.openUnauthorizedMessage(triggerId)
            return
        }
        if (cached != null) {
            SlackManager.pushView(triggerId, AppInfoViews.mainModal(cached, viewer))
            return
        }
        pushWithProgress(triggerId, AppInfoViews.Metadata(appId, null)) { progress ->
            val details = load(AppInfoViews.Metadata(appId, null), progress)
            if (details.isKnown) AppInfoViews.mainModal(details, viewer)
            else AppInfoViews.unknownAppModal(details.appId, details.warnings)
        }
    }

    // the user submitted the lookup modal
    suspend fun handleLookupSubmit(userId: String, triggerId: String, values: JsonObject?) {
        val input = ((values?.get("lookup_block") as? JsonObject)?.get("lookup_input") as? JsonObject)
            ?.get("value")
            ?.let { (it as? JsonPrimitive)?.contentOrNull }
            ?: return
        open(userId, triggerId, input)
    }

    // returns true if the action belongs to the app info modal
    suspend fun handleBlockAction(
        userId: String,
        triggerId: String,
        actionId: String,
        value: String,
        view: JsonObject?
    ): Boolean {
        if (actionId == AppInfoViews.ACTION_LOOKUP) {
            openLookupModal(userId, triggerId)
            return true
        }
        val isDetail = actionId.startsWith(AppInfoViews.ACTION_DETAIL)
        val isPage = actionId.startsWith(AppInfoViews.ACTION_PAGE)
        val isAdmin = actionId.startsWith(AppInfoViews.ACTION_ADMIN)
        if (!isDetail && !isPage && !isAdmin) return false

        val metadata = (view?.get("private_metadata") as? JsonPrimitive)?.contentOrNull
            ?.let { AppInfoViews.Metadata.decode(it) }
            ?: return true
        val viewId = (view["id"] as? JsonPrimitive)?.contentOrNull ?: return true

        // the cached details are used before anything else (even the permission check) because the trigger id
        // expires after 3 seconds, the permission check is cheap anyway
        val cached = AppDetailsService.getCached(metadata.appId, metadata.requestId)

        val viewer = viewer(userId)
        if (!viewer.isTeam) {
            SlackWorkflowService.openUnauthorizedMessage(triggerId)
            return true
        }

        when {
            isDetail -> {
                val detail = AppInfoDetail.entries.find { it.name == value } ?: return true
                if (cached != null) {
                    SlackManager.pushView(triggerId, AppInfoViews.detailModal(cached, detail, 0))
                } else {
                    pushWithProgress(triggerId, metadata) { progress ->
                        AppInfoViews.detailModal(load(metadata, progress), detail, 0)
                    }
                }
            }

            isPage -> {
                val (detailName, page) = value.split(':', limit = 2).let { it[0] to (it.getOrNull(1)?.toIntOrNull() ?: 0) }
                val detail = AppInfoDetail.entries.find { it.name == detailName } ?: return true
                if (cached != null) {
                    SlackManager.updateView(viewId, AppInfoViews.detailModal(cached, detail, page))
                } else {
                    // no trigger id needed, the current view is replaced with the to-do list
                    SlackManager.updateView(viewId, AppInfoViews.progressModal(metadata.appId, AppInfoProgress.initialStates(appKnown = true)))
                    showWithProgress(viewId, metadata.appId, appKnown = true) { progress ->
                        AppInfoViews.detailModal(load(metadata, progress), detail, page)
                    }
                }
            }

            else -> {
                if (!viewer.isAdmin) {
                    SlackManager.pushView(triggerId, AppInfoViews.messageModal("Not allowed", ":no_entry_sign: Only admins can do this."))
                    return true
                }
                val action = AppAdminAction.entries.find { it.name == value } ?: return true
                fun build(details: AppDetails) = protectionError(details, action)
                    ?.let { AppInfoViews.messageModal("Not allowed", it) }
                    ?: AppInfoViews.actionModal(details, action, viewId)

                if (cached != null) {
                    SlackManager.pushView(triggerId, build(cached))
                } else {
                    pushWithProgress(triggerId, metadata) { progress -> build(load(metadata, progress)) }
                }
            }
        }
        return true
    }

    private suspend fun load(metadata: AppInfoViews.Metadata, progress: AppInfoProgress) =
        AppDetailsService.get(metadata.appId, metadata.requestId, progress = progress)

    // pushes the to-do list and replaces it with the real view once it is built
    private suspend fun pushWithProgress(
        triggerId: String,
        metadata: AppInfoViews.Metadata,
        build: suspend (AppInfoProgress) -> GsonObject
    ) {
        val pushedId = SlackManager.pushView(
            triggerId,
            AppInfoViews.progressModal(metadata.appId, AppInfoProgress.initialStates(appKnown = true))
        )
        if (pushedId.isNullOrEmpty()) {
            logger.warn("Could not push the app info loading view for ${metadata.appId}")
            return
        }
        showWithProgress(pushedId, metadata.appId, appKnown = true, build)
    }

    // builds the view while reporting the progress in the given (already opened) view.
    // The final view (or an error view) is always shown, even if building fails or the coroutine is cancelled.
    private suspend fun showWithProgress(
        viewId: String,
        target: String,
        appKnown: Boolean,
        build: suspend (AppInfoProgress) -> GsonObject
    ) {
        val progress = AppInfoProgress(viewId, target, appKnown)
        val view = try {
            build(progress)
        } catch (e: CancellationException) {
            progress.finish(AppInfoViews.messageModal("Error", ERROR_MESSAGE))
            throw e
        } catch (e: Throwable) {
            logger.error("Failed to build the app info view for $target", e)
            AppInfoViews.messageModal("Error", ERROR_MESSAGE)
        }
        progress.finish(view)
    }

    // the message why the action is not allowed because the app is protected (or this bot), or null if it is allowed
    private fun protectionError(details: AppDetails, action: AppAdminAction): String? {
        if (details.isSelf && (action == AppAdminAction.RESTRICT || action == AppAdminAction.UNINSTALL)) {
            return "*${esc(details.name)}* is this bot. It can not restrict or uninstall itself, nobody could approve anything afterwards."
        }
        if (details.isSelf && action == AppAdminAction.CLEAR_RESOLUTION) {
            return "*${esc(details.name)}* is this bot. It can not clear its own resolution."
        }
        if (details.protection == null) return null
        return when (action) {
            AppAdminAction.RESTRICT -> "*${esc(details.name)}* is protected and can not be restricted by anyone. Remove the protection first."
            AppAdminAction.UNINSTALL -> "*${esc(details.name)}* is protected and can not be uninstalled by anyone. Remove the protection first."
            AppAdminAction.PROTECT -> "*${esc(details.name)}* is already protected."
            AppAdminAction.CLEAR_RESOLUTION -> "*${esc(details.name)}* is protected, its resolution can not be cleared. Remove the protection first."
            else -> null
        }
    }

    // actions which are currently executed (appId|action), so a double click or two admins at the same time
    // can not run the same action twice (e.g. two "approved for the organisation" log messages)
    private val runningActions = ConcurrentHashMap.newKeySet<String>()

    // the admin confirmed an action in the confirmation modal
    suspend fun handleActionSubmit(
        userId: String,
        privateMetadata: String,
        reason: String?,
        restrictionType: AppRestrictionType,
    ) {
        val metadata = AppInfoViews.ActionMetadata.decode(privateMetadata) ?: run {
            logger.warn("Invalid metadata of the app info action modal: ${privateMetadata.take(200)}")
            return
        }
        val action = metadata.action
        val appId = metadata.appId
        val requestId = metadata.focusRequestId
        val rootViewId = metadata.rootViewId

        val viewer = viewer(userId)
        if (!viewer.isAdmin) {
            logger.warn("User $userId tried to perform $action on $appId without being an admin")
            return
        }

        val key = "$appId|${action.name}"
        val notice = if (!runningActions.add(key)) {
            AppInfoNotice("This action is already being performed by someone else, please wait a moment.", success = false)
        } else try {
            // never use cached data here, the decision must be based on the current state
            AppDetailsService.invalidate(appId)
            val details = AppDetailsService.get(appId, requestId, forceRefresh = true)
            staleError(details, action, metadata)
                ?: execute(userId, action, details, reason?.trim()?.ifBlank { null }, restrictionType)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Failed to perform $action on $appId by $userId", e)
            AppInfoNotice("Something went wrong, check the logs.", success = false)
        } finally {
            runningActions.remove(key)
        }

        AppDetailsService.invalidate(appId)
        if (rootViewId != null) {
            val view = try {
                AppInfoViews.mainModal(AppDetailsService.get(appId, requestId, forceRefresh = true), viewer, notice)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to refresh the app info modal of $appId", e)
                AppInfoViews.messageModal("App Info", "${notice.text}\n\nThe information could not be refreshed, please open the app info again.")
            }
            SlackManager.updateView(rootViewId, view)
        }
    }

    // the action was confirmed for a specific state of the app, if it changed since then the admin has to look again
    // (e.g. the pending request was denied by another reviewer and "approve" would now approve the whole organisation)
    private fun staleError(details: AppDetails, action: AppAdminAction, metadata: AppInfoViews.ActionMetadata): AppInfoNotice? {
        if (action != AppAdminAction.APPROVE && action != AppAdminAction.RESTRICT) return null
        val current = details.actionableRequest
        val changed = current?.requestId != metadata.expectedRequestId ||
                (metadata.expectedStateId != null && current?.stateId != metadata.expectedStateId)
        if (!changed) return null
        return AppInfoNotice(
            "The requests of this app changed while the confirmation was open, nothing was done. Please check the app again.",
            success = false
        )
    }

    // executes the action and returns the notice shown at the top of the modal
    private suspend fun execute(
        userId: String,
        action: AppAdminAction,
        details: AppDetails,
        reason: String?,
        restrictionType: AppRestrictionType,
    ): AppInfoNotice {
        protectionError(details, action)?.let { return AppInfoNotice(it.replace("*", ""), success = false) }

        val appId = details.appId
        val appText = "<$MARKETPLACE_URL$appId|${esc(details.name)}>"
        val reasonText = reason?.let { " (${esc(it.take(500))})" } ?: ""
        val request = details.actionableRequest

        fun ok(text: String) = AppInfoNotice(text, success = true)
        fun failed(text: String) = AppInfoNotice(text, success = false)

        return when (action) {
            AppAdminAction.APPROVE -> {
                if (request != null) {
                    // same rule as for the approve button in the review channel
                    if (request.userId == userId && !Config.ALLOW_APPROVING_OWN) {
                        return failed("You requested this app yourself, another team member needs to approve it.")
                    }
                    if (!SlackInteractionHandler.performApprove(userId, request, reason)) {
                        return failed("The request was changed by someone else in the meantime, please try again.")
                    }
                    if (details.restriction != null) InstallRequestRepository.unrestrictApp(appId)
                    ok("The request ${request.requestId} of <@${request.userId}> was approved.")
                } else {
                    if (!SlackManager.approveApp(appId, null, SharedData.enterpriseId, null)) {
                        return failed("Slack did not accept the approval, check the logs.")
                    }
                    if (details.restriction != null) InstallRequestRepository.unrestrictApp(appId)
                    log(":white_check_mark: $appText was approved for the organisation by <@$userId>$reasonText.")
                    ok("The app was approved for the organisation.")
                }
            }

            AppAdminAction.RESTRICT -> {
                if (request != null) {
                    if (!SlackInteractionHandler.performRestrict(userId, request, reason, restrictionType)) {
                        return failed("The request was changed by someone else in the meantime, please try again.")
                    }
                } else {
                    InstallRequestRepository.restrictApp(appId, details.name.take(100), userId, reason, restrictionType)
                    if (!SlackManager.restrictApp(appId, null, SharedData.enterpriseId, null)) {
                        return failed("Slack did not accept the ${restrictionType.label.lowercase()}. The setting was saved locally.")
                    }
                    log(":lock: ${restrictionType.label} applied to $appText by <@$userId>$reasonText.")
                }
                ok("${restrictionType.label} applied.")
            }

            AppAdminAction.UNINSTALL -> {
                if (!SlackManager.uninstallApp(appId)) {
                    return failed("Slack did not uninstall the app, check the logs.")
                }
                log(":wastebasket: $appText was uninstalled from the organisation by <@$userId>$reasonText.")
                ok("The app was uninstalled from the organisation.")
            }

            AppAdminAction.PROTECT -> {
                if (!InstallRequestRepository.protectApp(appId, details.name, userId, reason)) {
                    return failed("The app is already protected.")
                }
                log(":shield: $appText is now protected by <@$userId>$reasonText. It can no longer be restricted or uninstalled.")
                ok("The app is now protected.")
            }

            AppAdminAction.UNPROTECT -> {
                if (!InstallRequestRepository.unprotectApp(appId)) return failed("The app was not protected.")
                log(":unlock: The protection of $appText was removed by <@$userId>$reasonText.")
                ok("The protection was removed.")
            }

            AppAdminAction.CLEAR_RESOLUTION -> {
                if (!SlackManager.clearResolution(appId, enterpriseId = SharedData.enterpriseId)) {
                    return failed("Slack did not clear the resolution, check the logs.")
                }
                AppDirectoryManager.forgetDecision(appId)
                if (InstallRequestRepository.isAppRestricted(appId)) InstallRequestRepository.unrestrictApp(appId)
                log(":leftwards_arrow_with_hook: The resolution of $appText was cleared by <@$userId>$reasonText. It is no longer approved or restricted.")
                ok("The resolution was cleared. The app is no longer approved or restricted.")
            }
        }
    }

    private suspend fun log(text: String) {
        SlackManager.sendTextMessage(Config.SLACK_CHANNEL_LOG, text)
    }
}
