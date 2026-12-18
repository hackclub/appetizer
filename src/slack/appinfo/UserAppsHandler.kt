package com.fantamomo.slack.approver.slack.appinfo

import com.fantamomo.slack.approver.manager.AppDirectoryManager
import com.fantamomo.slack.approver.manager.InstallRequestRepository
import com.fantamomo.slack.approver.manager.SlackManager
import com.fantamomo.slack.approver.manager.UserAppsIndex
import com.fantamomo.slack.approver.slack.SlackInteractionHandler
import com.fantamomo.slack.approver.slack.SlackWorkflowService
import com.fantamomo.slack.approver.utils.ExpiringCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.minutes
import com.google.gson.JsonObject as GsonObject

// handles the user apps modal (opened via "/app-approver user <user>", admins only).
//
// The data is collected once when the modal is opened and cached, so the list buttons open instantly
// (the trigger id is only valid for 3 seconds). The "App info" menu opens the app info modal on top of it.
object UserAppsHandler {
    private val logger = LoggerFactory.getLogger(UserAppsHandler::class.java)

    private const val MAX_REQUESTS = 500
    private const val ERROR_MESSAGE = ":no_entry_sign: Something went wrong while collecting the apps of the user. Please try again."

    private val cache = ExpiringCache<String, UserApps>(maxSize = 25, defaultTtl = 15.minutes)

    suspend fun open(userId: String, triggerId: String, target: String) {
        if (!SlackInteractionHandler.isAdmin(userId)) {
            SlackWorkflowService.openUnauthorizedMessage(triggerId)
            return
        }
        val viewId = SlackManager.openViewForId(triggerId, UserAppsViews.loadingModal(target))
        if (viewId.isNullOrEmpty()) {
            logger.warn("Could not open the user apps modal for $userId")
            return
        }
        show(viewId, target) { UserAppsViews.mainModal(load(target)) }
    }

    // returns true if the action belongs to the user apps modal
    suspend fun handleBlockAction(
        userId: String,
        triggerId: String,
        actionId: String,
        action: JsonObject,
        view: JsonObject?,
    ): Boolean {
        val isDetail = actionId.startsWith(UserAppsViews.ACTION_DETAIL)
        val isPage = actionId.startsWith(UserAppsViews.ACTION_PAGE)
        val isAppInfo = actionId == UserAppsViews.ACTION_APP_INFO
        if (!isDetail && !isPage && !isAppInfo) return false

        if (!SlackInteractionHandler.isAdmin(userId)) {
            SlackWorkflowService.openUnauthorizedMessage(triggerId)
            return true
        }

        if (isAppInfo) {
            val appId = ((action["selected_option"] as? JsonObject)?.get("value") as? JsonPrimitive)?.contentOrNull
                ?.takeIf { isAppId(it) }
                ?: return true
            AppInfoHandler.push(userId, triggerId, appId)
            return true
        }

        val target = (view?.get("private_metadata") as? JsonPrimitive)?.contentOrNull?.takeIf { isUserId(it) } ?: return true
        val viewId = (view["id"] as? JsonPrimitive)?.contentOrNull ?: return true
        val value = (action["value"] as? JsonPrimitive)?.contentOrNull ?: return true
        val cached = cache[target]

        if (isDetail) {
            val detail = UserAppsDetail.entries.find { it.name == value } ?: return true
            if (cached != null) {
                SlackManager.pushView(triggerId, UserAppsViews.detailModal(cached, detail, 0))
            } else {
                val pushedId = SlackManager.pushView(triggerId, UserAppsViews.loadingModal(target))
                if (pushedId.isNullOrEmpty()) return true
                show(pushedId, target) { UserAppsViews.detailModal(load(target), detail, 0) }
            }
        } else {
            val [detailName, page] = value.split(':', limit = 2).let { it[0] to (it.getOrNull(1)?.toIntOrNull() ?: 0) }
            val detail = UserAppsDetail.entries.find { it.name == detailName } ?: return true
            if (cached != null) {
                SlackManager.updateView(viewId, UserAppsViews.detailModal(cached, detail, page))
            } else {
                SlackManager.updateView(viewId, UserAppsViews.loadingModal(target))
                show(viewId, target) { UserAppsViews.detailModal(load(target), detail, page) }
            }
        }
        return true
    }

    // collects everything about the apps of the user, always fresh, and caches it
    private suspend fun load(target: String): UserApps {
        val requests = InstallRequestRepository.getUserRequests(target, limit = MAX_REQUESTS)
        val installed = try {
            AppDirectoryManager.installedAppsForUser(target)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Could not load the installed apps of {}", target, e)
            null
        }
        val authorizations = UserAppsIndex.authorizationsOf(target)
        val ids = requests.map { it.appId } + authorizations.map { it.appId }
        val data = UserApps(
            userId = target,
            requests = requests,
            requestLimitReached = requests.size >= MAX_REQUESTS,
            installed = installed,
            installedAvailable = AppDirectoryManager.canListInstalled(),
            authorizations = authorizations,
            index = if (UserAppsIndex.canBeUsed()) UserAppsIndex.status() else null,
            knownNames = ids.distinct().mapNotNull { id -> cleanLine(AppDirectoryManager.installedApp(id)?.name)?.let { id to it } }.toMap(),
            collectedAt = System.currentTimeMillis() / 1000,
        )
        cache[target] = data
        return data
    }

    // builds the view and shows it in the given (already opened) loading view, an error view if building fails
    private suspend fun show(viewId: String, target: String, build: suspend () -> GsonObject) {
        val view = try {
            build()
        } catch (e: CancellationException) {
            withContext(NonCancellable) { SlackManager.updateView(viewId, AppInfoViews.messageModal("Error", ERROR_MESSAGE)) }
            throw e
        } catch (e: Throwable) {
            logger.error("Failed to build the user apps view for $target", e)
            AppInfoViews.messageModal("Error", ERROR_MESSAGE)
        }
        if (!SlackManager.updateView(viewId, view)) {
            logger.warn("Slack did not accept the user apps view for $target")
            SlackManager.updateView(
                viewId,
                AppInfoViews.messageModal("Error", ":warning: The apps were collected, but Slack did not accept the view. Please try again.")
            )
        }
    }
}
