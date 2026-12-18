package com.fantamomo.slack.approver.manager

import com.fantamomo.slack.approver.data.SharedData
import com.fantamomo.slack.approver.model.AppRequested
import com.fantamomo.slack.approver.slack.SlackWorkflowService
import com.fantamomo.slack.approver.utils.Metrics
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.slf4j.LoggerFactory

// handles the events of the Events API, the same for HTTP and Socket Mode
object SlackEventDispatcher {
    private val logger = LoggerFactory.getLogger(SlackEventDispatcher::class.java)

    suspend fun handle(event: JsonObject) {
        Metrics.incomingSlack.increment()
        val type = event.string("type")
        try {
            when (type) {
                "app_requested" -> {
                    val element = event["app_request"] ?: event
                    AppManager.incomingAppRequest(SharedData.json.decodeFromJsonElement(AppRequested.serializer(), element))
                }

                "app_installed" -> {
                    val appId = event.string("app_id") ?: return logger.info("Received app_installed without app_id")
                    UserAppsIndex.refreshSoon(appId)
                    AppChangeManager.onAppInstalled(
                        appId = appId,
                        appName = event.string("app_name"),
                        userId = event.string("user_id"),
                        teamId = event.string("team_id"),
                    )
                }

                "app_home_opened" -> {
                    val userId = event.string("user")
                    if (!userId.isNullOrBlank()) {
                        SlackWorkflowService.handleAppHomeOpened(userId)
                    }
                }

                // message.channels / message.groups (only with the channels:history / groups:history scopes)
                "message" -> {
                    ReviewAnchorManager.onMessageEvent(event)
                    ApprovalsChannelManager.onMessageEvent(event)
                }

                else -> logger.debug("Unhandled Slack event type: {}", type)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Failed to process Slack event $type", e)
        }
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}
