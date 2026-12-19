package com.fantamomo.slack.approver.slack

import com.fantamomo.slack.approver.data.Config
import com.fantamomo.slack.approver.data.Constants
import com.fantamomo.slack.approver.data.Constants.BULLET
import com.fantamomo.slack.approver.data.Constants.MARKETPLACE_URL
import com.fantamomo.slack.approver.data.Settings
import com.fantamomo.slack.approver.decision.DecisionContext
import com.fantamomo.slack.approver.decision.ScopePolicy
import com.fantamomo.slack.approver.manager.*
import com.fantamomo.slack.approver.model.*
import com.fantamomo.slack.approver.utils.ExpiringCache
import com.fantamomo.slack.approver.utils.blockkit.TagColor
import com.fantamomo.slack.approver.utils.blockkit.TextStyle
import com.fantamomo.slack.approver.utils.blockkit.addMarkdown
import com.fantamomo.slack.approver.utils.blockkit.tag
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.slack.api.model.kotlin_extension.block.ActionsBlockBuilder
import com.slack.api.model.kotlin_extension.block.composition.dsl.RichTextObjectDsl
import com.slack.api.model.kotlin_extension.block.dsl.LayoutBlockDsl
import com.slack.api.model.kotlin_extension.block.element.ListStyle
import com.slack.api.model.kotlin_extension.block.element.RichTextSectionElementBuilder
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

// a tone of functions to help interact which slac
object SlackWorkflowService {
    private val logger = LoggerFactory.getLogger(SlackWorkflowService::class.java)

    private const val MAX_ADMIN_RULES_SHOWN = 55

    private const val MAX_ADMIN_USER_RULES_SHOWN = 15

    private const val MAX_ADMIN_PROTECTED_APPS_SHOWN = 8

    private const val MAX_TEST_INACTIVE_SHOWN = 40

    // only used for a 30-second cooldown, so the entries can expire (before, every user stayed in this map forever)
    private val appHomeCheckCooldown = ExpiringCache<String, Instant>(maxSize = 5_000, defaultTtl = 30.seconds)

    enum class HomeView { TEAM, REQUESTS, ADMIN, INFO, SYSTEM }

    private data class HomeTab(val view: HomeView, val label: String, val actionId: String)

    private data class ScopeTestInput(val scope: String, val tokenType: String, val verified: Boolean)

    private val homeViews = ConcurrentHashMap<String, HomeView>()

    private val scopeTests = ConcurrentHashMap<String, ScopeTestInput>()

    private fun isScopeInfoScreenEnabled(): Boolean =
        SettingsManager.bool(Settings.SCOPE_INFO_SCREEN)

    internal fun statusEmoji(status: RequestStatus): String = when (status) {
        RequestStatus.PENDING_REVIEW -> "hourglass_flowing_sand"
        RequestStatus.APPROVED -> "white_check_mark"
        RequestStatus.DENIED -> "no_entry_sign"
        RequestStatus.WITHDRAWN -> "outbox_tray"
    }

    internal fun statusColor(status: RequestStatus, resolution: RequestDecision?): TagColor {
        if (resolution == RequestDecision.UNDONE) return TagColor.PURPLE
        return when (status) {
            RequestStatus.PENDING_REVIEW -> TagColor.YELLOW
            RequestStatus.APPROVED -> TagColor.GREEN
            RequestStatus.DENIED -> TagColor.RED
            RequestStatus.WITHDRAWN -> TagColor.BLUE
        }
    }

    internal fun statusLabel(status: RequestStatus, resolution: RequestDecision?): String {
        if (resolution == RequestDecision.RESTRICTED) return "Restricted"
        if (resolution == RequestDecision.UNDONE) return "Undone"
        return when (status) {
            RequestStatus.PENDING_REVIEW -> "Pending Review"
            RequestStatus.APPROVED -> "Approved"
            RequestStatus.DENIED -> "Denied"
            RequestStatus.WITHDRAWN -> "Withdrawn"
        }
    }

    private fun RichTextSectionElementBuilder.addReason(
        reason: RequestDecisionReason?,
        resolutionMessage: String?,
        resolvedBy: String?
    ) {
        if (resolvedBy == "THIRD_PARTY") {
            return text("The request was resolved by a third party")
        }
        if (resolvedBy != null) {
            text("Resolved by ")
            user(resolvedBy)
            if (!resolutionMessage.isNullOrBlank()) {
                text(" (")
                addMarkdown(resolutionMessage)
                text(")")
            }
            return
        }
        val reason = when (reason) {
            RequestDecisionReason.USER_VERIFIED -> "Verified user with allowed scopes"
            RequestDecisionReason.USER_UNVERIFIED -> "User is not verified"
            RequestDecisionReason.USER_UNVERIFIED_ALLOWED_SCOPES -> "Unverified user with explicitly allowed scopes"
            RequestDecisionReason.ENTERPRISE_INSTALL -> "Enterprise installation"
            RequestDecisionReason.RESTRICTED_SCOPE -> "Restricted scope requested"
            RequestDecisionReason.PREVIOUSLY_DENIED -> "Identical request previously denied"
            RequestDecisionReason.RESTRICTED_APPLICATION -> "Application is restricted"
            RequestDecisionReason.MANUAL_REVIEW -> "Manual review"
            RequestDecisionReason.MANUAL_OVERRIDE -> "Manual override"
            RequestDecisionReason.USER_WITHDRAWN -> "Withdrawn by user"
            RequestDecisionReason.USER_REQUESTED_REVIEW -> "Manual review requested by user"
            RequestDecisionReason.RESOLUTION_UNDONE -> "Resolution undone"
            RequestDecisionReason.COMMAND_ALREADY_IN_USE -> "Command is already in use by another app"
            RequestDecisionReason.SLACK_AUTOMATION -> "The request was resolved by slack automation."
            RequestDecisionReason.THIRD_PARTY -> "The request was resolved by a third party"
            RequestDecisionReason.CUSTOM_USER_RULE -> "Custom rule for this user"
            RequestDecisionReason.PROTECTED_APPLICATION -> "Protected application, only admins can approve it"
            RequestDecisionReason.OPTIONAL_SCOPES_SKIPPED -> "Approved without the optional scopes requiring a review"
            null -> "None"
        }
        text(reason)
    }

    // the manager app (e.g. ChatGPT) with a marketplace link, if we know its id
    private fun RichTextObjectDsl.managerAppText(manager: ManagerApp) {
        val id = manager.id?.takeIf { isManagerAppId(it) }
        val name = manager.name?.replace('\n', ' ')?.trim()?.take(80)?.ifEmpty { null }
        when {
            id != null && name != null -> {
                link(MARKETPLACE_URL + id, name)
                text(" (")
                text(id, style = TextStyle(code = true))
                text(")")
            }
            id != null -> link(MARKETPLACE_URL + id, id)
            name != null -> text(name, style = TextStyle(bold = true))
            else -> text("an unknown app", style = TextStyle(italic = true))
        }
        text(" ")
        tag("manager app", TagColor.PURPLE)
    }

    suspend fun postInitialReviewMessage(
        request: AppRequested,
        isUserVerified: Boolean,
        altOwner: String?,
        decision: DecisionResult,
        decisionContext: DecisionContext,
        stateId: String
    ): String? {
        val appUrl = request.app.appHomepageUrl.ifBlank { request.app.appDirectoryUrl }
        val buttonValue = "${request.id}:$stateId"
        // e.g. ChatGPT or Vercel, which create (and manage) apps for their users
        val managerApp = try {
            AppDirectoryManager.resolveManager(request.app.id, request.managerAppId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Could not resolve the manager app of ${request.app.id}", e)
            request.managerAppId?.let { ManagerApp(it.takeIf { id -> isManagerAppId(id) }, null) }
        }

        val messageTs = SlackManager.sendMessage(Config.SLACK_CHANNEL_REVIEW) {
//            header {
//                text("App Installation Request", true)
//            }
            richText {
                richTextSection {
                    text("App: ", style = TextStyle(bold = true))
                    if (appUrl.isNotBlank()) {
                        link(appUrl, request.app.name)
                    } else {
                        text(request.app.name)
                    }
                    text("\nUser: ", style = TextStyle(bold = true))
                    user(request.user.id)
                    if (managerApp != null) {
                        text("\nVia: ", style = TextStyle(bold = true))
                        managerAppText(managerApp)
                    }
                    text("\nStatus: ", style = TextStyle(bold = true))
                    emoji(statusEmoji(decision.status))
                    text(" ")
                    tag(statusLabel(decision.status, null), statusColor(decision.status, null))
                    text("\nReason: ", style = TextStyle(bold = true))
                    addReason(decision.reason, null, null)
                }
            }
            actions {
                when (decision.status) {
                    RequestStatus.APPROVED -> {
                        button {
                            text("Undo", true)
                            actionId("review_undo")
                            value(buttonValue)
                            style("primary")
                        }
                        button {
                            text("Restrict", true)
                            actionId("review_restrict")
                            value(buttonValue)
                            style("danger")
                        }
                    }
                    RequestStatus.DENIED -> {
                        button {
                            text("Override (Approve)", true)
                            actionId("review_approve")
                            value(buttonValue)
                            style("primary")
                        }
                        // the automatic denial does not cancel the request in slack (the user can still withdraw it or
                        // request a manual review), so the team needs a way to deny it for good
                        button {
                            text("Deny", true)
                            actionId("review_deny")
                            value(buttonValue)
                            style("danger")
                        }
                        button {
                            text("Restrict", true)
                            actionId("review_restrict")
                            value(buttonValue)
                            style("danger")
                        }
                    }
                    else -> {
                        button {
                            text("Approve", true)
                            actionId("review_approve")
                            value(buttonValue)
                            style("primary")
                        }
                        button {
                            text("Deny", true)
                            actionId("review_deny")
                            value(buttonValue)
                            style("danger")
                        }
                        button {
                            text("Restrict", true)
                            actionId("review_restrict")
                            value(buttonValue)
                            style("danger")
                        }
                    }
                }
            }
        } ?: return null

        // the anchor message must stay below the new review message (also without the message events)
        ReviewAnchorManager.channelMessagePosted()

        SlackManager.sendMessage(Config.SLACK_CHANNEL_REVIEW, messageTs) {
            richText {
                val userMessageWithNewLines = request.message?.contains('\n') == true
                richTextSection {
                    elements {
                        text("Request ID: ", style = TextStyle(bold = true))
                        text(request.id, style = TextStyle(code = true))
                        text("\n")
                        text("User: ", style = TextStyle(bold = true))
                        user(request.user.id)
                        text(" (Verified: ")
                        val verificationColor = if (isUserVerified) TagColor.GREEN else TagColor.RED
                        if (altOwner == null) {
                            tag("$isUserVerified", verificationColor)
                        } else {
                            tag("alt account", verificationColor) // isVerified should be green if we get here, but just in case
                            text(" of ")
                            user(altOwner)
                        }
                        text(", Collaborator: ")
                        tag(
                            "${request.isUserAppCollaborator}",
                            if (request.isUserAppCollaborator) TagColor.GREEN else TagColor.RED
                        )
                        text(")\n")
                        if (request.team != null) {
                            text("Team: ", style = TextStyle(bold = true))
                            text(request.team.id, style = TextStyle(code = true))
                            text(" (")
                            text(request.team.name)
                            text(")\n")
                        }
                        if (request.enterprise != null) {
                            text("Enterprise: ", style = TextStyle(bold = true))
                            text(request.enterprise.id, style = TextStyle(code = true))
                            text(" (")
                            text(request.enterprise.name)
                            text(")\n")
                        }
                        if (!request.message.isNullOrEmpty()) {
                            text("User Message: ", style = TextStyle(bold = true))
                            if (!userMessageWithNewLines) {
                                text(request.message + "\n")
                            }
                        }
                        if (!userMessageWithNewLines) {
                            text("\nApp Details ", style = TextStyle(bold = true))
                            link(MARKETPLACE_URL + request.app.id, text = "(marketplace)")
                            text(": ", style = TextStyle(bold = true))
                        }
                    }
                }
                if (userMessageWithNewLines) {
                    richTextQuote {
                        text(request.message)
                    }
                    richTextSection {
                        text("App Details", style = TextStyle(bold = true))
                        text(" (")
                        link(MARKETPLACE_URL + request.app.id, text = "marketplace")
                        text(")")
                        text(": ", style = TextStyle(bold = true))
                    }
                }
                richTextList {
                    style(ListStyle.BULLET)
                    elements {
                        richTextSection {
                            text("ID: ", style = TextStyle(bold = true))
                            text(request.app.id, style = TextStyle(code = true))
                        }
                        richTextSection {
                            text("Name: ", style = TextStyle(bold = true))
                            text(request.app.name)
                        }
                        richTextSection {
                            text("Developer Type: ", style = TextStyle(bold = true))
                            val developerType = request.app.developerType
                            val color = when (developerType.lowercase()) {
                                "slack" -> TagColor.GREEN
                                "internal" -> TagColor.BLUE
                                "third_party" -> TagColor.RED
                                else -> TagColor.BROWN
                            }
                            tag(developerType, color)
                        }
                        if (request.app.description.isNotBlank()) richTextSection {
                            text("Description: ", style = TextStyle(bold = true))
                            text(request.app.description)
                        }
                        if (managerApp != null) richTextSection {
                            text("Managed by: ", style = TextStyle(bold = true))
                            managerAppText(managerApp)
                            text(" - the app was created through it, whoever controls it can change this app")
                        }
                        if (decisionContext.appInfo != null) {
                            richTextSection {
                                text("Installed: ", style = TextStyle(bold = true))
                                tag(
                                    decisionContext.appInfo.isInstalled.toString(),
                                    color = if (decisionContext.appInfo.isInstalled) TagColor.GREEN else TagColor.RED
                                )
                            }
                            val authorizationsCount = decisionContext.appInfo.authorizationsCount
                            if (authorizationsCount.isSomething()) richTextSection {
                                text("Authorized by: ", style = TextStyle(bold = true))
                                text(authorizationsCount.toString())
                            }
                            val publicChannelCount = decisionContext.appInfo.publicChannelCount
                            val otherChannelCount = decisionContext.appInfo.otherChannelCount
                            val allChannelsCount = decisionContext.appInfo.allChannelCount
                            if (publicChannelCount.isSomething() || otherChannelCount.isSomething() || allChannelsCount.isSomething()) {
                                richTextSection {
                                    text("Channels: ", style = TextStyle(bold = true))
                                    if (publicChannelCount.isSomething()) text("$publicChannelCount public")
                                    if (otherChannelCount.isSomething()) {
                                        if (publicChannelCount.isSomething()) text(", ")
                                        text("$otherChannelCount other")
                                    }
                                    if (allChannelsCount.isSomething()) {
                                        if (publicChannelCount.isSomething() || otherChannelCount.isSomething()) text(", ")
                                        text("$allChannelsCount hidden")
                                    }
                                }
                            }
                        }
                    }
                }
                richTextSection {
                    text("\nRequested Scopes:", style = TextStyle(bold = true))
                    if (request.scopes.isEmpty()) {
                        text(" None")
                    }
                }
                if (request.scopes.isNotEmpty()) {
                    richTextList {
                        style(ListStyle.BULLET)
                        elements {
                            val hadPreviousFinalResolutions = decisionContext.previousRequests.any { it.status.final }
                            for ((name, _, _, tokenType, isOptional) in request.scopes.sortedBy { it.name }) {
                                richTextSection {
                                    text(
                                        text = name,
                                        style = TextStyle(
                                            code = true,
                                            // scopes only decided by a catch-all rule are not highlighted
                                            bold = decision.shownRestrictedScopes.contains(name.trim())
                                        )
                                    )
                                    text(" - $tokenType")
                                    val attributes = mutableListOf<Pair<String, TagColor>>()

                                    if (isOptional) attributes.add("optional" to TagColor.BROWN)
                                    if (decision.optionalReviewScopes.any { it.name == name && it.tokenType == tokenType }) {
                                        attributes.add("skippable" to TagColor.YELLOW)
                                    }
                                    if (hadPreviousFinalResolutions) {
                                        val previousResolution = decisionContext.previousRequests.findLast {
                                            it.status.final && it.scopes.any { s -> name == s.name && tokenType == s.tokenType }
                                        }?.status
                                        val statusTag = when (previousResolution) {
                                            RequestStatus.APPROVED -> "approved" to TagColor.GREEN
                                            RequestStatus.DENIED -> "denied" to TagColor.RED
                                            else -> "new" to TagColor.PURPLE
                                        }
                                        attributes.add(statusTag)
                                    }
                                    // we are not using scope.isSensitive, because it set from Slack and has nothing to do with our rules
//                                    if (scope.isSensitive) attributes.add("sensitive" to TagColor.ORANGE)

                                    for ((first, second) in attributes) {
                                        text(" ")
                                        tag("($first)", second)
                                    }
                                }
                            }
                        }
                    }
                }
                richTextSection {
                    text("\nSlash Commands:", style = TextStyle(bold = true))
                    if (decisionContext.commands.isEmpty()) {
                        text(" None")
                    }
                }
                if (decisionContext.commands.isNotEmpty()) {
                    richTextList {
                        style(ListStyle.BULLET)
                        elements {
                            for ((name, description) in decisionContext.commands) {
                                richTextSection {
                                    text(name, style = TextStyle(code = true))
                                    val owner = decision.relevantCommands[name]
                                    if (!owner.isNullOrEmpty()) {
                                        text(" (Owned by ")
                                        text(owner, style = TextStyle(code = true))
                                        text(")")
                                    }
                                    if (description.isNotEmpty()) {
                                        text("\n$description")
                                    }
                                }
                            }
                        }
                    }
                }
                richTextSection {
                    text("\nUnfurl Domains:", style = TextStyle(bold = true))
                    if (decisionContext.unfurlDomains.isEmpty()) {
                        text(" None")
                    }
                }
                if (decisionContext.unfurlDomains.isNotEmpty()) {
                    richTextList {
                        style(ListStyle.BULLET)
                        elements {
                            for (domain in decisionContext.unfurlDomains) {
                                richTextSection {
                                    text(domain, style = TextStyle(code = true))
                                    if (Constants.DANGEROUS_DOMAINS.any { domain.endsWith(it) }) {
                                        text(" ")
                                        tag("(dangerous)", color = TagColor.RED)
                                    }
                                }
                            }
                        }
                    }
                }
                richTextSection {
                    text("\nInitial Evaluation:", style = TextStyle(bold = true))
                }
                richTextList {
                    style(ListStyle.BULLET)
                    elements {
                        richTextSection {
                            text("Status: ", style = TextStyle(bold = true))
                            val color = when (decision.status) {
                                RequestStatus.PENDING_REVIEW -> TagColor.YELLOW
                                RequestStatus.APPROVED -> TagColor.GREEN
                                RequestStatus.DENIED -> TagColor.RED
                                RequestStatus.WITHDRAWN -> TagColor.BROWN // should be impossible, but who knows
                            }
                            tag(decision.status.name, color = color)
                        }
                        richTextSection {
                            text("Reason: ", style = TextStyle(bold = true))
                            text(decision.reason.name)
                        }
                        if (decision.explanation.isNotBlank()) {
                            richTextSection {
                                text("Explanation: ", style = TextStyle(bold = true))
                                text(decision.explanation)
                            }
                        }
                        if (decision.shownRestrictedScopes.isNotEmpty()) {
                            richTextSection {
                                text("Restricted scopes: ", style = TextStyle(bold = true))
                                for ([index, scope] in decision.shownRestrictedScopes.withIndex()) {
                                    if (index != 0) text(", ")
                                    text(scope, style = TextStyle(code = true))
                                }
                            }
                        }
                        if (decision.optionalReviewScopes.isNotEmpty()) {
                            richTextSection {
                                text("Only optional scopes need a review: ", style = TextStyle(bold = true))
                                text("the requester can continue without ")
                                for ([index, scope] in decision.optionalReviewScopes.withIndex()) {
                                    if (index != 0) text(", ")
                                    text(scope.name, style = TextStyle(code = true))
                                    text(" (${scope.tokenType})")
                                }
                                text(", the rest would be approved automatically.")
                            }
                        }
                    }
                }
            }
        }

        return messageTs
    }

    suspend fun updateReviewMessage(
        record: InstallRequestRecord,
        status: RequestStatus,
        resolution: RequestDecision?,
        reason: RequestDecisionReason?,
        resolvedBy: String?,
        resolutionMessage: String?,
        restrictionType: AppRestrictionType? = null,
    ) {
        val reviewTs = record.reviewMessageTs ?: return
        val appUrl = record.appUrl

        SlackManager.updateMessage(record.reviewChannelId ?: Config.SLACK_CHANNEL_REVIEW, reviewTs) {
//            header {
//                text("App Installation Request", true)
//            }
            richText {
                richTextSection {
                    text("App: ", style = TextStyle(bold = true))
                    if (!appUrl.isNullOrBlank()) {
                        link(appUrl, record.appName)
                    } else {
                        text(record.appName)
                    }
                    text("\nUser: ", style = TextStyle(bold = true))
                    user(record.userId)
                    text("\nStatus: ", style = TextStyle(bold = true))
                    if (resolution == RequestDecision.WITHDRAWN && reason == RequestDecisionReason.THIRD_PARTY) {
                        emoji("question")
                        text(" ")
                        tag("Resolved by someone", TagColor.BROWN)
                    } else {
                        emoji(statusEmoji(status))
                        text(" ")
                        tag(statusLabel(status, resolution), statusColor(status, resolution))
                    }
                    if (restrictionType != null) {
                        text("\nRestriction type: ", style = TextStyle(bold = true))
                        text(restrictionType.label)
                    }
                    text("\nReason: ", style = TextStyle(bold = true))
                    addReason(reason, resolutionMessage, resolvedBy)
                    if (status == RequestStatus.APPROVED && record.excludedScopes.isNotEmpty()) {
                        text("\nNot granted: ", style = TextStyle(bold = true))
                        for ([index, scope] in record.excludedScopes.withIndex()) {
                            if (index != 0) text(", ")
                            text(scope.name, style = TextStyle(code = true))
                            text(" (${scope.tokenType})")
                        }
                    }
                }
            }
            actions {
                reviewButtons(
                    record.stateId?.let { "${record.requestId}:$it" } ?: record.requestId,
                    status,
                    resolution,
                    reason
                )
            }
        }
    }

    suspend fun postReviewThreadUpdate(
        reviewChannelId: String?,
        reviewMessageTs: String,
        actorId: String?,
        actionText: String,
        reason: String? = null,
        actorName: String? = null
    ) {
        SlackManager.sendMessage(reviewChannelId ?: Config.SLACK_CHANNEL_REVIEW, reviewMessageTs) {
            richText {
                richTextSection {
                    if (actorId != null) {
                        user(actorId)
                    } else {
                        text(actorName ?: "System", style = TextStyle(bold = true))
                    }
                    if (actionText.isNotEmpty()) {
                        text(" ")
                        text(actionText)
                    }
                    if (!reason.isNullOrBlank()) {
                        text("\nReason / Note: ", style = TextStyle(bold = true))
                        text(reason)
                    }
                }
            }
        }
    }

    suspend fun sendDecisionDm(
        userId: String,
        appName: String,
        requestId: String,
        appId: String,
        status: RequestStatus,
        reason: RequestDecisionReason?,
        relevantScopes: List<String> = emptyList(),
        relevantCommands: Map<String, String> = emptyMap(),
        customMessage: String? = null,
        resolvedBy: String? = null,
        // pending review: optional scopes the requester can continue without
        optionalReviewScopes: Collection<ScopeIdentity> = emptyList(),
        // approved: optional scopes which were not granted
        excludedScopes: Collection<ScopeIdentity> = emptyList()
    ) {
        val appName = if (appId.startsWith('A')) "<$MARKETPLACE_URL$appId|$appName>" else appName
        when (status) {
            RequestStatus.APPROVED -> {
                if (reason != RequestDecisionReason.SLACK_AUTOMATION) {
                    val by = if (resolvedBy != null) "approved by <@$resolvedBy>" else "automatically approved"
                    val excludedInfo = if (excludedScopes.isNotEmpty()) {
                        "\n\n*These optional scopes were not granted:* ${formatScopes(excludedScopes)}"
                    } else ""
                    SlackManager.sendDm(userId) {
                        section {
                            markdownText(":white_check_mark: Your installation request for *$appName* has been $by!\n\nThe app is now approved and ready to be installed.$excludedInfo")
                        }
                        if (!customMessage.isNullOrBlank()) {
                            section {
                                markdownText("*Note:* $customMessage")
                            }
                        }
                    }
                }
            }

            RequestStatus.PENDING_REVIEW -> {
                val scopesInfo = if (relevantScopes.isNotEmpty() && reason != RequestDecisionReason.CUSTOM_USER_RULE && reason != RequestDecisionReason.PROTECTED_APPLICATION) {
                    "\n*Restricted scopes requiring review:* `${relevantScopes.joinToString(", ")}`"
                } else ""
                val optionalInfo = if (optionalReviewScopes.isNotEmpty()) {
                    "\n\n:bulb: Only optional scopes need a review (${formatScopes(optionalReviewScopes)}). If you don't need them, you can continue without them and the app is approved right away."
                } else ""
                SlackManager.sendDm(userId) {
                    section {
                        markdownText(":hourglass_flowing_sand: Your installation request for *$appName* has been submitted for manual review by the approval team.$scopesInfo\n\nYou will be notified when a decision is made.$optionalInfo")
                    }
                    actions {
                        if (optionalReviewScopes.isNotEmpty()) {
                            skipOptionalScopesButton(requestId, optionalReviewScopes)
                        }
                        button {
                            text("Withdraw Request", true)
                            actionId("user_withdraw_request")
                            value(requestId)
                            style("danger")
                        }
                    }
                }
            }

            RequestStatus.DENIED -> {
                if (resolvedBy != null) {
                    val msg = if (!customMessage.isNullOrBlank()) "\n*Reason:* $customMessage" else ""
                    SlackManager.sendDm(userId) {
                        section {
                            markdownText(":no_entry_sign: Your installation request for *$appName* was denied by <@$resolvedBy>.$msg")
                        }
                    }
                    return
                }

                when (reason) {
                    RequestDecisionReason.USER_UNVERIFIED -> {
                        val scopesInfo = if (relevantScopes.isNotEmpty()) {
                            "\n*Requested scopes requiring verification:* `${relevantScopes.joinToString(", ")}`"
                        } else ""
                        SlackManager.sendDm(userId) {
                            section {
                                markdownText(":no_entry_sign: Your installation request for *$appName* was declined because your account is not verified.$scopesInfo\n\nTo proceed, please verify your account or request a manual review from the approval team.")
                            }
                            actions {
                                button {
                                    text("Check Verification", true)
                                    actionId("user_check_verification")
                                    value(requestId)
                                    style("primary")
                                }
                                button {
                                    text("Request Manual Review", true)
                                    actionId("user_request_review")
                                    value(requestId)
                                }
                                button {
                                    text("Withdraw Request", true)
                                    actionId("user_withdraw_request")
                                    value(requestId)
                                    style("danger")
                                }
                            }
                        }
                    }

                    RequestDecisionReason.RESTRICTED_SCOPE -> {
                        val scopesInfo = if (relevantScopes.isNotEmpty()) {
                            "\n*Restricted scopes:* `${relevantScopes.joinToString(", ")}`"
                        } else ""
                        SlackManager.sendDm(userId) {
                            section {
                                markdownText(
                                    ":no_entry_sign: Your installation request for *$appName* was declined because it requests restricted scopes that cannot be automatically approved.$scopesInfo\n\nWithdraw your request to remove them or if you really need these scopes for your workflow, you can request a manual review."
                                )
                            }
                            actions {
                                button {
                                    text("Request Manual Review", true)
                                    actionId("user_request_review")
                                    value(requestId)
                                    style("primary")
                                }
                                button {
                                    text("Withdraw Request", true)
                                    actionId("user_withdraw_request")
                                    value(requestId)
                                    style("danger")
                                }
                            }
                        }
                    }

                    RequestDecisionReason.ENTERPRISE_INSTALL -> {
                        SlackManager.sendDm(userId) {
                            section {
                                markdownText(":no_entry_sign: Your installation request for *$appName* was declined because you tried to install it org wide. We typically don't allow this. If you really need to install it org wide, you can request a manual review. If you don't, withdraw your request and disabled org-wide installation")
                            }
                            actions {
                                button {
                                    text("Request Manual Review", true)
                                    actionId("user_request_review")
                                    value(requestId)
                                    style("primary")
                                }
                                button {
                                    text("Withdraw Request", true)
                                    actionId("user_withdraw_request")
                                    value(requestId)
                                    style("danger")
                                }
                            }
                        }
                    }

                    RequestDecisionReason.PREVIOUSLY_DENIED -> {
                        SlackManager.sendDm(userId) {
                            section {
                                markdownText(":no_entry_sign: Your installation request for *$appName* was automatically declined because an identical request with the same scopes was previously declined.")
                            }
                            actions {
                                button {
                                    text("Request Manual Review", true)
                                    actionId("user_request_review")
                                    value(requestId)
                                    style("primary")
                                }
                                button {
                                    text("Withdraw Request", true)
                                    actionId("user_withdraw_request")
                                    value(requestId)
                                    style("danger")
                                }
                            }
                        }
                    }

                    RequestDecisionReason.RESTRICTED_APPLICATION -> {
                        SlackManager.sendDm(userId) {
                            section {
                                markdownText(":lock: Your installation request for *$appName* was declined because this application has been restricted by administrators from installation.")
                            }
                        }
                    }

                    RequestDecisionReason.SLACK_AUTOMATION -> {
                        // don't send a message, slack automation already notified the user
                    }

                    RequestDecisionReason.COMMAND_ALREADY_IN_USE -> {
                        val commandInfo = if (relevantCommands.isNotEmpty()) {
                            "\n*Command in use:*\n${relevantCommands.entries.joinToString("\n") { "$BULLET `${it.key}` (${it.value})" }}"
                        } else ""
                        val count = when (relevantCommands.size) {
                            0 -> "at least one"
                            1 -> "one"
                            2 -> "two"
                            else -> relevantCommands.size.toString()
                        }
                        val s = if (relevantCommands.size > 1) "s" else ""
                        val are = if (relevantCommands.size > 1) "are" else "is"
                        val apps = if (relevantCommands.values.toSet().size > 1) "apps" else "app"
                        SlackManager.sendDm(userId) {
                            section {
                                markdownText(":no_entry_sign: Your installation request for *$appName* was declined because $count command$s $are already in use by another $apps.\n\n$commandInfo\nWithdraw your request to change the command$s (maybe add a prefix) or request a manual review.")
                            }
                            actions {
                                button {
                                    text("Request Manual Review", true)
                                    actionId("user_request_review")
                                    value(requestId)
                                    style("primary")
                                }
                                button {
                                    text("Withdraw Request", true)
                                    actionId("user_withdraw_request")
                                    value(requestId)
                                    style("danger")
                                }
                            }
                        }
                    }

                    else -> {
                        SlackManager.sendDm(userId) {
                            section {
                                markdownText(":no_entry_sign: Your installation request for *$appName* was declined.")
                            }
                        }
                    }
                }
            }

            RequestStatus.WITHDRAWN -> {
                SlackManager.sendDm(userId) {
                    section {
                        markdownText(":outbox_tray: Your installation request for *$appName* has been withdrawn.")
                    }
                }
            }
        }
    }


    suspend fun sendNotAbleToWithdrawDm(
        userId: String,
        appName: String,
        status: RequestStatus,
    ) {
        require(status != RequestStatus.PENDING_REVIEW) { "Cannot send not able to withdraw DM for pending review" }
        SlackManager.sendDm(userId) {
            section {
                when (status) {
                    RequestStatus.APPROVED -> markdownText(":warning: Could not withdraw your installation request for *$appName* because it has already been approved.")
                    RequestStatus.DENIED -> markdownText(":warning: Could not withdraw your installation request for *$appName* because it has already been denied.")
                    RequestStatus.WITHDRAWN -> markdownText(":warning: Your installation request for *$appName* has already been withdrawn.")
                }
            }
        }
    }

    suspend fun sendNotAbleToRequestReviewDm(
        userId: String,
        appName: String,
        status: RequestStatus
    ) {
        SlackManager.sendDm(userId) {
            section {
                when (status) {
                    RequestStatus.WITHDRAWN -> markdownText(":warning: Your installation request for *$appName* has already been withdrawn.")
                    RequestStatus.PENDING_REVIEW -> markdownText(":warning: Your installation request for *$appName* is already pending review.")
                    RequestStatus.APPROVED -> markdownText(":warning: Your installation request for *$appName* has already been approved.")
                    RequestStatus.DENIED -> markdownText(":warning: Your installation request for *$appName* has already been denied.")
                }
            }
        }
    }

    suspend fun sendUndoDm(
        userId: String,
        appName: String,
        adminId: String
    ) {
        SlackManager.sendDm(userId) {
            section {
                markdownText(":leftwards_arrow_with_hook: The previous resolution for your installation request for *$appName* was undone by <@$adminId>.\n\nIf you still need this application, please submit a new installation request in Slack.")
            }
        }
    }

    suspend fun logInitialTransparencyEvent(
        request: AppRequested,
        decision: DecisionResult
    ) {
        val user = "<@${request.user.id}>"
        val app = if (request.app.id.startsWith('A'))
            "<$MARKETPLACE_URL${request.app.id}|${request.app.name}>"
        else "`${request.app.name}`"

        val eventText = when (decision.status) {
            RequestStatus.APPROVED -> {
                if (decision.reason == RequestDecisionReason.SLACK_AUTOMATION) {
                    ":slackbot: $user requested $app and slack automation approved it."
                } else {
                    ":white_check_mark: $user requested $app, and the request was automatically approved."
                }
            }

            RequestStatus.PENDING_REVIEW -> {
                if (decision.reason == RequestDecisionReason.PROTECTED_APPLICATION) {
                    ":shield: $user requested $app (submitted for manual review, because the app is protected and only admins can approve it)."
                } else if (decision.reason == RequestDecisionReason.CUSTOM_USER_RULE) {
                    ":hourglass_flowing_sand: $user requested $app (submitted for manual review)."
                } else {
                    val scopes = if (decision.shownRestrictedScopes.isNotEmpty()) {
                        ": `${decision.shownRestrictedScopes.joinToString(", ")}`"
                    } else ""
                    ":hourglass_flowing_sand: $user requested $app (submitted for manual review because it requests restricted scopes$scopes)."
                }
            }

            RequestStatus.DENIED -> {
                when (decision.reason) {
                    RequestDecisionReason.USER_UNVERIFIED -> {
                        ":no_entry_sign: $user requested $app, but the request was automatically denied because the user is not verified."
                    }

                    RequestDecisionReason.RESTRICTED_SCOPE -> {
                        val scopes = if (decision.shownRestrictedScopes.isNotEmpty()) {
                            ": `${decision.shownRestrictedScopes.joinToString(", ")}`"
                        } else ""
                        ":no_entry_sign: $user requested $app, but the request was automatically denied because it requests restricted scopes$scopes."
                    }

                    RequestDecisionReason.ENTERPRISE_INSTALL -> {
                        ":no_entry_sign: $user requested $app, but the request was automatically denied because org-wide installations are not allowed."
                    }

                    RequestDecisionReason.PREVIOUSLY_DENIED -> {
                        ":no_entry_sign: $user requested $app, but the request was automatically denied because an identical request was previously denied."
                    }

                    RequestDecisionReason.RESTRICTED_APPLICATION -> {
                        ":lock: $user requested $app, but the request was automatically denied because the application is restricted."
                    }

                    RequestDecisionReason.COMMAND_ALREADY_IN_USE -> {
                        ":no_entry_sign: $user requested $app, but the request was automatically denied because one command is already in use by another app."
                    }

                    RequestDecisionReason.SLACK_AUTOMATION -> {
                        val status = request.resolution?.status?.lowercase()
                            ?.let { status -> SlackResolution.entries.find { it.value == status } }
                        ":no_entry_sign: $user requested $app" + if (status != SlackResolution.CANCELLED) {
                            ", but slack automation denied it."
                        } else {
                            ", but slack automation cancelled it."
                        }
                    }

                    else -> {
                        ":no_entry_sign: $user requested $app, but the request was automatically denied."
                    }
                }
            }

            RequestStatus.WITHDRAWN -> {
                ":outbox_tray: $app request was withdrawn by $user."
            }
        }
        SlackManager.sendTextMessage(Config.SLACK_CHANNEL_LOG, eventText)
    }

    suspend fun openUnauthorizedMessage(triggerId: String) {
        val view = buildInfoModal(
            "Unauthorized",
            ":no_entry_sign: Sorry, you are not authorized to perform this action."
        )
        SlackManager.openView(triggerId, view)
    }

    suspend fun openStateMismatchMessage(triggerId: String) {
        val view = buildInfoModal(
            "State Mismatch",
            ":no_entry_sign: Sorry, there's a conflict\n\nThe request may have been updated by another user. Please refresh and try again.\n(If the error persists, please contact the administrator)"
        )
        SlackManager.openView(triggerId, view)
    }

    suspend fun sendStateMismatch(channel: String, threadId: String?, userId: String) {
        SlackManager.sendEphemeral(
            channel = channel,
            threadTs = threadId,
            userId = userId,
        ) {
            section {
                markdownText(":no_entry_sign: Sorry, state mismatch. Please try again. If this error persists, please contact the administrator.")
            }
        }
    }

    suspend fun sendUnauthorizedMessage(responseUrl: Url) {
        SlackManager.sendEphemeral(
            responseUrl = responseUrl,
        ) {
            section {
                markdownText(":no_entry_sign: Sorry, you are not authorized to perform this action.")
            }
        }
    }

    suspend fun sendHelpMessage(responseUrl: Url) {
        SlackManager.sendEphemeral(responseUrl = responseUrl) {
            richText {
                richTextSection {
                    text("Usage info for ")
                    text(Config.SLACK_SLASH_COMMAND, style = TextStyle(code = true))
                    text(":\n")
                }

                richTextList {
                    style(ListStyle.BULLET)
                    richTextSection {
                        text("info <app>", style = TextStyle(code = true))
                        text(": Shows everything about an app (team members can use this too). ")
                        text("<app>", style = TextStyle(code = true))
                        text(" can be a bot mention, an app/bot/user/request id, a marketplace link or the app name")
                    }
                }
                richTextList {
                    style(ListStyle.BULLET)
                    richTextSection {
                        text("command </command>", style = TextStyle(code = true))
                        text(": Shows which app receives a slash command now, and every app which registered it before (team members can use this too)")
                    }
                }
                richTextList {
                    style(ListStyle.BULLET)
                    richTextSection {
                        text("team", style = TextStyle(code = true))
                        text(": Shows all team members")
                    }
                }
                richTextList {
                    style(ListStyle.BULLET)
                    indent(1)
                    richTextSection {
                        text("add <user>", style = TextStyle(code = true))
                        text(": Adds a user to the team")
                    }
                    richTextSection {
                        text("remove <user>", style = TextStyle(code = true))
                        text(": Removes a user from the team")
                    }
                }

                richTextList {
                    style(ListStyle.BULLET)
                    richTextSection {
                        text("scopes", style = TextStyle(code = true))
                        text(": Lists the current restricted/allowed scopes")
                    }
                }
                richTextList {
                    style(ListStyle.BULLET)
                    indent(1)
                    richTextSection {
                        text("allow <scope> [type]", style = TextStyle(code = true))
                        text(": Allows a scope")
                    }
                    richTextSection {
                        text("restrict <scope> [type] [review]", style = TextStyle(code = true))
                        text(": Restricts a scope")
                    }
                    richTextSection {
                        text("reset <scope> [type]", style = TextStyle(code = true))
                        text(": Resets the config for a scope")
                    }
                    richTextSection {
                        text("allow-unverified <scope> [type]", style = TextStyle(code = true))
                        text(": Allows a scope for unverified users")
                    }
                    richTextSection {
                        text("While you can still use this command for managing scopes, it is recommended to use the modal in the app home instead")
                    }
                }

                richTextList {
                    style(ListStyle.BULLET)
                    richTextSection {
                        text("settings", style = TextStyle(code = true))
                        text(": Shows all settings with their current value and what they do")
                    }
                }
                richTextList {
                    style(ListStyle.BULLET)
                    indent(1)
                    richTextSection {
                        text("set <name> <value>", style = TextStyle(code = true))
                        text(": Sets a setting (")
                        text("true", style = TextStyle(code = true))
                        text("/")
                        text("false", style = TextStyle(code = true))
                        text(", or a ")
                        text("#channel", style = TextStyle(code = true))
                        text(")")
                    }
                    richTextSection {
                        text("reset <name>", style = TextStyle(code = true))
                        text(": Resets a setting to its default (")
                        text("remove", style = TextStyle(code = true))
                        text(" works too)")
                    }
                    richTextSection {
                        text("get <name>", style = TextStyle(code = true))
                        text(": Shows the value of a setting")
                    }
                }

                richTextList {
                    style(ListStyle.BULLET)
                    richTextSection {
                        text("threads", style = TextStyle(code = true))
                        text(": Lists the open threads people started in the review channel (shown in the anchor message)")
                    }
                }
                richTextList {
                    style(ListStyle.BULLET)
                    indent(1)
                    richTextSection {
                        text("done <link>", style = TextStyle(code = true))
                        text(": Marks a thread as done (threads are done automatically after 14 days without a reply)")
                    }
                    richTextSection {
                        text("reopen <link>", style = TextStyle(code = true))
                        text(": Opens a done thread again, or starts tracking a thread")
                    }
                }

                richTextList {
                    style(ListStyle.BULLET)
                    richTextSection {
                        text("user <user>", style = TextStyle(code = true))
                        text(": Opens a modal with all apps a user requested, installed or authorized")
                    }
                }

                richTextList {
                    style(ListStyle.BULLET)
                    richTextSection {
                        text("anchor refresh", style = TextStyle(code = true))
                        text(": Posts the anchor message of the review channel again")
                    }
                }

                richTextList {
                    style(ListStyle.BULLET)
                    richTextSection {
                        text("help", style = TextStyle(code = true))
                        text(": Shows this help message")
                    }
                }

                richTextSection {
                    text("\nArgs:")
                }

                richTextList {
                    style(ListStyle.BULLET)
                    richTextSection {
                        text("<scope>", style = TextStyle(code = true))
                        text(": The scope to match")
                    }
                }
                richTextList {
                    style(ListStyle.BULLET)
                    indent(1)
                    richTextSection {
                        text("Can be directly the scope, to only match it")
                    }
                    richTextSection {
                        text("Or use a ", style = TextStyle())
                        text("*", style = TextStyle(code = true))
                        text(" for wildcard matching: ")
                        text("admin.*", style = TextStyle(code = true))
                        text(" (every scope starting with ")
                        text("admin.", style = TextStyle(code = true))
                        text("), ")
                        text("*:read", style = TextStyle(code = true))
                        text(" (every scope ending with ")
                        text(":read", style = TextStyle(code = true))
                        text(")")
                    }
                    richTextSection {
                        text("You could even use regex, start it with ")
                        text("/", style = TextStyle(code = true))
                        text(" and end it with ")
                        text("/", style = TextStyle(code = true))
                    }
                }

                richTextList {
                    style(ListStyle.BULLET)
                    richTextSection {
                        text("[type]", style = TextStyle(code = true))
                        text(": Can be one of the following")
                    }
                }
                richTextList {
                    style(ListStyle.BULLET)
                    indent(1)
                    richTextSection {
                        text("USER", style = TextStyle(code = true))
                        text(": The user scope")
                    }
                    richTextSection {
                        text("BOT", style = TextStyle(code = true))
                        text(": The bot scope")
                    }
                    richTextSection {
                        text("BOTH", style = TextStyle(code = true))
                        text(": Both user and bot scope (default)")
                    }
                }

                richTextList {
                    style(ListStyle.BULLET)
                    richTextSection {
                        text("[review]", style = TextStyle(code = true))
                        text(": bool")
                    }
                }
                richTextList {
                    style(ListStyle.BULLET)
                    indent(1)
                    richTextSection {
                        text("true", style = TextStyle(code = true))
                        text(": App is send to the review team")
                    }
                    richTextSection {
                        text("false", style = TextStyle(code = true))
                        text(": App is directly declined (default)")
                    }
                }
            }
        }
    }

    suspend fun sendUnknownCommandMessage(responseUrl: Url) {
        SlackManager.sendEphemeral(responseUrl = responseUrl) {
            section {
                markdownText(":question: This command is not recognized, please notify an admin. (Maybe wrong command in config)")
            }
        }
    }

    suspend fun sendUnknownArgMessage(responseUrl: Url) {
        SlackManager.sendEphemeral(responseUrl = responseUrl) {
            section {
                markdownText(":question: Unknown argument")
            }
        }
    }

    suspend fun logManualTransparencyEvent(
        appName: String,
        userId: String,
        actorId: String,
        appId: String,
        action: RequestDecision,
        restrictionType: AppRestrictionType? = null,
    ) {
        val app = if (appId.startsWith('A')) "<$MARKETPLACE_URL$appId|$appName>" else "`$appName`"
        val user = "<@$userId>"
        val actor = "<@$actorId>"

        val text = when (action) {
            RequestDecision.APPROVED -> ":white_check_mark: $app requested by $user was approved by $actor."
            RequestDecision.DENIED -> ":no_entry_sign: $app requested by $user was denied by $actor."
            RequestDecision.RESTRICTED -> ":lock: ${(restrictionType ?: AppRestrictionType.PERMANENT).label} applied to $app by $actor."
            RequestDecision.WITHDRAWN -> ":outbox_tray: $app request was withdrawn by $user."
            RequestDecision.UNDONE -> ":leftwards_arrow_with_hook: Resolution for $app requested by $user was undone by $actor."
        }
        SlackManager.sendTextMessage(Config.SLACK_CHANNEL_LOG, text)
    }

    suspend fun logUserActionTransparencyEvent(
        appName: String,
        userId: String,
        action: String,
        appId: String
    ) {
        val app = if (appId.startsWith('A')) "<$MARKETPLACE_URL$appId|$appName>" else "`$appName`"
        val user = "<@$userId>"
        val text = when (action) {
            "REQUEST_REVIEW" -> ":mag: $user requested a manual review for $app."
            "WITHDRAW" -> ":outbox_tray: $app request was withdrawn by $user."
            "SKIP_OPTIONAL_SCOPES" -> ":white_check_mark: $app requested by $user was approved without the optional scopes requiring a review."
            else -> "$user performed $action for $app."
        }
        SlackManager.sendTextMessage(Config.SLACK_CHANNEL_LOG, text)
    }

    suspend fun handleAppHomeOpened(userId: String) {
        logger.info("Received app home opened event of $userId")
        val now = Clock.System.now()
        if (!VerificationManager.isVerifiedCached(userId)) {
            if (appHomeCheckCooldown[userId] == null) {
                appHomeCheckCooldown[userId] = now
                val isVerified = VerificationManager.isVerified(userId, ignoreCache = true)
                if (isVerified) {
                    VerificationManager.handleUserBecameVerified(userId)
                }
            }
        }
        publishAppHome(userId)
    }

    suspend fun setHomeView(userId: String, view: HomeView, updateHome: Boolean = true) {
        // the admin and system tabs are only for admins
        if ((view == HomeView.ADMIN || view == HomeView.SYSTEM) && !SlackInteractionHandler.isAdmin(userId)) return
        homeViews[userId] = view
        if (updateHome) {
            publishAppHome(userId)
        }
    }

    private fun resolveHomeView(userId: String, isAdmin: Boolean, isTeam: Boolean): HomeView {
        val stored = homeViews[userId]
        val allowed = when (stored) {
            HomeView.TEAM -> isTeam
            HomeView.ADMIN, HomeView.SYSTEM -> isAdmin
            HomeView.INFO -> isScopeInfoScreenEnabled()
            HomeView.REQUESTS -> true
            null -> false
        }
        if (stored != null && allowed) return stored
        return if (isTeam) HomeView.TEAM else HomeView.REQUESTS
    }

    suspend fun publishAppHome(userId: String) {
        val isAdmin = SlackInteractionHandler.isAdmin(userId)
        val isTeam = InstallRequestRepository.isTeamMemberAuthorized(userId)

        when (resolveHomeView(userId, isAdmin, isTeam)) {
            HomeView.TEAM -> publishTeamHome(userId, isAdmin, isTeam)
            HomeView.REQUESTS -> publishRequestsHome(userId, isAdmin, isTeam)
            HomeView.ADMIN -> publishAdminHome(userId, isAdmin, isTeam)
            HomeView.INFO -> publishInfoHome(userId, isAdmin, isTeam)
            HomeView.SYSTEM -> publishSystemHome(userId, isAdmin, isTeam)
        }
    }

    private fun LayoutBlockDsl.homeNav(current: HomeView, isAdmin: Boolean, isTeam: Boolean) {
        val tabs = listOfNotNull(
            if (isTeam) HomeTab(HomeView.TEAM, "Review Queue", "home_team") else null,
            HomeTab(HomeView.REQUESTS, "My Requests", "home_requests"),
            if (isAdmin) HomeTab(HomeView.ADMIN, "Admin", "home_admin") else null,
            if (isScopeInfoScreenEnabled()) HomeTab(HomeView.INFO, "Scope Policy", "home_info") else null,
            if (isAdmin) HomeTab(HomeView.SYSTEM, "System", "home_system") else null,
        )
        // Nothing to switch between
        if (tabs.size < 2) return

        actions {
            for ((view, label, actionId) in tabs) {
                button {
                    text(label, true)
                    actionId(actionId)
                    value(view.name.lowercase())
                    if (view == current) style("primary")
                }
            }
        }
    }

    private suspend fun publishTeamHome(userId: String, isAdmin: Boolean, isTeam: Boolean) {
        val pendingRequests = InstallRequestRepository.getPendingRequests(limit = 10)
        val autoDenied = InstallRequestRepository.getAutoDeniedRequests(limit = 10)
        val recentResolved = InstallRequestRepository.getRecentResolvedRequests(limit = 8)

        SlackManager.publishHomeView(userId) {
            homeNav(HomeView.TEAM, isAdmin, isTeam)
            header {
                text("App Approval Dashboard", true)
            }
            richText {
                richTextSection {
                    emoji("wave")
                    text(" Welcome, ")
                    user(userId)
                    text(". You can review and manage app installation requests here")
                }
            }
            actions {
                button {
                    text("Look up an App", true)
                    actionId("home_app_lookup")
                    value("lookup")
                }
            }
            divider()

            header {
                text("Pending Requests (${pendingRequests.size})", true)
            }
            if (pendingRequests.isEmpty()) {
                richText {
                    richTextSection {
                        emoji("tada")
                        text(" No pending installation requests to review!")
                    }
                }
            } else {
                for (req in pendingRequests) reviewEntry(req)
            }

            if (autoDenied.isNotEmpty()) {
                header {
                    text("Automatically Denied (${autoDenied.size})", true)
                }
                richText {
                    richTextSection {
                        text("These requests were denied automatically and need no review. You can still override them.")
                    }
                }
                for (req in autoDenied) reviewEntry(req)
            }

            if (recentResolved.isNotEmpty()) {
                header {
                    text("Recent Decisions", true)
                }
                for (req in recentResolved) reviewEntry(req, false)
            }
        }
    }

    private suspend fun publishRequestsHome(userId: String, isAdmin: Boolean, isTeam: Boolean) {
        val userRequests = InstallRequestRepository.getUserRequests(userId, limit = 20)
        val isVerified = VerificationManager.isVerified(userId)

        SlackManager.publishHomeView(userId) {
            homeNav(HomeView.REQUESTS, isAdmin, isTeam)
            header {
                text("My App Installation Requests", true)
            }
            if (!isVerified) {
                richText {
                    richTextSection {
                        emoji("warning")
                        text(" Your account is not verified. ", style = TextStyle(bold = true))
                        link("https://auth.hackclub.com", "Verify here")
                    }
                }
            }
            divider()

            if (userRequests.isEmpty()) {
                richText {
                    richTextSection {
                        text("You have not requested any apps yet.")
                    }
                }
            } else {
                for (req in userRequests) {
                    val appUrl = req.appUrl

                    richText {
                        richTextSection {
                            text("App: ", style = TextStyle(bold = true))
                            if (appUrl != null) {
                                link(appUrl, text = req.appName)
                            } else {
                                text(req.appName)
                            }
                            text(" (")
                            text(req.appId, style = TextStyle(code = true))
                            text(")\n")
                            text("Status: ", style = TextStyle(bold = true))
                            emoji(statusEmoji(req.status))
                            text(" ")
                            tag(statusLabel(req.status, req.resolution), statusColor(req.status, req.resolution))
                            text("\nDetails: ", style = TextStyle(bold = true))
                            addReason(req.automaticDecisionReason, req.resolutionMessage, req.resolvedBy)
                        }
                    }

                    if (req.status == RequestStatus.APPROVED && req.excludedScopes.isNotEmpty()) {
                        context {
                            markdownText("Not granted: ${formatScopes(req.excludedScopes)}")
                        }
                    }

                    if (req.status == RequestStatus.PENDING_REVIEW || (req.status == RequestStatus.DENIED && req.resolution == null)) {
                        actions {
                            if (req.status == RequestStatus.PENDING_REVIEW && req.resolution == null && req.optionalReviewScopes.isNotEmpty()) {
                                skipOptionalScopesButton(req.requestId, req.optionalReviewScopes)
                            }
                            if (!isVerified) {
                                button {
                                    text("Check Verification", true)
                                    actionId("user_check_verification")
                                    value(req.requestId)
                                    style("primary")
                                }
                            }
                            if (req.status != RequestStatus.PENDING_REVIEW) {
                                button {
                                    text("Request Manual Review", true)
                                    actionId("user_request_review")
                                    value(req.requestId)
                                }
                            }
                            button {
                                text("Withdraw Request", true)
                                actionId("user_withdraw_request")
                                value(req.requestId)
                                style("danger")
                            }
                        }
                    }
                    divider()
                }
            }
        }
    }

    private suspend fun publishInfoHome(userId: String, isAdmin: Boolean, isTeam: Boolean) {
        val isVerified = VerificationManager.isVerified(userId)
        val rules = InstallRequestRepository.getScopeRules()
        val entries = ScopePolicy.resolve(SlackScopeCatalog.all(), rules, isVerified)
        val byOutcome = entries.groupBy { it.outcome }
        val blocked = byOutcome[ScopePolicy.Outcome.BLOCKED].orEmpty()
        val review = byOutcome[ScopePolicy.Outcome.REVIEW].orEmpty()
        val allowed = byOutcome[ScopePolicy.Outcome.ALLOWED].orEmpty()

        SlackManager.publishHomeView(userId) {
            homeNav(HomeView.INFO, isAdmin, isTeam)
            header {
                text("Scope Policy", true)
            }
            section {
                markdownText(
                    "Apps ask for *scopes* (permissions) when you request them. This page shows what happens to each scope:\n" +
                            "$BULLET If an app asks for a *blocked* scope, the request is declined.\n" +
                            "$BULLET Otherwise, if it asks for a scope that *needs review*, the approval team decides by hand.\n" +
                            "$BULLET If all its scopes are *allowed*, the app is approved automatically.\n" +
                            "Questions? Ask in *#fire-dept*."
                )
            }
            context {
                markdownText(
                    if (isVerified) "Your account is *verified*, this is the policy for verified members."
                    else "Your account is *not verified* (<https://auth.hackclub.com|verify here>), this is the policy " +
                            "for unverified members. Verified members can get more scopes without a review."
                )
            }

            policySection(
                emoji = "no_entry_sign",
                title = "Blocked",
                explanation = "Apps that ask for any of these scopes are declined automatically.",
                entries = blocked,
                otherLabel = "Other scopes",
            )
            policySection(
                emoji = "hourglass_flowing_sand",
                title = "Needs review",
                explanation = "Apps that ask for any of these scopes are sent to the approval team. You get a DM once " +
                        "they have decided.",
                entries = review,
                otherLabel = "Other scopes",
            )

            // the allowed list is long, so it is a compact list of names (only rules with a public description are shown)
            divider()
            header {
                text(":white_check_mark: Allowed (${allowed.size})", true)
            }
            context {
                markdownText(
                    "Apps that only ask for allowed scopes are approved automatically. If an app also asks for a " +
                            "blocked scope or one that needs review, the whole request is handled as described above."
                )
            }
            val describedRules = allowed.mapNotNull { it.rule }
                .filter { !it.publicDescription.isNullOrBlank() }
                .distinctBy { it.id }
            val ruleLines = describedRules.map { rule -> policyRuleLine(rule, allowed.filter { it.rule?.id == rule.id }) }
            for (chunk in chunkLines(ruleLines)) {
                section { markdownText(chunk) }
            }
            if (allowed.isEmpty()) {
                section { markdownText("_No scopes._") }
            }
            for (chunk in chunkJoined(allowed.sortedBy { it.scope.name }.map { policyScopeName(it) })) {
                section { markdownText(chunk) }
            }

            divider()
            context {
                val fetched = SlackScopeCatalog.fetchedAt?.let { " (${it.toString().substringBefore('T')})" } ?: ""
                markdownText(
                    "Based on ${SlackScopeCatalog.size} Slack scopes from the ${SlackScopeCatalog.source.label}$fetched. " +
                            "Apps can also be declined for other reasons, e.g. a slash command that is already in use."
                )
            }
        }
    }

    // a section of the Scope Policy tab with all its scopes
    private fun LayoutBlockDsl.policySection(
        emoji: String,
        title: String,
        explanation: String,
        entries: List<ScopePolicy.Entry>,
        otherLabel: String,
    ) {
        divider()
        header {
            text(":$emoji: $title (${entries.size})", true)
        }
        context {
            markdownText(explanation)
        }
        if (entries.isEmpty()) {
            section { markdownText("_No scopes._") }
            return
        }
        for (chunk in chunkLines(policyLines(entries, otherLabel))) {
            section { markdownText(chunk) }
        }
    }

    // the lines of a Scope Policy section: first the scopes of every rule (with its public description), then the
    // scopes without a rule (families like admin.* are collapsed into one line)
    private fun policyLines(entries: List<ScopePolicy.Entry>, otherLabel: String): List<String> {
        val lines = mutableListOf<String>()

        val byRule = entries.filter { it.rule != null }.groupBy { it.rule!!.id }
        val ruleOrder = byRule.values.map { it.first().rule!! }.sortedWith(ScopeRulePrecedenceComparator)
        for (rule in ruleOrder) lines += policyRuleLine(rule, byRule.getValue(rule.id))

        val [unverified, rest] = entries.filter { it.rule == null }.partition { it.needsVerification }

        // a whole family of scopes (e.g. all admin scopes) is shown as one line
        val all = SlackScopeCatalog.all()
        val remaining = rest.toMutableList()
        val families = rest.filter { it.tokenType == null }.groupBy { scopeFamily(it.scope.name) }
        for ((family, members) in families.entries.sortedBy { it.key }) {
            if (members.size < 4) continue
            val familySize = all.count { scopeFamily(it.name) == family }
            if (members.size != familySize) continue
            remaining -= members.toSet()
            val withBase = members.any { it.scope.name == family }
            lines += "$BULLET ${if (withBase) "`$family` and " else ""}all `$family.*` scopes (${members.size})"
        }
        if (remaining.isNotEmpty()) {
            val label = if (lines.isEmpty()) "" else "$otherLabel: "
            lines += "$BULLET $label${policyScopeNames(remaining)}"
        }
        if (unverified.isNotEmpty()) {
            lines += "$BULLET Need a verified account: ${policyScopeNames(unverified)}"
        }
        return lines
    }

    private fun policyRuleLine(rule: ScopeRule, entries: List<ScopePolicy.Entry>): String {
        val scopes = when {
            rule.matcher is ScopeMatcher.DirectScopeMatcher -> policyScopeNames(entries)
            // a prefix speaks for itself, the scopes are not listed if there are too many
            rule.matcher is ScopeMatcher.PrefixScopeMatcher && entries.size > 6 ->
                "`${rule.pattern}` (${entries.size} scopes)"

            else -> "`${rule.pattern}`: ${policyScopeNames(entries)}"
        }
        val description = rule.publicDescription?.takeIf { it.isNotBlank() }
            ?.let { "\n      _${escapeMrkdwn(it.trim().replace('\n', ' ').take(300))}_" } ?: ""
        return "$BULLET $scopes$description"
    }

    private fun policyScopeNames(entries: List<ScopePolicy.Entry>): String =
        entries.sortedBy { it.scope.name }.joinToString(", ") { policyScopeName(it) }

    private fun policyScopeName(entry: ScopePolicy.Entry): String =
        "`${entry.scope.name}`" + (entry.tokenType?.let { " ($it)" } ?: "")

    // admin.apps:read -> admin, links.embed:write -> links, chat:write -> chat
    private fun scopeFamily(name: String): String = name.substringBefore(':').substringBefore('.')

    private fun escapeMrkdwn(text: String): String =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    // joins the items with ", " into texts of at most maxChars characters (for long lists in mrkdwn texts)
    private fun chunkJoined(items: List<String>, maxChars: Int = 2800): List<String> {
        val chunks = mutableListOf<String>()
        val current = StringBuilder()
        for (item in items) {
            val safeItem = item.take(maxChars)
            if (current.isNotEmpty() && current.length + safeItem.length + 2 > maxChars) {
                chunks += current.toString()
                current.clear()
            }
            if (current.isNotEmpty()) current.append(", ")
            current.append(safeItem)
        }
        if (current.isNotEmpty()) chunks += current.toString()
        return chunks
    }

    private fun formatBytes(bytes: Long?): String = when {
        bytes == null || bytes < 0 -> "unknown"
        bytes >= 1024L * 1024 * 1024 -> "%.2f GiB".format(bytes / (1024.0 * 1024 * 1024))
        bytes >= 1024L * 1024 -> "%.1f MiB".format(bytes / (1024.0 * 1024))
        else -> "%.0f KiB".format(bytes / 1024.0)
    }

    private fun formatDuration(duration: kotlin.time.Duration): String {
        val days = duration.inWholeDays
        val hours = duration.inWholeHours % 24
        val minutes = duration.inWholeMinutes % 60
        return when {
            days > 0 -> "${days}d ${hours}h ${minutes}m"
            hours > 0 -> "${hours}h ${minutes}m"
            minutes > 0 -> "${minutes}m ${duration.inWholeSeconds % 60}s"
            else -> "${duration.inWholeSeconds}s"
        }
    }

    private fun percent(part: Double, whole: Double?): String =
        if (whole == null || whole <= 0) "" else " (%.0f%%)".format(part / whole * 100)

    // the System tab, only for admins: memory, cpu, traffic, warnings/errors, database and optional features
    private suspend fun publishSystemHome(userId: String, isAdmin: Boolean, isTeam: Boolean) {
        if (!isAdmin) return publishRequestsHome(userId, false, isTeam)
        val stats = SystemStats.collect()

        fun cores(value: Double) = "%.1f%% of a core".format(value * 100) + percent(value, stats.cpuLimitCores).replace("%)", "% of the limit)")

        val memoryLines = buildList {
            add("*Heap:* ${formatBytes(stats.heapUsed)} used, ${formatBytes(stats.heapCommitted)} committed, ${formatBytes(stats.heapMax)} max")
            add("*Non-heap (metaspace, code, ...):* ${formatBytes(stats.nonHeapUsed)}")
            stats.processRss?.let { add("*Process (RSS):* ${formatBytes(it)}") }
            if (stats.containerMemoryUsed != null) {
                val limit = stats.containerMemoryLimit
                add("*Container:* ${formatBytes(stats.containerMemoryUsed)}" +
                        (if (limit != null) " of ${formatBytes(limit)}" + percent(stats.containerMemoryUsed.toDouble(), limit.toDouble()) else " (no limit)"))
            }
        }

        val cpuLines = buildList {
            add("*Limit:* " + (stats.cpuLimitCores?.let { "%.2f cores".format(it) } ?: "none") + ", ${stats.availableProcessors} processors visible to the JVM")
            if (stats.cpuRecentCores != null && stats.cpuRecentWindow != null) {
                add("*Since the last refresh (${formatDuration(stats.cpuRecentWindow)}):* ${cores(stats.cpuRecentCores)}")
            } else {
                add("*Since the last refresh:* refresh the tab to see it")
            }
            add("*Since the start:* ${cores(stats.cpuSinceStartCores)}")
            stats.systemLoad?.let { add("*System load (1m):* %.2f".format(it)) }
            if (stats.throttledPeriods != null && stats.totalPeriods != null) {
                add("*Throttled:* ${stats.throttledPeriods} of ${stats.totalPeriods} periods" +
                        percent(stats.throttledPeriods.toDouble(), stats.totalPeriods.toDouble()) +
                        (stats.throttledTime?.let { ", ${formatDuration(it)} in total" } ?: ""))
            }
            add("*Threads:* ${stats.threads} (peak ${stats.peakThreads}), *GC:* ${stats.gcCount} collections, ${stats.gcTime.inWholeMilliseconds} ms")
        }

        val trafficLines = listOf(
            "*Requests from Slack:* %.2f/s (1m), %.2f/s (15m), ${stats.incomingTotal} since the start".format(stats.incomingPerSecond1m, stats.incomingPerSecond15m),
            "*Outgoing HTTP requests:* %.2f/s (1m), %.2f/s (15m), ${stats.outgoingTotal} since the start (${stats.outgoingFailedTotal} failed)".format(stats.outgoingPerSecond1m, stats.outgoingPerSecond15m),
            "*Slack API errors:* ${stats.slackApiErrorsTotal} since the start (includes expected ones, e.g. missing optional scopes)",
        )

        val databaseLines = buildList {
            add("*Size:* ${formatBytes(stats.databaseSize)}" + (stats.databaseLatency?.let { ", query took ${it.inWholeMilliseconds} ms" } ?: ""))
            if (stats.largestTables.isNotEmpty()) {
                add("*Largest tables:* " + stats.largestTables.joinToString(", ") { [name, size] -> "`$name` ${formatBytes(size)}" })
            }
        }

        val scopes = stats.botScopes
        val featureLines = SlackScopes.OPTIONAL_BOT_SCOPES.map { (scope, usage) ->
            val granted = scopes != null && scope in scopes
            "${if (granted) ":white_check_mark:" else ":heavy_minus_sign:"} `$scope`: $usage"
        } + listOf(
            "${if (SlackClientSession.isValid(ClientSession.ENTERPRISE)) ":white_check_mark:" else ":heavy_minus_sign:"} enterprise client token: app profiles and details, user profiles",
            "${if (SlackClientSession.isValid(ClientSession.WORKSPACE)) ":white_check_mark:" else ":heavy_minus_sign:"} workspace client token: installed apps, commands, command changes, bot lookups",
        )

        SlackManager.publishHomeView(userId) {
            homeNav(HomeView.SYSTEM, isAdmin, isTeam)
            header { text("System", true) }
            context {
                markdownText("Up for ${formatDuration(stats.uptime)} (started <!date^${stats.startedAt.epochSeconds}^{date_short_pretty} {time}|${stats.startedAt}>), ${stats.javaVersion}. Collected <!date^${stats.collectedAt.epochSeconds}^{time_secs}|${stats.collectedAt}>.")
            }
            actions {
                button {
                    text("Refresh", true)
                    actionId("home_system")
                    value("refresh")
                }
            }
            divider()
            header { text("Memory", true) }
            section { markdownText(memoryLines.joinToString("\n")) }
            header { text("CPU", true) }
            section { markdownText(cpuLines.joinToString("\n")) }
            if (stats.jvmFlags.isNotEmpty()) {
                context { markdownText("JVM flags: `${stats.jvmFlags.joinToString(" ").take(2900)}`") }
            }
            header { text("Traffic", true) }
            section { markdownText(trafficLines.joinToString("\n")) }
            header { text("Warnings and errors", true) }
            section {
                markdownText("*Warnings:* ${stats.warnings15m} in the last 15 minutes, ${stats.warningsTotal} since the start\n" +
                        "*Errors:* ${stats.errors15m} in the last 15 minutes, ${stats.errorsTotal} since the start")
            }
            if (stats.recentLogEntries.isNotEmpty()) {
                val lines = stats.recentLogEntries.map { entry ->
                    val emoji = if (entry.level == "ERROR") ":red_circle:" else ":large_yellow_circle:"
                    val message = entry.message.replace("`", "'").replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                    "$emoji <!date^${entry.time.epochSeconds}^{date_short} {time_secs}|${entry.time}> `${entry.logger}` $message"
                }
                for (chunk in chunkLines(lines)) section { markdownText(chunk) }
            }
            header { text("Database", true) }
            section { markdownText(databaseLines.joinToString("\n")) }
            header { text("Optional features", true) }
            section { markdownText(featureLines.joinToString("\n")) }
            context {
                markdownText("Missing scopes can be added in the app settings, they are active after the app was reinstalled (checked every 30 minutes, no restart needed).")
            }
        }
    }

    private suspend fun publishAdminHome(userId: String, isAdmin: Boolean, isTeam: Boolean) {
        val members = InstallRequestRepository.getTeamMembers()
        val protectedApps = InstallRequestRepository.getProtectedApps()
        val rules = InstallRequestRepository.getScopeRules()
        val sortedRules = rules.sortedWith(ScopeRulePrecedenceComparator)
        val userRules = InstallRequestRepository.getCustomUserRules()
        val sortedUserRules = userRules.sortedWith(
            compareBy<CustomUserRule> { it.userId }.then(CustomUserRulePrecedenceComparator)
        )
        val test = scopeTests[userId]

        val enabledCount = rules.count { it.enabled }

        SlackManager.publishHomeView(userId) {
            homeNav(HomeView.ADMIN, isAdmin, isTeam)
            header {
                text("Admin Dashboard", true)
            }
            richText {
                richTextSection {
                    text("Team members (${members.size})\n", style = TextStyle(bold = true))
                    if (members.isEmpty()) {
                        text("No team members yet.", style = TextStyle(italic = true))
                    } else {
                        for ([index, member] in members.withIndex()) {
                            if (index > 0) {
                                text(", ")
                            }
                            user(member)
                        }
                    }
                }
            }
            divider()

            header {
                text("Protected Apps", true)
            }
            context {
                markdownText(
                    "Protected apps can not be uninstalled or restricted by anyone, and only admins can approve them. " +
                            "Use `${Config.SLACK_SLASH_COMMAND} info <app>` to see everything about an app."
                )
            }
            actions {
                button {
                    text("Protect an App", true)
                    actionId("admin_add_protected_app")
                    value("add")
                    style("primary")
                }
            }
            if (protectedApps.isEmpty()) {
                section {
                    markdownText("_No protected apps._")
                }
            } else {
                for (app in protectedApps.take(MAX_ADMIN_PROTECTED_APPS_SHOWN)) {
                    protectedAppEntry(app)
                }
                if (protectedApps.size > MAX_ADMIN_PROTECTED_APPS_SHOWN) {
                    context {
                        markdownText("Showing the first $MAX_ADMIN_PROTECTED_APPS_SHOWN of ${protectedApps.size} protected apps.")
                    }
                }
            }
            divider()

            header {
                text("User Rules", true)
            }
            context {
                markdownText(
                    "${userRules.count { it.enabled }} of ${userRules.size} user rules enabled. User rules only apply to " +
                            "the requests of a specific user and take precedence over the scope rules (and the verification status)."
                )
            }
            actions {
                button {
                    text("Add User Rule", true)
                    actionId("admin_add_user_rule")
                    value("add")
                    style("primary")
                }
            }
            if (userRules.isEmpty()) {
                section {
                    markdownText("*No user rules configured yet.* Use *Add User Rule* to create the first one.")
                }
            } else {
                for (rule in sortedUserRules.take(MAX_ADMIN_USER_RULES_SHOWN)) {
                    adminUserRuleEntry(rule)
                }
                if (sortedUserRules.size > MAX_ADMIN_USER_RULES_SHOWN) {
                    context {
                        markdownText("Showing the first $MAX_ADMIN_USER_RULES_SHOWN of ${sortedUserRules.size} user rules.")
                    }
                }
            }
            divider()

            header {
                text("Scope Rules", true)
            }
            context {
                markdownText(
                    "$enabledCount of ${rules.size} rules enabled. Rules are listed from most to least specific; " +
                            "when several rules match a scope, the first one wins."
                )
            }
            actions {
                button {
                    text("Add Rule", true)
                    actionId("admin_add_scope_rule")
                    value("add")
                    style("primary")
                }
                button {
                    text(if (test == null) "Test a Scope" else "Test Another Scope", true)
                    actionId("admin_test_scope")
                    value("test")
                }
            }

            if (test != null) {
                scopeTestPanel(test, rules)
            }

            if (rules.isEmpty()) {
                section {
                    markdownText("*No scope rules configured yet.* Use *Add Rule* to create the first one.")
                }
            } else {
                for ([index, rule] in sortedRules.take(MAX_ADMIN_RULES_SHOWN).withIndex()) {
                    if (index != 0 || test == null) divider()
                    adminRuleEntry(rule)
                }
                if (sortedRules.size > MAX_ADMIN_RULES_SHOWN) {
                    context {
                        markdownText("Showing the first $MAX_ADMIN_RULES_SHOWN of ${sortedRules.size} rules.")
                    }
                }
            }
        }
    }

    private fun LayoutBlockDsl.adminRuleEntry(rule: ScopeRule) {
        val title =
            "${actionEmoji(rule.action)} *${actionLabel(rule.action)}*  `${rule.pattern}`" + if (rule.enabled) "" else " (_disabled_)"
        val details = "${targetLabel(rule.userTarget)} $BULLET ${typeLabel(rule.scopeType)} $BULLET #${rule.id}"
        val description = rule.description?.takeIf { it.isNotBlank() }?.let { "\n_${it.take(150)}_" } ?: ""
        val publicDescription =
            rule.publicDescription?.takeIf { it.isNotBlank() }?.let { "\nPublic Description: _${it.take(150)}_" } ?: ""
        val warning = patternWarning(rule.pattern, rule.scopeType)

        // sadly we are not able to use richText here (which would be very nice, due the tag element),
        // because the accessory only works in section blocks

        section {
            markdownText("$title\n$details$description$publicDescription$warning")
            accessory {
                overflowMenu {
                    actionId("admin_rule_menu")
                    options {
                        option {
                            plainText("Edit", true)
                            value("edit:${rule.id}")
                        }
                        option {
                            plainText(if (rule.enabled) "Disable" else "Enable", true)
                            value("toggle:${rule.id}")
                        }
                        option {
                            plainText("Delete", true)
                            value("delete:${rule.id}")
                        }
                    }
                }
            }
        }
    }

    private fun LayoutBlockDsl.protectedAppEntry(app: ProtectedApp) {
        val name = app.appName?.let { "<$MARKETPLACE_URL${app.appId}|$it>" } ?: "<$MARKETPLACE_URL${app.appId}|${app.appId}>"
        val reason = app.reason?.takeIf { it.isNotBlank() }?.let { "\n_${it.take(150)}_" } ?: ""
        section {
            markdownText(":shield: *$name* `${app.appId}`\nprotected by <@${app.protectedBy}> $BULLET ${app.protectedAt.toString().substringBefore('T')}$reason")
            accessory {
                overflowMenu {
                    actionId("admin_protected_app_menu")
                    options {
                        option {
                            plainText("Show info", true)
                            value("info:${app.appId}")
                        }
                        option {
                            plainText("Remove protection", true)
                            value("remove:${app.appId}")
                        }
                    }
                }
            }
        }
    }

    private fun LayoutBlockDsl.adminUserRuleEntry(rule: CustomUserRule) {
        val title = "<@${rule.userId}>  ${actionEmoji(rule.action)} *${actionLabel(rule.action)}*  `${rule.pattern}`" +
                if (rule.enabled) "" else " (_disabled_)"
        val details = "${typeLabel(rule.scopeType)} $BULLET #${rule.id}" +
                (rule.updatedBy?.let { " $BULLET last changed by <@$it>" } ?: "")
        val description = rule.description?.takeIf { it.isNotBlank() }?.let { "\n_${it.take(150)}_" } ?: ""
        val warning = patternWarning(rule.pattern, rule.scopeType)

        section {
            markdownText("$title\n$details$description$warning")
            accessory {
                overflowMenu {
                    actionId("admin_user_rule_menu")
                    options {
                        option {
                            plainText("Edit", true)
                            value("edit:${rule.id}")
                        }
                        option {
                            plainText(if (rule.enabled) "Disable" else "Enable", true)
                            value("toggle:${rule.id}")
                        }
                        option {
                            plainText("Delete", true)
                            value("delete:${rule.id}")
                        }
                    }
                }
            }
        }
    }

    // a warning for the admin rule lists if a rule pattern matches no known Slack scope (the rule never applies)
    private fun patternWarning(pattern: String, scopeType: ScopeType): String {
        val problem = SlackScopeCatalog.validatePattern(pattern, scopeType) ?: return ""
        return "\n:warning: ${escapeMrkdwn(problem.message)}"
    }

    private enum class RuleState { APPLIED, OVERRIDDEN, INACTIVE }

    private data class RuleEvaluation(val rule: ScopeRule, val state: RuleState, val note: String)

    private fun evaluateScope(
        rules: List<ScopeRule>,
        scope: String,
        tokenType: String,
        verified: Boolean
    ): Pair<ScopeRule?, List<RuleEvaluation>> {
        val sorted = rules.sortedWith(ScopeRulePrecedenceComparator)
        val matching = sorted.filter { it.matches(scope, tokenType, verified) }
        val winner = matching.firstOrNull()

        val evaluations = sorted.map { rule ->
            when {
                rule === winner -> RuleEvaluation(rule, RuleState.APPLIED, "highest precedence of all matching rules")
                matching.any { it === rule } ->
                    RuleEvaluation(rule, RuleState.OVERRIDDEN, "matches, but rule #${winner?.id} takes precedence")

                else -> RuleEvaluation(rule, RuleState.INACTIVE, inactiveReason(rule, scope, tokenType, verified))
            }
        }
        return winner to evaluations
    }

    private fun inactiveReason(rule: ScopeRule, scope: String, tokenType: String, verified: Boolean): String = when {
        !rule.enabled -> "rule is disabled"
        rule.scopeType == ScopeType.USER && !tokenType.equals(
            "user",
            ignoreCase = true
        ) -> "only applies to user scopes"

        rule.scopeType == ScopeType.BOT && !tokenType.equals("bot", ignoreCase = true) -> "only applies to bot scopes"
        rule.userTarget == RuleUserTarget.VERIFIED && !verified -> "only applies to verified users"
        rule.userTarget == RuleUserTarget.UNVERIFIED && verified -> "only applies to unverified users"
        !rule.matcher.match(scope.trim()) -> "pattern does not match"
        else -> "does not apply"
    }

    private fun RichTextObjectDsl.ruleSummary(rule: ScopeRule) {
        text("#${rule.id} ")
        text(rule.pattern, style = TextStyle(code = true))
        text(" ")
        tag(actionLabel(rule.action), actionColor(rule.action))
        text(" ")
        tag(targetLabel(rule.userTarget), targetColor(rule.userTarget))
        text(" ")
        text(typeLabel(rule.scopeType))
    }
//        "#${rule.id} `${rule.pattern}` $BULLET ${actionLabel(rule.action)} $BULLET ${targetLabel(rule.userTarget)} $BULLET ${
//            typeLabel(
//                rule.scopeType
//            )
//        }"

    private fun LayoutBlockDsl.scopeTestPanel(test: ScopeTestInput, rules: List<ScopeRule>) {
        val [winner, evaluations] = evaluateScope(rules, test.scope, test.tokenType, test.verified)
        val tokenText = if (test.tokenType.equals("user", true)) "user" else "bot"

        divider()
        header {
            text("Scope test")
        }
        richText {
            richTextSection {
                text(test.scope, style = TextStyle(code = true))
                text(" as ")
                text(tokenText, style = TextStyle(bold = true))
                text(" scope, requested by ")
                if (test.verified) {
                    text("a ")
                    text("verified", style = TextStyle(bold = true))
                } else {
                    text("an ")
                    text("unverified", style = TextStyle(bold = true))
                }
                text(" user")
            }
        }
        richText {
            richTextSection {
                text("\n")
                when {
                    winner != null -> when (winner.action) {
                        RuleAction.ALLOW -> {
                            tag("Approved", TagColor.GREEN)
                            text(" The scope is approved automatically.")
                        }

                        RuleAction.REVIEW -> {
                            tag("Manual Review", TagColor.YELLOW)
                            text(" The Request is sent to the approval team.")
                        }

                        RuleAction.BLOCK -> {
                            tag("Blocked", TagColor.RED)
                            text("The request is declined automatically.")
                        }
                    }

                    test.verified -> {
                        tag("Allowed (no rule)", TagColor.GREEN)
                        text(" Verified users may use scopes that no rule matches.")
                    }

                    else -> {
                        tag("Declined (no rule)", TagColor.RED)
                        text(" No rule explicitly allows this scope for unverified users.")
                    }
                }
            }
        }

        val applied = evaluations.firstOrNull { it.state == RuleState.APPLIED }
        if (applied != null) {
            header {
                text("Applied rule")
            }
            richText {
                richTextSection {
                    ruleSummary(applied.rule)
                }
            }
        }

        val overridden = evaluations.filter { it.state == RuleState.OVERRIDDEN }
        if (overridden.isNotEmpty()) {
            header {
                text("Also matching, but overridden (${overridden.size})")
            }
            richText {
                for (rule in overridden) {
                    richTextSection {
                        ruleSummary(rule.rule)
                        text(" (")
                        text(rule.note, style = TextStyle(italic = true))
                        text(")")
                    }
                }
            }
        }

        val inactive = evaluations.filter { it.state == RuleState.INACTIVE }
        if (inactive.isNotEmpty()) {
            header {
                text("Not applicable (${inactive.size})")
            }
            richText {
                for (rule in inactive.take(MAX_TEST_INACTIVE_SHOWN)) {
                    richTextSection {
                        ruleSummary(rule.rule)
                        text(" (")
                        text(rule.note, style = TextStyle(italic = true))
                        text(")")
                    }
                }
                if (inactive.size > MAX_TEST_INACTIVE_SHOWN) {
                    richTextSection {
                        text("\n… and ${inactive.size - MAX_TEST_INACTIVE_SHOWN} more.")
                    }
                }
            }
        }

        context {
            markdownText(
                "This test only evaluates scope rules. User rules, restricted apps, org-wide installs, command conflicts " +
                        "and previously approved or denied requests are checked separately."
            )
        }
        actions {
            button {
                text("Clear Test", true)
                actionId("admin_test_clear")
                value("clear")
            }
        }
        divider()
    }

    suspend fun openScopeTestModal(userId: String, triggerId: String) {
        if (!SlackInteractionHandler.isAdmin(userId)) {
            openUnauthorizedMessage(triggerId)
            return
        }
        val previous = scopeTests[userId]
        val modal = buildScopeTestModal(
            initialScope = previous?.scope,
            initialTokenType = previous?.tokenType ?: "bot",
            initialVerified = previous?.verified ?: true
        )
        SlackManager.openView(triggerId, modal)
    }

    suspend fun submitScopeTest(userId: String, scope: String, tokenType: String, userKind: String) {
        if (!SlackInteractionHandler.isAdmin(userId)) return
        val trimmed = scope.trim()
        if (trimmed.isEmpty()) return
        scopeTests[userId] = ScopeTestInput(
            scope = trimmed,
            tokenType = if (tokenType.equals("USER", ignoreCase = true)) "user" else "bot",
            verified = !userKind.equals("UNVERIFIED", ignoreCase = true)
        )
        homeViews[userId] = HomeView.ADMIN
        publishAppHome(userId)
    }

    fun clearScopeTest(userId: String) {
        scopeTests.remove(userId)
    }

    private fun actionLabel(action: RuleAction): String = when (action) {
        RuleAction.ALLOW -> "Allow"
        RuleAction.REVIEW -> "Review"
        RuleAction.BLOCK -> "Block"
    }

    private fun actionColor(action: RuleAction): TagColor = when (action) {
        RuleAction.ALLOW -> TagColor.GREEN
        RuleAction.REVIEW -> TagColor.YELLOW
        RuleAction.BLOCK -> TagColor.RED
    }

    private fun actionEmoji(action: RuleAction): String = when (action) {
        RuleAction.ALLOW -> ":white_check_mark:"
        RuleAction.REVIEW -> ":hourglass_flowing_sand:"
        RuleAction.BLOCK -> ":no_entry_sign:"
    }

    private fun actionLabel(action: UserRuleAction): String = when (action) {
        UserRuleAction.ALLOW -> "Allow"
        UserRuleAction.SKIP_REVIEW -> "Skip review"
        UserRuleAction.TREAT_AS_VERIFIED -> "Treat as verified"
        UserRuleAction.REVIEW -> "Review"
        UserRuleAction.BLOCK -> "Block"
    }

    private fun actionEmoji(action: UserRuleAction): String = when (action) {
        UserRuleAction.ALLOW -> ":white_check_mark:"
        UserRuleAction.SKIP_REVIEW -> ":fast_forward:"
        UserRuleAction.TREAT_AS_VERIFIED -> ":ballot_box_with_check:"
        UserRuleAction.REVIEW -> ":hourglass_flowing_sand:"
        UserRuleAction.BLOCK -> ":no_entry_sign:"
    }

    private fun targetLabel(target: RuleUserTarget): String = when (target) {
        RuleUserTarget.ALL -> "everyone"
        RuleUserTarget.VERIFIED -> "verified users"
        RuleUserTarget.UNVERIFIED -> "unverified users"
    }

    private fun targetColor(target: RuleUserTarget): TagColor = when (target) {
        RuleUserTarget.ALL -> TagColor.BLUE
        RuleUserTarget.VERIFIED -> TagColor.GREEN
        RuleUserTarget.UNVERIFIED -> TagColor.ORANGE
    }

    private fun typeLabel(type: ScopeType): String = when (type) {
        ScopeType.BOTH -> "bot & user scopes"
        ScopeType.BOT -> "bot scopes"
        ScopeType.USER -> "user scopes"
    }

    private fun chunkLines(lines: List<String>, maxChars: Int = 2800): List<String> {
        val chunks = mutableListOf<String>()
        val current = StringBuilder()
        for (line in lines) {
            val safeLine = line.take(maxChars)
            if (current.isNotEmpty() && current.length + safeLine.length + 1 > maxChars) {
                chunks += current.toString()
                current.clear()
            }
            if (current.isNotEmpty()) current.append('\n')
            current.append(safeLine)
        }
        if (current.isNotEmpty()) chunks += current.toString()
        return chunks
    }

    // `name` (type), ... for mrkdwn texts
    fun formatScopes(scopes: Collection<ScopeIdentity>): String =
        scopes.joinToString(", ") { "`${it.name}` (${it.tokenType})" }

    // the button for the requester to continue without the optional scopes which need a review
    private fun ActionsBlockBuilder.skipOptionalScopesButton(requestId: String, scopes: Collection<ScopeIdentity>) {
        button {
            text("Continue without optional scopes", true)
            actionId("user_skip_optional_scopes")
            value(requestId)
            style("primary")
            confirm {
                title("Skip optional scopes?", true)
                markdownText(
                    ("The app will be approved without these optional scopes: ${formatScopes(scopes)}\n\n" +
                            "Features of the app which need them may not work. You can't add them to this request later.").take(300)
                )
                confirm("Continue", true)
                deny("Cancel", true)
            }
        }
    }

    const val APPROVE_SCOPES_BLOCK_PREFIX = "approve_scopes_"
    const val APPROVE_SCOPES_ACTION_ID = "approve_scopes_input"

    // the value of a scope option in the approve modal, the token type never contains a ':', but the scope name does
    fun scopeOptionValue(scope: ScopeIdentity): String = "${scope.tokenType}:${scope.name}"

    fun parseScopeOptionValue(value: String): ScopeIdentity? {
        val tokenType = value.substringBefore(':', "")
        val name = value.substringAfter(':', "")
        if (tokenType.isEmpty() || name.isEmpty()) return null
        return ScopeIdentity(name = name, tokenType = tokenType)
    }

    // the modal which is always opened when a team member approves a request: it lists the requested scopes and the
    // optional ones can be deselected
    fun buildApproveModal(record: InstallRequestRecord, metadata: String, ownRequest: Boolean): JsonObject {
        val blocks = mutableListOf<JsonObject>()
        fun section(text: String) = JsonObject().apply {
            addProperty("type", "section")
            add("text", JsonObject().apply {
                addProperty("type", "mrkdwn")
                addProperty("text", text)
            })
        }

        val appText = if (record.appId.startsWith('A')) "<$MARKETPLACE_URL${record.appId}|${record.appName}>" else "*${record.appName}*"
        blocks += section("Approve $appText requested by <@${record.userId}>?")
        if (ownRequest) {
            blocks += section(":warning: You requested this app. Are you sure you want to approve your own request?")
        }

        val sorted = record.scopes.sortedWith(compareBy({ it.tokenType.lowercase() }, { it.name.lowercase() }))
        val required = sorted.filter { it !in record.optionalScopes }
        val optional = sorted.filter { it in record.optionalScopes }

        if (sorted.isEmpty()) {
            blocks += section("*Requested scopes:* None")
        }

        if (required.isNotEmpty()) {
            val lines = required.map { "$BULLET `${it.name}` (${it.tokenType})" }
            for ([index, chunk] in chunkLines(lines).withIndex()) {
                blocks += section((if (index == 0) "*Required scopes* (always granted):\n" else "") + chunk)
            }
        }

        if (optional.isNotEmpty()) {
            blocks += JsonObject().apply { addProperty("type", "divider") }
            // checkboxes can have at most 10 options
            for ([index, chunk] in optional.chunked(10).withIndex()) {
                val options = chunk.map { scope ->
                    JsonObject().apply {
                        add("text", JsonObject().apply {
                            addProperty("type", "mrkdwn")
                            val needsReview = if (scope in record.optionalReviewScopes) " :warning:" else ""
                            addProperty("text", "`${scope.name}` (${scope.tokenType})$needsReview")
                        })
                        val description = record.scopeDescriptions[scope]?.trim()
                        if (!description.isNullOrEmpty()) {
                            add("description", plainText(if (description.length > 75) description.take(74) + "…" else description))
                        }
                        addProperty("value", scopeOptionValue(scope))
                    }
                }
                val element = JsonObject().apply {
                    addProperty("type", "checkboxes")
                    addProperty("action_id", APPROVE_SCOPES_ACTION_ID)
                    val array = JsonArray()
                    options.forEach { array.add(it) }
                    add("options", array)
                    // everything is selected by default, so approving without changes grants all requested scopes
                    val initial = JsonArray()
                    options.forEach { initial.add(it.deepCopy()) }
                    add("initial_options", initial)
                }
                blocks += inputBlock(
                    blockId = "$APPROVE_SCOPES_BLOCK_PREFIX$index",
                    label = if (index == 0) "Optional scopes" else "Optional scopes (continued)",
                    element = element,
                    optional = true,
                    hint = if (index == 0) "Deselect the optional scopes which should not be granted." else null
                )
            }
            if (record.optionalReviewScopes.isNotEmpty()) {
                blocks += contextBlock(":warning: These optional scopes are the reason this request needs a review.")
            }
        } else {
            blocks += contextBlock("This app requests no optional scopes.")
        }

        blocks += inputBlock(
            blockId = "reason_block",
            label = "Reason / Notes (Optional)",
            element = textInputElement("reason_input", "Provide an explanation for this decision...", null).apply {
                addProperty("multiline", true)
            },
            optional = true
        )

        return modalBase(
            title = "Approve Request",
            callbackId = "modal_approve_submit",
            metadata = metadata,
            submit = "Approve",
            blocks = blocks
        )
    }

    fun buildInfoModal(title: String, message: String): JsonObject {
        val view = JsonObject()
        view.addProperty("type", "modal")

        val titleObj = JsonObject()
        titleObj.addProperty("type", "plain_text")
        titleObj.addProperty("text", title.take(24))
        titleObj.addProperty("emoji", true)
        view.add("title", titleObj)

        val closeObj = JsonObject()
        closeObj.addProperty("type", "plain_text")
        closeObj.addProperty("text", "OK")
        closeObj.addProperty("emoji", true)
        view.add("close", closeObj)

        val blocks = JsonArray()

        val section = JsonObject()
        section.addProperty("type", "section")

        val text = JsonObject()
        text.addProperty("type", "mrkdwn")
        text.addProperty("text", message)
        section.add("text", text)
        blocks.add(section)

        view.add("blocks", blocks)

        return view
    }

    fun buildAreYouSureModal(
        title: String,
        callbackId: String,
        message: String,
        metadata: String,
        submitButton: String = "I am sure",
        cancelButton: String = "Cancel"
    ): JsonObject {
        val view = JsonObject()
        view.addProperty("type", "modal")
        view.addProperty("callback_id", callbackId)
        view.addProperty("private_metadata", metadata)

        val titleObj = JsonObject()
        titleObj.addProperty("type", "plain_text")
        titleObj.addProperty("text", title.take(24))
        titleObj.addProperty("emoji", true)
        view.add("title", titleObj)

        val submitObj = JsonObject()
        submitObj.addProperty("type", "plain_text")
        submitObj.addProperty("text", submitButton.take(24))
        submitObj.addProperty("emoji", true)
        view.add("submit", submitObj)

        val closeObj = JsonObject()
        closeObj.addProperty("type", "plain_text")
        closeObj.addProperty("text", cancelButton.take(24))
        closeObj.addProperty("emoji", true)
        view.add("close", closeObj)

        val blocks = JsonArray()

        val section = JsonObject()
        section.addProperty("type", "section")

        val text = JsonObject()
        text.addProperty("type", "mrkdwn")
        text.addProperty("text", message)
        section.add("text", text)
        blocks.add(section)

        view.add("blocks", blocks)

        return view
    }

    fun buildReasonModal(
        title: String,
        callbackId: String,
        requestId: String,
        submitLabel: String = "Submit",
        includeRestrictionType: Boolean = false,
    ): JsonObject {
        val view = JsonObject()
        view.addProperty("type", "modal")
        view.addProperty("callback_id", callbackId)
        view.addProperty("private_metadata", requestId)

        val titleObj = JsonObject()
        titleObj.addProperty("type", "plain_text")
        titleObj.addProperty("text", title.take(24))
        titleObj.addProperty("emoji", true)
        view.add("title", titleObj)

        val submitObj = JsonObject()
        submitObj.addProperty("type", "plain_text")
        submitObj.addProperty("text", submitLabel.take(24))
        submitObj.addProperty("emoji", true)
        view.add("submit", submitObj)

        val closeObj = JsonObject()
        closeObj.addProperty("type", "plain_text")
        closeObj.addProperty("text", "Cancel")
        closeObj.addProperty("emoji", true)
        view.add("close", closeObj)

        val blocks = JsonArray()
        val inputBlock = JsonObject()
        inputBlock.addProperty("type", "input")
        inputBlock.addProperty("block_id", "reason_block")
        inputBlock.addProperty("optional", true)

        val labelObj = JsonObject()
        labelObj.addProperty("type", "plain_text")
        labelObj.addProperty("text", "Reason / Notes (Optional)")
        labelObj.addProperty("emoji", true)
        inputBlock.add("label", labelObj)

        val elementObj = JsonObject()
        elementObj.addProperty("type", "plain_text_input")
        elementObj.addProperty("action_id", "reason_input")
        elementObj.addProperty("multiline", true)

        val placeholderObj = JsonObject()
        placeholderObj.addProperty("type", "plain_text")
        placeholderObj.addProperty(
            "text",
            "Provide an explanation for this decision..."
        )
        elementObj.add("placeholder", placeholderObj)

        inputBlock.add("element", elementObj)
        if (includeRestrictionType) blocks.add(RestrictionInput.block())
        blocks.add(inputBlock)
        view.add("blocks", blocks)

        return view
    }

    private fun plainText(text: String): JsonObject = JsonObject().apply {
        addProperty("type", "plain_text")
        addProperty("text", text)
        addProperty("emoji", true)
    }

    private fun optionObject(label: String, value: String): JsonObject = JsonObject().apply {
        add("text", plainText(label))
        addProperty("value", value)
    }

    private fun textInputElement(actionId: String, placeholder: String, initial: String?): JsonObject =
        JsonObject().apply {
            addProperty("type", "plain_text_input")
            addProperty("action_id", actionId)
            add("placeholder", plainText(placeholder))
            if (!initial.isNullOrBlank()) addProperty("initial_value", initial)
        }

    private fun selectElement(actionId: String, options: List<Pair<String, String>>, selected: String): JsonObject =
        JsonObject().apply {
            addProperty("type", "static_select")
            addProperty("action_id", actionId)
            val array = JsonArray()
            for ([label, value] in options) array.add(optionObject(label, value))
            add("options", array)
            (val first, val second) = options.firstOrNull { it.second == selected } ?: options.first()
            add("initial_option", optionObject(first, second))
        }

    private fun inputBlock(
        blockId: String,
        label: String,
        element: JsonObject,
        optional: Boolean = false,
        hint: String? = null
    ): JsonObject = JsonObject().apply {
        addProperty("type", "input")
        addProperty("block_id", blockId)
        if (optional) addProperty("optional", true)
        add("label", plainText(label))
        if (hint != null) add("hint", plainText(hint))
        add("element", element)
    }

    private fun contextBlock(text: String): JsonObject = JsonObject().apply {
        addProperty("type", "context")
        val elements = JsonArray()
        elements.add(JsonObject().apply {
            addProperty("type", "mrkdwn")
            addProperty("text", text)
        })
        add("elements", elements)
    }

    private fun modalBase(
        title: String,
        callbackId: String,
        metadata: String,
        submit: String,
        blocks: List<JsonObject>
    ): JsonObject = JsonObject().apply {
        addProperty("type", "modal")
        addProperty("callback_id", callbackId)
        addProperty("private_metadata", metadata)
        add("title", plainText(title.take(24)))
        add("submit", plainText(submit.take(24)))
        add("close", plainText("Cancel"))
        val array = JsonArray()
        blocks.forEach { array.add(it) }
        add("blocks", array)
    }

    private val actionOptions = listOf(
        "Allow: approve automatically" to RuleAction.ALLOW.name,
        "Review: require manual review" to RuleAction.REVIEW.name,
        "Block: decline automatically" to RuleAction.BLOCK.name,
    )

    private val userRuleActionOptions = listOf(
        "Allow: approve, even blocked scopes" to UserRuleAction.ALLOW.name,
        "Skip review: approve, but keep blocks" to UserRuleAction.SKIP_REVIEW.name,
        "Treat as verified: rules still apply" to UserRuleAction.TREAT_AS_VERIFIED.name,
        "Review: require manual review" to UserRuleAction.REVIEW.name,
        "Block: decline automatically" to UserRuleAction.BLOCK.name,
    )

    private val targetOptions = listOf(
        "Everyone" to RuleUserTarget.ALL.name,
        "Verified users only" to RuleUserTarget.VERIFIED.name,
        "Unverified users only" to RuleUserTarget.UNVERIFIED.name,
    )

    private val scopeTypeOptions = listOf(
        "Bot and user scopes" to ScopeType.BOTH.name,
        "Bot scopes only" to ScopeType.BOT.name,
        "User scopes only" to ScopeType.USER.name,
    )

    fun buildScopeRuleModal(
        title: String,
        callbackId: String,
        rule: ScopeRule? = null
    ): JsonObject {
        val blocks = listOf(
            inputBlock(
                blockId = "pattern_block",
                label = "Scope pattern",
                element = textInputElement(
                    actionId = "pattern_input",
                    placeholder = "e.g. chat:write, admin:*, *, /^users:.*/",
                    initial = rule?.pattern
                ),
                hint = "Exact scope name, a * wildcard, or a regular expression wrapped in slashes. " +
                        "The pattern must match at least one known Slack scope."
            ),
            inputBlock(
                blockId = "action_block",
                label = "What should happen?",
                element = selectElement("action_input", actionOptions, (rule?.action ?: RuleAction.ALLOW).name)
            ),
            inputBlock(
                blockId = "target_block",
                label = "Applies to",
                element = selectElement("target_input", targetOptions, (rule?.userTarget ?: RuleUserTarget.ALL).name)
            ),
            inputBlock(
                blockId = "scope_type_block",
                label = "Scope type",
                element = selectElement("scope_type_input", scopeTypeOptions, (rule?.scopeType ?: ScopeType.BOTH).name)
            ),
            inputBlock(
                blockId = "description_block",
                label = "Note (optional)",
                element = textInputElement(
                    actionId = "description_input",
                    placeholder = "e.g. Security policy for admin scopes",
                    initial = rule?.description
                ),
                optional = true
            ),
            inputBlock(
                blockId = "public_description_block",
                label = "Public Note (optional)",
                element = textInputElement(
                    actionId = "public_description_input",
                    placeholder = "e.g. To avoid scrapping of channels",
                    initial = rule?.publicDescription
                ),
                optional = true
            ),
            contextBlock("If several rules match a scope, the most specific one wins. Use *Test a Scope* on the admin page to check the outcome.")
        )

        return modalBase(
            title = title,
            callbackId = callbackId,
            metadata = rule?.id?.toString() ?: "",
            submit = if (rule == null) "Create Rule" else "Save Changes",
            blocks = blocks
        )
    }

    fun buildUserRuleModal(
        title: String,
        callbackId: String,
        rule: CustomUserRule? = null
    ): JsonObject {
        val blocks = listOf(
            inputBlock(
                blockId = "user_block",
                label = "User",
                element = JsonObject().apply {
                    addProperty("type", "users_select")
                    addProperty("action_id", "user_input")
                    add("placeholder", plainText("Select a user"))
                    if (rule != null) addProperty("initial_user", rule.userId)
                }
            ),
            inputBlock(
                blockId = "pattern_block",
                label = "Scope pattern",
                element = textInputElement(
                    actionId = "pattern_input",
                    placeholder = "e.g. *, chat:write, admin:*, /^users:.*/",
                    initial = rule?.pattern ?: "*"
                ),
                hint = "Use * for all scopes, an exact scope name, a * wildcard, or a regular expression wrapped in slashes."
            ),
            inputBlock(
                blockId = "action_block",
                label = "What should happen?",
                element = selectElement("action_input", userRuleActionOptions, (rule?.action ?: UserRuleAction.REVIEW).name),
                hint = "Skip review: no review and no verification needed, but scopes blocked by a scope rule stay blocked. " +
                        "Treat as verified: the scope rules are evaluated as if the user was verified."
            ),
            inputBlock(
                blockId = "scope_type_block",
                label = "Scope type",
                element = selectElement("scope_type_input", scopeTypeOptions, (rule?.scopeType ?: ScopeType.BOTH).name)
            ),
            inputBlock(
                blockId = "description_block",
                label = "Note (optional)",
                element = textInputElement(
                    actionId = "description_input",
                    placeholder = "e.g. Trusted developer of the platform team",
                    initial = rule?.description
                ),
                optional = true
            ),
            contextBlock(
                "User rules take precedence over the scope rules. If a scope is blocked by a user rule the request is " +
                        "declined, if it requires a review the request is sent to the approval team. " +
                        "*Skip review* lets the user skip the review, but blocked scopes are still declined."
            )
        )

        return modalBase(
            title = title,
            callbackId = callbackId,
            metadata = rule?.id?.toString() ?: "",
            submit = if (rule == null) "Create Rule" else "Save Changes",
            blocks = blocks
        )
    }

    fun buildProtectAppModal(): JsonObject {
        val blocks = listOf(
            inputBlock(
                blockId = "protect_app_block",
                label = "App",
                element = textInputElement(
                    actionId = "protect_app_input",
                    placeholder = "e.g. A0123456789 or @MyApp",
                    initial = null
                ),
                hint = "An app id, bot mention, bot/user id of the bot, request id, marketplace link or app name."
            ),
            inputBlock(
                blockId = "protect_reason_block",
                label = "Reason",
                element = textInputElement(
                    actionId = "protect_reason_input",
                    placeholder = "e.g. Required for the security monitoring",
                    initial = null
                )
            ),
            contextBlock("Protected apps can not be uninstalled or restricted by anyone, and only admins can approve them.")
        )

        return modalBase(
            title = "Protect an App",
            callbackId = "modal_protect_app_submit",
            metadata = "",
            submit = "Protect",
            blocks = blocks
        )
    }

    fun buildScopeTestModal(
        initialScope: String? = null,
        initialTokenType: String = "bot",
        initialVerified: Boolean = true
    ): JsonObject {
        val blocks = listOf(
            inputBlock(
                blockId = "test_scope_block",
                label = "Scope",
                element = textInputElement("test_scope_input", "e.g. chat:write", initialScope)
            ),
            inputBlock(
                blockId = "test_type_block",
                label = "Token type",
                element = selectElement(
                    "test_type_input",
                    listOf("Bot scope" to "BOT", "User scope" to "USER"),
                    if (initialTokenType.equals("user", true)) "USER" else "BOT"
                )
            ),
            inputBlock(
                blockId = "test_user_block",
                label = "Requested by",
                element = selectElement(
                    "test_user_input",
                    listOf("Verified user" to "VERIFIED", "Unverified user" to "UNVERIFIED"),
                    if (initialVerified) "VERIFIED" else "UNVERIFIED"
                )
            ),
            contextBlock("Shows which rule decides the outcome and why every other rule does not apply.")
        )

        return modalBase(
            title = "Test a Scope",
            callbackId = "modal_scope_test_submit",
            metadata = "",
            submit = "Run Test",
            blocks = blocks
        )
    }

    private fun ActionsBlockBuilder.reviewButtons(
        buttonValue: String,
        status: RequestStatus,
        resolution: RequestDecision?,
        reason: RequestDecisionReason?
    ) {
        when {
            status == RequestStatus.DENIED && resolution == null -> {
                button {
                    text("Override (Approve)", true)
                    actionId("review_approve")
                    value(buttonValue)
                    style("primary")
                }
                // automatically denied requests are still pending in slack, so they can be denied for good
                button {
                    text("Deny", true)
                    actionId("review_deny")
                    value(buttonValue)
                    style("danger")
                }
                button {
                    text("Restrict", true)
                    actionId("review_restrict")
                    value(buttonValue)
                    style("danger")
                }
            }

            resolution == RequestDecision.UNDONE || reason == RequestDecisionReason.RESOLUTION_UNDONE -> {
                button {
                    text("Restrict", true)
                    actionId("review_restrict")
                    value(buttonValue)
                    style("danger")
                }
            }

            resolution == RequestDecision.RESTRICTED -> {
                button {
                    text("Undo", true)
                    actionId("review_undo")
                    value(buttonValue)
                    style("primary")
                }
            }

            resolution == RequestDecision.WITHDRAWN -> {
                button {
                    text("Restrict", true)
                    actionId("review_restrict")
                    value(buttonValue)
                    style("danger")
                }
            }

            resolution == RequestDecision.APPROVED ||
                    status == RequestStatus.APPROVED ||
                    resolution == RequestDecision.DENIED -> {
                button {
                    text("Undo", true)
                    actionId("review_undo")
                    value(buttonValue)
                    style("primary")
                }
                button {
                    text("Restrict", true)
                    actionId("review_restrict")
                    value(buttonValue)
                    style("danger")
                }
            }

            else -> {
                button {
                    text("Approve", true)
                    actionId("review_approve")
                    value(buttonValue)
                    style("primary")
                }
                button {
                    text("Deny", true)
                    actionId("review_deny")
                    value(buttonValue)
                    style("danger")
                }
                button {
                    text("Restrict", true)
                    actionId("review_restrict")
                    value(buttonValue)
                    style("danger")
                }
            }
        }
    }

    private fun LayoutBlockDsl.reviewEntry(req: InstallRequestRecord, showButtons: Boolean = true) {
        val appUrl = req.appUrl

        richText {
            richTextSection {
                text("App: ", style = TextStyle(bold = true))
                if (appUrl != null) {
                    link(appUrl, req.appName)
                } else {
                    text(req.appName)
                }
                text(" (")
                text(req.appId, style = TextStyle(code = true))
                text(")\n")
                text("User: ", style = TextStyle(bold = true))
                user(req.userId)
                text("\nStatus: ", style = TextStyle(bold = true))
                emoji(statusEmoji(req.status))
                text(" ")
                tag(statusLabel(req.status, req.resolution), statusColor(req.status, req.resolution))
                if (!req.reviewMessageTs.isNullOrBlank()) {
                    text(" - ")
                    link(
                        "https://slack.com/archives/${req.reviewChannelId ?: Config.SLACK_CHANNEL_REVIEW}" +
                                "/p${req.reviewMessageTs.replace(".", "")}",
                        "View Thread"
                    )
                }
                text("\nReason: ", style = TextStyle(bold = true))
                addReason(req.automaticDecisionReason, req.resolutionMessage, req.resolvedBy)
            }
        }
        if (showButtons) {
            actions {
                reviewButtons(
                    buttonValue = req.stateId?.let { "${req.requestId}:$it" } ?: req.requestId,
                    status = req.status,
                    resolution = req.resolution,
                    reason = null
                )
            }
        }
        divider()
    }

    private fun Int?.isSomething() = this != null && this != 0
}
