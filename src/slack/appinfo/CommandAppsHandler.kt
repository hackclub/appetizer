package com.fantamomo.slack.approver.slack.appinfo

import com.fantamomo.slack.approver.manager.AppCommandManager
import com.fantamomo.slack.approver.manager.AppDirectoryManager
import com.fantamomo.slack.approver.manager.InstallRequestRepository
import com.fantamomo.slack.approver.manager.SlackManager
import com.fantamomo.slack.approver.slack.SlackInteractionHandler
import com.fantamomo.slack.approver.slack.SlackWorkflowService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.slf4j.LoggerFactory

// handles the modal of "/app-approver command </command>" (admins and team members): the app which owns a slash command
// now, the apps which owned it before and the apps which requested it. The "App info" menu opens the app info modal.
object CommandAppsHandler {
    private val logger = LoggerFactory.getLogger(CommandAppsHandler::class.java)

    private const val ERROR_MESSAGE = ":no_entry_sign: Something went wrong while collecting the apps of the command. Please try again."

    private suspend fun isAllowed(userId: String) =
        SlackInteractionHandler.isAdmin(userId) || InstallRequestRepository.isTeamMemberAuthorized(userId)

    suspend fun open(userId: String, triggerId: String, command: String) {
        if (!isAllowed(userId)) {
            SlackWorkflowService.openUnauthorizedMessage(triggerId)
            return
        }
        val viewId = SlackManager.openViewForId(triggerId, CommandAppsViews.loadingModal(command))
        if (viewId.isNullOrEmpty()) {
            logger.warn("Could not open the command apps modal for $userId")
            return
        }
        val view = try {
            CommandAppsViews.mainModal(load(command))
        } catch (e: CancellationException) {
            withContext(NonCancellable) { SlackManager.updateView(viewId, AppInfoViews.messageModal("Error", ERROR_MESSAGE)) }
            throw e
        } catch (e: Throwable) {
            logger.error("Failed to build the command apps view for $command", e)
            AppInfoViews.messageModal("Error", ERROR_MESSAGE)
        }
        if (!SlackManager.updateView(viewId, view)) {
            logger.warn("Slack did not accept the command apps view for $command")
            SlackManager.updateView(
                viewId,
                AppInfoViews.messageModal("Error", ":warning: The apps were collected, but Slack did not accept the view. Please try again.")
            )
        }
    }

    // returns true if the action belongs to the command apps modal
    suspend fun handleBlockAction(userId: String, triggerId: String, actionId: String, action: JsonObject): Boolean {
        if (actionId != CommandAppsViews.ACTION_APP_INFO) return false
        val appId = ((action["selected_option"] as? JsonObject)?.get("value") as? JsonPrimitive)?.contentOrNull
            ?.takeIf { isAppId(it) }
            ?: return true
        // checks the permissions itself
        AppInfoHandler.push(userId, triggerId, appId)
        return true
    }

    private suspend fun load(command: String): CommandApps {
        val registrations = AppCommandManager.registrations(command)
        val rows = buildList {
            addAll(listOfNotNull(registrations.owner))
            addAll(registrations.alsoActive)
            addAll(registrations.previous)
            addAll(registrations.requested)
        }
        val appIds = rows.map { it.app }.filter { isAppId(it) }.distinct()
        val names = appIds.mapNotNull { id ->
            val name = cleanLine(AppDirectoryManager.installedApp(id)?.name)
                ?: cleanLine(InstallRequestRepository.getLatestAppName(id))
            name?.let { id to it }
        }.toMap()
        val installedIds = AppDirectoryManager.installedAppIds()
        return CommandApps(
            command = command,
            registrations = registrations,
            names = names,
            // an empty snapshot means it is not loaded (yet), there are always installed apps in a real org
            installed = installedIds.takeIf { AppDirectoryManager.canListInstalled() && it.isNotEmpty() },
            ownerIsCore = registrations.owner?.let { AppCommandManager.isCore(it.app) } == true,
            collectedAt = System.currentTimeMillis() / 1000,
        )
    }
}
