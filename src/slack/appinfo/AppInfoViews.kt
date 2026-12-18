package com.fantamomo.slack.approver.slack.appinfo

import com.fantamomo.slack.approver.data.Config
import com.fantamomo.slack.approver.data.Constants
import com.fantamomo.slack.approver.data.Constants.BULLET
import com.fantamomo.slack.approver.data.Constants.MARKETPLACE_URL
import com.fantamomo.slack.approver.data.Settings
import com.fantamomo.slack.approver.data.SharedData
import com.fantamomo.slack.approver.manager.SettingsManager
import com.fantamomo.slack.approver.model.*
import com.fantamomo.slack.approver.slack.RestrictionInput
import com.fantamomo.slack.approver.slack.SlackWorkflowService
import com.fantamomo.slack.approver.utils.blockkit.TagColor
import com.fantamomo.slack.approver.utils.blockkit.TextStyle
import com.fantamomo.slack.approver.utils.blockkit.addMarkdown
import com.fantamomo.slack.approver.utils.blockkit.tag
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.slack.api.model.block.LayoutBlock
import com.slack.api.model.block.element.RichTextSectionElement
import com.slack.api.model.kotlin_extension.block.ActionsBlockBuilder
import com.slack.api.model.kotlin_extension.block.composition.dsl.RichTextObjectDsl
import com.slack.api.model.kotlin_extension.block.dsl.LayoutBlockDsl
import com.slack.api.model.kotlin_extension.block.element.ListStyle
import com.slack.api.model.kotlin_extension.block.element.RichTextSectionElementBuilder
import com.slack.api.model.kotlin_extension.block.withBlocks
import java.time.ZoneOffset
import java.time.Instant as JavaInstant

// who is looking at the modal, decides which buttons are shown
data class AppInfoViewer(val userId: String, val isAdmin: Boolean, val isTeam: Boolean)

// a short message shown at the top of the modal, e.g. the result of an admin action
data class AppInfoNotice(val text: String, val success: Boolean)

// everything a section needs to render itself
class AppInfoContext(
    val details: AppDetails,
    val viewer: AppInfoViewer,
    val notice: AppInfoNotice?,
)

// one part of the app info modal.
// To show more information, implement this interface and add it to AppInfoViews.SECTIONS.
// Long lists should not be rendered inline, add an AppInfoDetail instead and show its button (see detailButtons).
fun interface AppInfoSection {
    fun LayoutBlockDsl.render(ctx: AppInfoContext)
}

// the actions an admin can perform in the info modal
enum class AppAdminAction(val title: String, val submit: String) {
    APPROVE("Approve App", "Approve"),
    RESTRICT("Restrict App", "Restrict"),
    UNINSTALL("Uninstall App", "Uninstall"),
    PROTECT("Protect App", "Protect"),
    UNPROTECT("Unprotect App", "Unprotect"),
    CLEAR_RESOLUTION("Clear Resolution", "Clear"),
}

// one entry of a detail list, rendered as one bullet point
typealias AppInfoEntry = RichTextSectionElementBuilder.() -> Unit

// a list which is too long for the main modal, it is shown in its own (paginated) modal when the button is clicked.
// To add a new list, add an entry here and show its button in a section with detailButtons(...).
enum class AppInfoDetail(val title: String, val buttonLabel: String) {
    CHECKS("Worth a look", "All hints") {
        override fun items(d: AppDetails): List<AppInfoEntry> = AppChecks.of(d).map { check ->
            {
                tag(check.level.label, check.level.color)
                text(" ${check.text}")
            }
        }

        override fun footer(d: AppDetails) = "Hints for the review, none of them changes a decision on its own."
    },
    INSTALLERS("Installed by", "Installed by") {
        override fun items(d: AppDetails): List<AppInfoEntry> = d.marketplace?.authorizations.orEmpty().map { auth ->
            {
                if (isUserId(auth.userId)) user(auth.userId!!)
                else text(cleanLine(auth.userDisplayName) ?: cleanLine(auth.userId) ?: "unknown user")
                plausibleEpochSeconds(auth.date)?.let {
                    text(" on ")
                    date(it)
                }
                cleanText(auth.description, 200)?.let { text("\n$it", style = TextStyle(italic = true)) }
            }
        }
    },
    REQUESTS("Requests", "Requests") {
        override fun items(d: AppDetails): List<AppInfoEntry> = d.requests.map { req ->
            {
                text(req.requestId, style = TextStyle(code = true))
                text(" ")
                statusTag(req)
                text(" by ")
                safeUser(req.userId)
                text(" on ")
                date(req.requestedAt)
                if (req.altOwner != null) {
                    text(" ")
                    tag("alt account", TagColor.BLUE)
                } else if (!req.userVerified) {
                    text(" ")
                    tag("unverified", TagColor.RED)
                }
                if (req.teamId == null && req.enterpriseId != null) {
                    text(" ")
                    tag("org-wide", TagColor.ORANGE)
                }
                if (req.requestId == d.focusRequestId) {
                    text(" ")
                    tag("looked up", TagColor.PURPLE)
                }
                req.managerAppId?.let {
                    text(" ")
                    tag("via ${managerLabel(d, it)}", TagColor.PURPLE)
                }
                cleanLine(req.appName)?.takeIf { !it.equals(d.name, ignoreCase = true) }?.let {
                    text("\nRequested as ")
                    text(it.take(80), style = TextStyle(bold = true))
                }
                req.resolvedBy?.takeIf { isUserId(it) }?.let {
                    text("\nResolved by ")
                    user(it)
                }
                req.reviewMessageTs?.let {
                    text(" - ")
                    link(threadUrl(req.reviewChannelId, it), "View Thread")
                }
                cleanLine(req.message, 150)?.let { text("\n“$it”", style = TextStyle(italic = true)) }
            }
        }

        override fun footer(d: AppDetails): String? =
            if (d.totalRequestCount > d.requests.size) "Only the newest ${d.requests.size} of ${d.totalRequestCount} requests are shown." else null
    },
    HISTORY("History", "History") {
        override fun items(d: AppDetails): List<AppInfoEntry> = d.history.map { entry ->
            {
                date(entry.createdAt.epochSeconds, withTime = true)
                text(" ")
                text(entry.action.lowercase().replace('_', ' '), style = TextStyle(bold = true))
                text(" ")
                tag(entry.status.lowercase().replace('_', ' '), historyColor(entry.status))
                if (isUserId(entry.actorId)) {
                    text(" by ")
                    user(entry.actorId!!)
                } else {
                    text(" by ${entry.actorType.lowercase()}")
                }
                entry.reason?.let { text(" (${it.lowercase().replace('_', ' ').take(60)})") }
                cleanLine(entry.message, 200)?.let { text("\n$it", style = TextStyle(italic = true)) }
            }
        }

        override fun footer(d: AppDetails): String? {
            val id = d.historyRequestId ?: return null
            return "History of the request `$id`, oldest first (at most the newest ${d.history.size.coerceAtLeast(1)} entries)."
        }
    },
    CHANNELS("Channels", "Channels") {
        override fun items(d: AppDetails): List<AppInfoEntry> =
            d.marketplace?.channelIds.orEmpty().filter { isChannelId(it) }.distinct().map { id -> { channel(id) } }

        override fun footer(d: AppDetails): String? {
            val other = d.marketplace?.info?.otherChannelCount ?: return null
            return if (other > 0) "The bot is also in $other channels which are not visible to us (private channels or DMs)." else null
        }
    },
    SCOPES("Scopes", "Scopes") {
        override fun items(d: AppDetails): List<AppInfoEntry> {
            val current = d.currentScopes.sortedWith(compareBy({ it.tokenType }, { it.name }))
            val currentKeys = current.map { it.tokenType.lowercase() to it.name.lowercase() }.toSet()
            val old = d.allRequestedScopes.filter { (it.tokenType.lowercase() to it.name.lowercase()) !in currentKeys }
            val added = d.scopesAddedSinceApproval.orEmpty().map { it.key() }.toSet()
            return current.map { scopeEntry(d, it, old = false, added) } + old.map { scopeEntry(d, it, old = true, added) }
        }

        override fun footer(d: AppDetails) =
            "Scopes of the newest request, evaluated against the current scope rules. User rules are not included."
    },
    COMMANDS("Slash Commands", "Commands") {
        override fun items(d: AppDetails): List<AppInfoEntry> {
            val known = d.marketplace?.commands.orEmpty().associateBy { it.name }
            val names = (known.keys + d.indexedCommands.keys).distinct().sorted()
            return names.map { name ->
                val command = known[name]
                val entry: AppInfoEntry = {
                    text(name.take(40), style = TextStyle(code = true))
                    cleanLine(command?.usageHint, 100)?.let { text(" $it") }
                    when (d.indexedCommands[name]) {
                        true -> {
                            text(" ")
                            tag("active", TagColor.GREEN)
                        }

                        false -> {
                            text(" ")
                            tag("not active", TagColor.BROWN)
                        }

                        null -> {}
                    }
                    cleanLine(command?.description, 200)?.let { text("\n$it") }
                    command?.url?.let {
                        text("\nRequest URL: ", style = TextStyle(bold = true))
                        text(it.take(300), style = TextStyle(code = true))
                        if (isDangerous(it)) {
                            text(" ")
                            tag("protected domain", TagColor.RED)
                        }
                    }
                    val others = d.otherCommandOwners[name].orEmpty().filter { isAppId(it.appId) }
                    if (others.isNotEmpty()) {
                        text("\nAlso registered by: ", style = TextStyle(bold = true))
                        for ((index, owner) in others.take(5).withIndex()) {
                            if (index != 0) text(", ")
                            link("$MARKETPLACE_URL${owner.appId}", owner.appId)
                            if (owner.active) {
                                text(" ")
                                tag("active", TagColor.ORANGE)
                            }
                        }
                        if (others.size > 5) text(" and ${others.size - 5} more")
                    }
                }
                entry
            }
        }

        override fun footer(d: AppDetails) =
            "Not active means another app owns the command or the command was removed."
    },
    SHORTCUTS("Shortcuts", "Shortcuts") {
        override fun items(d: AppDetails): List<AppInfoEntry> {
            val market = d.marketplace ?: return emptyList()
            fun entry(kind: String, color: TagColor, shortcut: AppShortcut): AppInfoEntry = {
                tag(kind, color)
                text(" ")
                text(cleanLine(shortcut.name, 80) ?: "Unnamed", style = TextStyle(bold = true))
                cleanLine(shortcut.callbackId, 100)?.let {
                    text(" (callback ")
                    text(it, style = TextStyle(code = true))
                    text(")")
                }
                cleanLine(shortcut.description, 200)?.let { text("\n$it") }
            }
            return market.globalShortcuts.map { entry("global", TagColor.BLUE, it) } +
                    market.messageShortcuts.map { entry("message", TagColor.PURPLE, it) }
        }
    },
    MCP_SERVERS("MCP Servers", "MCP Servers") {
        override fun items(d: AppDetails): List<AppInfoEntry> = d.marketplace?.mcpServers.orEmpty().map { server ->
            {
                text(cleanLine(server.name, 80) ?: "Unnamed", style = TextStyle(bold = true))
                text(" (${server.toolCount} ${if (server.toolCount == 1) "tool" else "tools"})")
                server.url?.let {
                    text("\n")
                    text(it.take(300), style = TextStyle(code = true))
                    if (isDangerous(it)) {
                        text(" ")
                        tag("protected domain", TagColor.RED)
                    }
                }
            }
        }
    },
    PERMISSIONS("Permissions", "Permissions") {
        override fun items(d: AppDetails): List<AppInfoEntry> =
            d.marketplace?.permissions.orEmpty().mapNotNull { cleanLine(it, 300) }.map { permission -> { text(permission) } }

        override fun footer(d: AppDetails) = "What the app is allowed to do, as described by Slack."
    },
    MANAGED_APPS("Managed Apps", "Managed apps") {
        override fun items(d: AppDetails): List<AppInfoEntry> = d.managedApps.map { [id, name] ->
            {
                text(cleanLine(name, 80) ?: id, style = TextStyle(bold = true))
                text(" (")
                if (isAppId(id)) link("$MARKETPLACE_URL$id", id) else text(id.take(30), style = TextStyle(code = true))
                text(")")
            }
        }

        override fun footer(d: AppDetails) =
            "Apps which were created through ${cleanLine(d.name, 60) ?: "this app"} (requested through it or marked as managed by it in Slack)."
    },
    URLS("URLs", "URLs") {
        override fun items(d: AppDetails): List<AppInfoEntry> = d.urls().map { [label, url] ->
            {
                text("${label.take(80)}: ", style = TextStyle(bold = true))
                // a broken url in a link element would make slack reject the whole view
                val safe = safeUrl(url)
                if (safe != null) link(safe, safe.take(200))
                else text(url.take(200), style = TextStyle(code = true))
                if (label.isCallbackUrlLabel() && isDangerous(url)) {
                    text(" ")
                    tag("protected domain", TagColor.RED)
                }
                if (label.isCallbackUrlLabel() && url.trim().startsWith("http://", ignoreCase = true)) {
                    text(" ")
                    tag("not encrypted", TagColor.ORANGE)
                }
            }
        }
    };

    // every entry is one bullet point, they are paginated automatically
    abstract fun items(d: AppDetails): List<AppInfoEntry>

    open fun footer(d: AppDetails): String? = null

    fun count(d: AppDetails) = items(d).size
}

object AppInfoViews {
    // the user asked to never exceed 50 blocks in the info modal (slack allows 100 in modals, but 50 in messages)
    const val MAX_BLOCKS = 50

    // blocks which are always reserved for the footer
    private const val RESERVED_BLOCKS = 2

    private const val INLINE_PREVIEW = 5
    private const val INLINE_CHECKS = 5
    private const val ITEMS_PER_PAGE = 25

    const val CALLBACK_LOOKUP = "app_info_lookup_submit"
    const val CALLBACK_ACTION = "app_info_action_submit"
    const val ACTION_DETAIL = "app_info_detail"
    const val ACTION_PAGE = "app_info_page"
    const val ACTION_ADMIN = "app_info_admin"
    const val ACTION_LOOKUP = "home_app_lookup"

    // the sections of the main modal, in display order
    val SECTIONS: List<AppInfoSection> = listOf(
        AppInfoSection { notice(it) },
        AppInfoSection { overview(it) },
        AppInfoSection { checks(it) },
        AppInfoSection { focusRequest(it) },
        AppInfoSection { details(it) },
        AppInfoSection { capabilities(it) },
        AppInfoSection { adminActions(it) },
    )

    // ---- metadata (stored in private_metadata of the modals) ----

    data class Metadata(val appId: String, val requestId: String?) {
        fun encode() = "$appId|${requestId ?: ""}"

        companion object {
            fun decode(value: String): Metadata? {
                val parts = value.split('|')
                val appId = parts.getOrNull(0)?.takeIf { isAppId(it) } ?: return null
                return Metadata(appId, parts.getOrNull(1)?.takeIf { it.startsWith("Ar") && it.length <= 20 })
            }
        }
    }

    // the private metadata of the confirmation modal of an admin action.
    // The actionable request (and its state) is stored when the modal is opened, so the action fails instead of
    // doing something else if the request was changed in the meantime (e.g. another reviewer denied it and
    // "approve" would suddenly approve the app for the whole organisation)
    data class ActionMetadata(
        val action: AppAdminAction,
        val appId: String,
        val focusRequestId: String?,
        val rootViewId: String?,
        val expectedRequestId: String?,
        val expectedStateId: String?,
    ) {
        fun encode() = listOf(
            action.name, appId, focusRequestId ?: "", rootViewId ?: "", expectedRequestId ?: "", expectedStateId ?: ""
        ).joinToString("|")

        companion object {
            fun decode(value: String): ActionMetadata? {
                val parts = value.split('|')
                val action = AppAdminAction.entries.find { it.name == parts.getOrNull(0) } ?: return null
                val appId = parts.getOrNull(1)?.takeIf { isAppId(it) } ?: return null
                return ActionMetadata(
                    action = action,
                    appId = appId,
                    focusRequestId = parts.getOrNull(2)?.ifBlank { null },
                    rootViewId = parts.getOrNull(3)?.ifBlank { null },
                    expectedRequestId = parts.getOrNull(4)?.ifBlank { null },
                    expectedStateId = parts.getOrNull(5)?.ifBlank { null },
                )
            }
        }
    }

    // ---- info ----

    fun isUninstallEnabled() = SettingsManager.bool(Settings.MODAL_UNINSTALL)
    fun isRestrictEnabled() = SettingsManager.bool(Settings.MODAL_RESTRICT)

    // ---- modals ----

    fun lookupModal(): JsonObject = modalFromJson(
        title = "Look up an App",
        callbackId = CALLBACK_LOOKUP,
        metadata = "",
        submit = "Look up",
        blocks = listOf(
            JsonObject().apply {
                addProperty("type", "input")
                addProperty("block_id", "lookup_block")
                add("label", plainText("App"))
                add(
                    "hint",
                    plainText("A bot mention (@MyApp), an app id (A…), bot id (B…), user id of the bot (U…), request id (Ar…), a marketplace link or the app name.")
                )
                add("element", JsonObject().apply {
                    addProperty("type", "plain_text_input")
                    addProperty("action_id", "lookup_input")
                    add("placeholder", plainText("e.g. A0123456789 or @MyApp"))
                })
            }
        ),
        close = "Cancel"
    )

    // the to-do list shown while the information is collected
    fun progressModal(target: String, states: Map<CollectStep, StepState>): JsonObject = modal(
        title = "App Info",
        blocks = blocks {
            richText {
                richTextSection {
                    text("Collecting everything we know about ")
                    lookupTarget(target)
                    text(". Slack can take a few seconds, this list updates automatically.")
                }
                richTextList {
                    style(ListStyle.BULLET)
                    elements {
                        for (step in CollectStep.entries) {
                            val state = states[step] ?: StepState.WAITING
                            richTextSection {
                                text(step.label, style = TextStyle(bold = state == StepState.RUNNING))
                                text(" ")
                                when (state) {
                                    StepState.WAITING -> tag("waiting", TagColor.BLUE)
                                    StepState.RUNNING -> tag("in progress", TagColor.YELLOW)
                                    StepState.DONE -> tag("done", TagColor.GREEN)
                                    StepState.FAILED -> tag("failed", TagColor.RED)
                                    StepState.SKIPPED -> tag("skipped", TagColor.PURPLE)
                                }
                            }
                        }
                    }
                }
            }
        },
        close = "Close"
    )

    // renders what the user typed (a mention, a link, an id or a name) in a way that can never break the view
    private fun RichTextObjectDsl.lookupTarget(rawTarget: String) {
        val target = rawTarget.trim().removeSurrounding("`")
        val inner = if (target.startsWith('<') && target.endsWith('>')) target.substring(1, target.length - 1) else null
        val id = inner?.substringBefore('|')
        val label = inner?.substringAfter('|', "")?.let { cleanLine(it, 80) }
        when {
            id != null && id.startsWith('@') && isUserId(id.substring(1)) -> user(id.substring(1))
            id != null && id.startsWith('#') -> text("#${label ?: id.substring(1).take(30)}", style = TextStyle(bold = true))
            label != null -> text(label, style = TextStyle(bold = true))
            id != null -> text(cleanLine(id, 100) ?: "?", style = TextStyle(code = true))
            else -> text(cleanLine(target, 100) ?: "?", style = TextStyle(code = true))
        }
    }

    // shown if nothing at all is known about an app id (no requests, no marketplace page, no rules, ...)
    fun unknownAppModal(appId: String, warnings: List<String>): JsonObject = messageModal(
        "App not found",
        buildString {
            append(":mag: I don't know anything about `$appId`: it was never requested, ")
            append("it is not restricted or protected, and Slack did not return any data for it.\n\n")
            append("Double check the id. If the app was deleted, or only exists in another organisation, there is nothing to show.")
            if (warnings.isNotEmpty()) append("\n\n_${warnings.joinToString(" ") { esc(it) }}_")
        }
    )

    fun messageModal(title: String, message: String): JsonObject = modal(
        title = title,
        blocks = blocks { section { markdownText(message.take(3000)) } },
        close = "Close"
    )

    fun mainModal(details: AppDetails, viewer: AppInfoViewer, notice: AppInfoNotice? = null): JsonObject {
        val ctx = AppInfoContext(details, viewer, notice)
        val result = mutableListOf<LayoutBlock>()
        var skipped = 0
        for (section in SECTIONS) {
            val sectionBlocks = blocks { with(section) { render(ctx) } }
            if (result.size + sectionBlocks.size > MAX_BLOCKS - RESERVED_BLOCKS) {
                skipped++
                continue
            }
            result += sectionBlocks
        }
        result += blocks { footer(ctx, skipped) }.take(MAX_BLOCKS - result.size)

        return modal(
            title = "App Info",
            callbackId = "app_info_view",
            metadata = Metadata(details.appId, details.focusRequestId).encode(),
            blocks = result,
            close = "Close"
        )
    }

    fun detailModal(details: AppDetails, detail: AppInfoDetail, requestedPage: Int): JsonObject {
        val items = detail.items(details)
        val pageCount = ((items.size + ITEMS_PER_PAGE - 1) / ITEMS_PER_PAGE).coerceAtLeast(1)
        val page = requestedPage.coerceIn(0, pageCount - 1)
        val pageItems = items.drop(page * ITEMS_PER_PAGE).take(ITEMS_PER_PAGE)

        val blocks = blocks {
            richText {
                richTextSection {
                    text(detail.title, style = TextStyle(bold = true))
                    text(" of ")
                    text(details.name, style = TextStyle(bold = true))
                    text(" (${items.size})")
                }
                if (pageItems.isEmpty()) {
                    richTextSection { text("\nNothing to show.", style = TextStyle(italic = true)) }
                } else {
                    richTextList {
                        style(ListStyle.BULLET)
                        elements {
                            for (item in pageItems) richTextSection(item)
                        }
                    }
                }
            }
            val footer = listOfNotNull(
                detail.footer(details),
                if (pageCount > 1) "Page ${page + 1} of $pageCount" else null
            )
            if (footer.isNotEmpty()) context { markdownText(footer.joinToString(" $BULLET ")) }
            if (pageCount > 1) {
                actions {
                    if (page > 0) button {
                        text("Previous", true)
                        actionId("${ACTION_PAGE}_prev")
                        value("${detail.name}:${page - 1}")
                    }
                    if (page < pageCount - 1) button {
                        text("Next", true)
                        actionId("${ACTION_PAGE}_next")
                        value("${detail.name}:${page + 1}")
                        style("primary")
                    }
                }
            }
        }

        return modal(
            title = detail.title,
            callbackId = "app_info_detail_view",
            metadata = Metadata(details.appId, details.focusRequestId).encode(),
            blocks = blocks,
            close = "Back"
        )
    }

    fun actionModal(details: AppDetails, action: AppAdminAction, rootViewId: String): JsonObject {
        val d = details
        val request = details.actionableRequest
        val name = esc(details.name)
        val explanation = when (action) {
            AppAdminAction.APPROVE -> if (request != null) {
                "This approves the pending request `${request.requestId}` of <@${request.userId}> for *$name*."
            } else {
                "There is no pending request, so *$name* is approved for the *whole organisation*."
            } + if (details.restriction != null) "\nThe restriction of the app is removed." else ""

            AppAdminAction.RESTRICT -> if (request != null) {
                "This restricts *$name* and declines the pending request `${request.requestId}` of <@${request.userId}>."
            } else {
                "This restricts *$name* for the whole organisation."
            }

            AppAdminAction.UNINSTALL ->
                ":warning: This uninstalls *$name* from the *whole organisation*. Users have to request it again to use it." +
                        (d.marketplace?.authorizations?.count { it.userId != null }?.takeIf { it > 0 }
                            ?.let { "\nIt is currently installed by $it ${if (it == 1) "user" else "users"}." } ?: "") +
                        if (d.marketplace?.info?.isInstalled == false) "\nSlack says the app is not installed at the moment." else ""

            AppAdminAction.PROTECT ->
                "This protects *$name*: nobody can uninstall or restrict it anymore, and only admins can approve it." +
                        if (details.restriction != null) "\nThe app is currently restricted, protecting it does not remove the restriction." else ""

            AppAdminAction.UNPROTECT ->
                "This removes the protection of *$name*. Team members can then approve and restrict it again."

            AppAdminAction.CLEAR_RESOLUTION ->
                ":warning: This clears the resolution of *$name* in Slack: it is no longer approved or restricted for " +
                        "the organisation, and users have to request it again." +
                        (d.orgDecision?.let { "\nSlack currently has it as *${it.status.name.lowercase()}*." } ?: "") +
                        if (details.restriction != null) "\nThe restriction saved by this bot is removed as well." else ""
        }

        val reasonOptional = action != AppAdminAction.PROTECT
        val blocks =
            blocks { section { markdownText(explanation) } }.map { SharedData.gson.toJsonTree(it).asJsonObject } +
                    JsonObject().apply {
                        addProperty("type", "input")
                        addProperty("block_id", "reason_block")
                        addProperty("optional", reasonOptional)
                        add("label", plainText(if (reasonOptional) "Reason / Notes (optional)" else "Reason"))
                        add("element", JsonObject().apply {
                            addProperty("type", "plain_text_input")
                            addProperty("action_id", "reason_input")
                            addProperty("multiline", true)
                            addProperty("max_length", 2000)
                        })
                    }

        return modalFromJson(
            title = action.title,
            callbackId = CALLBACK_ACTION,
            metadata = ActionMetadata(
                action = action,
                appId = details.appId,
                focusRequestId = details.focusRequestId,
                rootViewId = rootViewId,
                expectedRequestId = request?.requestId,
                expectedStateId = request?.stateId,
            ).encode(),
            submit = action.submit,
            blocks = if (action == AppAdminAction.RESTRICT) blocks + RestrictionInput.block() else blocks,
            close = "Cancel"
        )
    }

    // ---- sections ----

    private fun LayoutBlockDsl.notice(ctx: AppInfoContext) {
        val notice = ctx.notice ?: return
        richText {
            richTextSection {
                if (notice.success) tag("Done", TagColor.GREEN) else tag("Failed", TagColor.RED)
                text(" ")
                addMarkdown(notice.text.take(500))
            }
        }
        divider()
    }

    // name, id, bot user, status and description (like the header of the review message)
    private fun LayoutBlockDsl.overview(ctx: AppInfoContext) {
        val d = ctx.details
        val market = d.marketplace
        val latest = d.latestRequest

        header { text(d.name.take(150), true) }
        richText {
            richTextSection {
                text("App: ", style = TextStyle(bold = true))
                // the homepage is whatever the developer typed in, it is only used if slack accepts it as a link
                link(safeUrl(d.appUrl) ?: "$MARKETPLACE_URL${d.appId}", d.name.take(150))
                text(" (")
                link("$MARKETPLACE_URL${d.appId}", "marketplace")
                text(")")
                if (d.isSelf) {
                    text(" ")
                    tag("this bot", TagColor.PURPLE)
                }
                text("\nID: ", style = TextStyle(bold = true))
                text(d.appId, style = TextStyle(code = true))
                market?.info?.botUserId?.takeIf { isUserId(it) }?.let {
                    text("\nBot: ", style = TextStyle(bold = true))
                    user(it)
                    cleanLine(market.botUsername, 80)?.let { name -> text(" (@$name)") }
                }
                d.managerApp?.let { manager ->
                    text("\nManaged by: ", style = TextStyle(bold = true))
                    managerApp(manager)
                }
                market?.profile?.developerName?.let { cleanLine(it, 80) }?.let {
                    text("\nDeveloper: ", style = TextStyle(bold = true))
                    text(it)
                }
                val otherNames = d.otherNames
                if (otherNames.isNotEmpty()) {
                    text("\nAlso known as: ", style = TextStyle(bold = true))
                    preview(otherNames) { text(it.take(80), style = TextStyle(italic = true)) }
                }
                text("\nStatus: ", style = TextStyle(bold = true))
                if (latest != null) statusTag(latest) else tag("Never requested", TagColor.RED)
                d.developerType?.let {
                    text("\nDeveloper Type: ", style = TextStyle(bold = true))
                    tag(it.value, developerTypeColor(it.value))
                }
            }
            d.description?.let { description ->
                richTextQuote { text(description) }
            }
        }
    }

    // hints for the reviewer (see AppChecks), the most important first
    private fun LayoutBlockDsl.checks(ctx: AppInfoContext) {
        val checks = AppChecks.of(ctx.details)
        if (checks.isEmpty()) return
        val shown = checks.take(INLINE_CHECKS)
        richText {
            richTextSection { text("\nWorth a look:", style = TextStyle(bold = true)) }
            richTextList {
                style(ListStyle.BULLET)
                elements {
                    for (check in shown) {
                        richTextSection {
                            tag(check.level.label, check.level.color)
                            text(" ${check.text}")
                        }
                    }
                }
            }
        }
        // the button is only needed if not everything fits
        if (checks.size > shown.size) detailButtons(ctx.details, AppInfoDetail.CHECKS)
    }

    // the request which was looked up
    private fun LayoutBlockDsl.focusRequest(ctx: AppInfoContext) {
        val req = ctx.details.focusRequest ?: return
        richText {
            richTextSection {
                text("\nRequest ", style = TextStyle(bold = true))
                text(req.requestId, style = TextStyle(code = true))
                req.reviewMessageTs?.let {
                    text(" (")
                    link(threadUrl(req.reviewChannelId, it), "View Thread")
                    text(")")
                }
                text(":", style = TextStyle(bold = true))
            }
            richTextList {
                style(ListStyle.BULLET)
                elements {
                    richTextSection {
                        text("Requested by: ", style = TextStyle(bold = true))
                        safeUser(req.userId)
                        text(" on ")
                        date(req.requestedAt)
                        text(" (Verified: ")
                        if (req.altOwner != null) {
                            tag("alt account", TagColor.GREEN)
                            text(" of ")
                            safeUser(req.altOwner)
                        } else {
                            tag("${req.userVerified}", if (req.userVerified) TagColor.GREEN else TagColor.RED)
                        }
                        text(", Collaborator: ")
                        tag(
                            "${req.isUserAppCollaborator}",
                            if (req.isUserAppCollaborator) TagColor.GREEN else TagColor.RED
                        )
                        text(")")
                    }
                    req.managerAppId?.let { managerId ->
                        richTextSection {
                            text("Made through: ", style = TextStyle(bold = true))
                            managerApp(ctx.details.managerApp?.takeIf { it.id == managerId } ?: ManagerApp(managerId, null))
                        }
                    }
                    richTextSection {
                        text("Status: ", style = TextStyle(bold = true))
                        statusTag(req)
                        req.automaticDecisionReason?.let {
                            text(
                                " (initially ${
                                    it.name.lowercase().replace('_', ' ')
                                })"
                            )
                        }
                    }
                    req.resolvedBy?.takeIf { isUserId(it) }?.let {
                        richTextSection {
                            text("Resolved by: ", style = TextStyle(bold = true))
                            user(it)
                            plausibleEpochSeconds(req.resolvedAt?.epochSeconds)?.let { at ->
                                text(" on ")
                                date(at)
                            }
                            cleanLine(req.resolutionMessage, 300)?.let { msg -> text(" ($msg)") }
                        }
                    }
                    if (req.optionalScopes.isNotEmpty() || req.excludedScopes.isNotEmpty()) richTextSection {
                        text("Scopes: ", style = TextStyle(bold = true))
                        text("${req.scopes.size} requested, ${req.optionalScopes.size} optional")
                        if (req.excludedScopes.isNotEmpty()) {
                            text(" ")
                            tag("${req.excludedScopes.size} not granted", TagColor.BROWN)
                        }
                    }
                }
            }
            cleanText(req.message)?.let { message ->
                richTextQuote { text(message) }
            }
        }
        if (ctx.details.historyRequestId == req.requestId) detailButtons(ctx.details, AppInfoDetail.HISTORY)
    }

    // status, restriction, protection and who installed / requested / approved the app
    private fun LayoutBlockDsl.details(ctx: AppInfoContext) {
        val d = ctx.details
        val info = d.marketplace?.info
        val latest = d.latestRequest
        val pending = d.requests.count { it.status == RequestStatus.PENDING_REVIEW }
        val installers = d.marketplace?.authorizations.orEmpty().mapNotNull { it.userId }.filter { isUserId(it) }.distinct()

        richText {
            richTextSection { text("\nDetails:", style = TextStyle(bold = true)) }
            richTextList {
                style(ListStyle.BULLET)
                elements {
                    richTextSection {
                        text("Installed: ", style = TextStyle(bold = true))
                        when (info?.isInstalled) {
                            true -> {
                                tag("true", TagColor.GREEN)
                                plausibleEpochSeconds(info.dateInstalled)?.let {
                                    text(" since ")
                                    date(it)
                                }
                            }

                            false -> tag("false", TagColor.RED)
                            null -> tag("unknown", TagColor.BROWN)
                        }
                        d.marketplace?.profile?.orgStatus?.let { text(" (${orgStatusLabel(it)})") }
                    }
                    richTextSection {
                        text("Restricted: ", style = TextStyle(bold = true))
                        val restriction = d.restriction
                        if (restriction == null) {
                            tag("false", TagColor.GREEN)
                        } else {
                            tag(restriction.type.label, TagColor.RED)
                            text(" by ")
                            safeUser(restriction.restrictedBy)
                            text(" on ")
                            date(restriction.restrictedAt.epochSeconds)
                            cleanLine(restriction.reason, 200)?.let { text(" ($it)") }
                        }
                    }
                    d.orgDecision?.let { decision ->
                        richTextSection {
                            text("Slack decision: ", style = TextStyle(bold = true))
                            when (decision.status) {
                                OrgDecisionStatus.APPROVED -> tag("approved", TagColor.GREEN)
                                OrgDecisionStatus.RESTRICTED -> tag("restricted", TagColor.RED)
                            }
                            if (isUserId(decision.resolvedBy)) {
                                text(" by ")
                                user(decision.resolvedBy!!)
                            }
                            plausibleEpochSeconds(decision.resolvedAt)?.let {
                                text(" on ")
                                date(it)
                            }
                            if (decision.resolvedBy != null && decision.resolvedBy != authorizedUserId()) {
                                text(" ")
                                tag("outside this bot", TagColor.ORANGE)
                            }
                        }
                    }
                    richTextSection {
                        text("Protected: ", style = TextStyle(bold = true))
                        val protection = d.protection
                        if (protection == null) {
                            tag("false", TagColor.RED)
                        } else {
                            tag("true", TagColor.BLUE)
                            text(" by ")
                            safeUser(protection.protectedBy)
                            text(" on ")
                            date(protection.protectedAt.epochSeconds)
                            cleanLine(protection.reason, 200)?.let { text(" ($it)") }
                        }
                    }
                    richTextSection {
                        text("Requests: ", style = TextStyle(bold = true))
                        text("${d.totalRequestCount}")
                        if (pending > 0) {
                            text(" ")
                            tag("$pending pending", TagColor.YELLOW)
                        }
                        text(", installed in ")
                        val orgWide = d.enterpriseIds.isNotEmpty() && d.requests.any { it.teamId == null }
                        when {
                            orgWide -> tag("whole organisation", TagColor.ORANGE)
                            d.teamIds.isEmpty() -> text("unknown workspaces")
                            else -> preview(d.teamIds) { text(it.take(20), style = TextStyle(code = true)) }
                        }
                    }
                    val first = d.firstRequestedAt
                    val last = d.lastRequestedAt
                    if (first != null && last != null) richTextSection {
                        text("Timeline: ", style = TextStyle(bold = true))
                        text("first requested ")
                        date(first)
                        if (last != first) {
                            text(", last requested ")
                            date(last)
                        }
                        d.lastApprovedRequest?.let { approved ->
                            plausibleEpochSeconds(approved.resolvedAt?.epochSeconds ?: approved.requestedAt)?.let {
                                text(", last approved ")
                                date(it)
                            }
                        }
                    }
                    if (d.requesters.isNotEmpty()) richTextSection {
                        val stats = d.requesterStats
                        text("Requesters: ", style = TextStyle(bold = true))
                        text("${d.requesters.size} ")
                        if (stats.verified > 0) tag("${stats.verified} verified", TagColor.GREEN)
                        if (stats.unverified > 0) {
                            text(" ")
                            tag("${stats.unverified} unverified", TagColor.RED)
                        }
                        if (stats.altAccounts > 0) {
                            text(" ")
                            tag("${stats.altAccounts} alt accounts", TagColor.BLUE)
                        }
                    }
                    val flags = buildList {
                        if (info?.isCertified == true) add("certified" to TagColor.GREEN)
                        if (info?.isExternal == true) add("external" to TagColor.ORANGE)
                        if (latest?.developerType == AppDevelopmentType.INTERNAL) add("internal" to TagColor.BLUE)
                        if (d.marketplace?.supportsEnterpriseManagedAuthorization == true) add("enterprise managed auth" to TagColor.BLUE)
                        if (info?.isAiApp == true) add("AI app" to TagColor.PURPLE)
                        if (info?.isAgentApp == true) add("agent" to TagColor.PURPLE)
                        if (info?.isAgentResponseModeEnabled == true) add("agent response mode" to TagColor.PURPLE)
                        if (info?.isSearchApp == true) add("search" to TagColor.PURPLE)
                        if (d.marketplace?.isCallsApp == true) add("calls" to TagColor.PURPLE)
                        if (d.marketplace?.isOrgReadyApp == true) add("org ready" to TagColor.PURPLE)
                        if (d.marketplace?.mcpServers?.isNotEmpty() == true || d.installedEntry?.mcpEnabled == true) add("MCP" to TagColor.PURPLE)
                        val profile = d.marketplace?.profile
                        if (d.managerApp != null) add("managed app" to TagColor.PURPLE)
                        if (d.managedApps.isNotEmpty()) add("manager app" to TagColor.ORANGE)
                        if (profile?.isWorkflowApp == true) add("workflow app" to TagColor.PURPLE)
                        if (profile?.isSlackIntegration == true || profile?.isSlackOwned == true) add("built by Slack" to TagColor.GREEN)
                        if (profile?.isDirectoryPublished == true) add("marketplace" to TagColor.GREEN)
                        else if (profile?.isDistributed == true) add("distributed, not in the marketplace" to TagColor.YELLOW)
                        if (profile?.isLegacyWorkspaceApp == true) add("legacy workspace app" to TagColor.BROWN)
                        if (d.installedEntry?.socketMode == true) add("socket mode" to TagColor.BLUE)
                    }
                    if (flags.isNotEmpty()) richTextSection {
                        text("Features: ", style = TextStyle(bold = true))
                        for ([index, flag] in flags.withIndex()) {
                            if (index != 0) text(" ")
                            tag(flag.first, flag.second)
                        }
                    }
                    richTextSection {
                        text("Installed by: ", style = TextStyle(bold = true))
                        val profileInstaller = d.marketplace?.profile?.installerId?.takeIf { isUserId(it) }
                        when {
                            d.marketplace == null -> text("unknown", style = TextStyle(italic = true))
                            installers.isEmpty() && profileInstaller != null -> user(profileInstaller)
                            installers.isEmpty() -> text("nobody")
                            else -> {
                                preview(installers) { user(it) }
                                val anonymous = d.marketplace.authorizations.count { !isUserId(it.userId) }
                                if (anonymous > 0) text(" (+$anonymous we can't see)")
                            }
                        }
                    }
                    richTextSection {
                        text("Requested by: ", style = TextStyle(bold = true))
                        if (d.requesters.isEmpty()) text("nobody") else preview(d.requesters) { safeUser(it) }
                    }
                    if (d.managedApps.isNotEmpty()) richTextSection {
                        text("Manages: ", style = TextStyle(bold = true))
                        text("${d.managedApps.size} ${if (d.managedApps.size == 1) "app" else "apps"} (")
                        preview(d.managedApps.map { it.second }) { text(cleanLine(it, 40) ?: "?") }
                        text(")")
                    }
                    richTextSection {
                        text("Approved by: ", style = TextStyle(bold = true))
                        val automatic = d.requests.any { it.status == RequestStatus.APPROVED && it.resolution == null }
                        when {
                            d.approvers.isNotEmpty() -> {
                                preview(d.approvers) { user(it) }
                                if (automatic) text(" and automatically")
                            }

                            automatic -> text("automatically")
                            else -> text("nobody (in this system)", style = TextStyle(italic = true))
                        }
                    }
                    if (d.knownCollaborators.isNotEmpty()) richTextSection {
                        text("Owners / Collaborators: ", style = TextStyle(bold = true))
                        preview(d.knownCollaborators) { safeUser(it) }
                    }
                    richTextSection {
                        text("Config monitoring: ", style = TextStyle(bold = true))
                        val monitor = d.configMonitor
                        if (monitor == null) {
                            text("not monitored", style = TextStyle(italic = true))
                        } else {
                            text("last checked ")
                            date(monitor.checkedAt.epochSeconds, withTime = true)
                            text(", last change ")
                            date(monitor.updatedAt.epochSeconds)
                            if (monitor.hasPendingChange) {
                                text(" ")
                                tag("change pending", TagColor.ORANGE)
                            }
                        }
                    }
                }
            }
        }
        // the history of the focused request is shown in its own section
        val history = if (d.focusRequest == null) AppInfoDetail.HISTORY else null
        detailButtons(d, *listOfNotNull(AppInfoDetail.INSTALLERS, AppInfoDetail.REQUESTS, history, AppInfoDetail.MANAGED_APPS).toTypedArray())
    }

    // commands, shortcuts, scopes, mcp servers and channels
    private fun LayoutBlockDsl.capabilities(ctx: AppInfoContext) {
        val d = ctx.details
        val market = d.marketplace
        val commandNames = (market?.commands.orEmpty().map { it.name } + d.indexedCommands.keys).distinct().sorted()
        val scopes = d.currentScopes
        val actions = scopes.groupingBy { d.scopeAction(it) }.eachCount()
        val urls = d.urls()

        richText {
            richTextSection { text("\nCapabilities:", style = TextStyle(bold = true)) }
            richTextList {
                style(ListStyle.BULLET)
                elements {
                    richTextSection {
                        text("Slash Commands: ", style = TextStyle(bold = true))
                        if (commandNames.isEmpty()) text("None") else preview(commandNames) {
                            text(it.take(40), style = TextStyle(code = true))
                        }
                        val shared = commandNames.count { d.otherCommandOwners[it].orEmpty().isNotEmpty() }
                        if (shared > 0) {
                            text(" ")
                            tag("$shared also used by other apps", TagColor.ORANGE)
                        }
                    }
                    if (market != null) richTextSection {
                        text("Shortcuts: ", style = TextStyle(bold = true))
                        text("${market.globalShortcuts.size} global, ${market.messageShortcuts.size} message")
                    }
                    richTextSection {
                        text("Scopes: ", style = TextStyle(bold = true))
                        if (scopes.isEmpty()) {
                            text("None known")
                        } else {
                            val bot = scopes.count { it.tokenType.equals("bot", true) }
                            text("$bot bot, ${scopes.size - bot} user")
                            val blocked = actions[RuleAction.BLOCK] ?: 0
                            val review = actions[RuleAction.REVIEW] ?: 0
                            if (blocked > 0) {
                                text(" ")
                                tag("$blocked blocked", TagColor.RED)
                            }
                            if (review > 0) {
                                text(" ")
                                tag("$review need review", TagColor.YELLOW)
                            }
                            val optional = scopes.count { d.isOptional(it) }
                            if (optional > 0) {
                                text(" ")
                                tag("$optional optional", TagColor.BLUE)
                            }
                            val added = d.scopesAddedSinceApproval
                            if (!added.isNullOrEmpty()) {
                                text(" ")
                                tag("${added.size} new since last approval", TagColor.ORANGE)
                            }
                        }
                    }
                    d.installedEntry?.let { entry ->
                        val declared = entry.declaredBotScopes.size + entry.declaredUserScopes.size
                        val granted = market?.profile?.grantedBotScopes.orEmpty()
                        if (declared > 0 || granted.isNotEmpty() || entry.functionCount > 0 || entry.workflowCount > 0) richTextSection {
                            text("In Slack: ", style = TextStyle(bold = true))
                            val parts = buildList {
                                if (declared > 0) add("${entry.declaredBotScopes.size} bot and ${entry.declaredUserScopes.size} user scopes declared")
                                if (granted.isNotEmpty()) add("${granted.size} bot scopes granted")
                                if (entry.functionCount > 0) add("${entry.functionCount} functions")
                                if (entry.workflowCount > 0) add("${entry.workflowCount} workflows")
                            }
                            text(parts.joinToString(", "))
                        }
                    }
                    if (market != null && market.mcpServers.isNotEmpty()) richTextSection {
                        text("MCP Servers: ", style = TextStyle(bold = true))
                        preview(market.mcpServers.map { cleanLine(it.name, 60) ?: "Unnamed" }) { text(it) }
                    }
                    if (market != null) richTextSection {
                        val info = market.info
                        text("Channels: ", style = TextStyle(bold = true))
                        val channelIds = market.channelIds.filter { isChannelId(it) }.distinct()
                        val counts = buildList {
                            add("${channelIds.size} public")
                            info.otherChannelCount?.takeIf { it > 0 }?.let { add("$it other") }
                            info.allChannelCount?.takeIf { it > 0 }?.let { add("$it in total") }
                        }
                        text(counts.joinToString(", "))
                        if (channelIds.isNotEmpty()) {
                            text(" (")
                            preview(channelIds) { channel(it) }
                            text(")")
                        }
                    }
                    val callbackUrls = urls.filter { it.first.isCallbackUrlLabel() }
                    if (callbackUrls.isNotEmpty()) richTextSection {
                        text("Callback URLs: ", style = TextStyle(bold = true))
                        text("${callbackUrls.size}")
                        val dangerous = callbackUrls.count { isDangerous(it.second) }
                        if (dangerous > 0) {
                            text(" ")
                            tag("$dangerous to protected domains", TagColor.RED)
                        }
                    }
                }
            }
        }
        detailButtons(
            d,
            AppInfoDetail.COMMANDS,
            AppInfoDetail.SHORTCUTS,
            AppInfoDetail.SCOPES,
            AppInfoDetail.PERMISSIONS,
            AppInfoDetail.MCP_SERVERS,
            AppInfoDetail.CHANNELS,
            AppInfoDetail.URLS,
        )
    }

    private fun LayoutBlockDsl.adminActions(ctx: AppInfoContext) {
        if (!ctx.viewer.isAdmin) return
        val d = ctx.details
        val isProtected = d.protection != null
        divider()
        actions {
            adminButton(AppAdminAction.APPROVE, "Approve", "primary")
            if (!isProtected) {
                // the bot can not restrict or uninstall itself, that would end the approval process for everyone
                if (isRestrictEnabled() && !d.isSelf) adminButton(AppAdminAction.RESTRICT, "Restrict", "danger")
                if (isUninstallEnabled() && !d.isSelf) adminButton(AppAdminAction.UNINSTALL, "Uninstall", "danger")
                adminButton(AppAdminAction.PROTECT, "Protect", null)
                // only useful if there is something to clear
                if (!d.isSelf && (d.orgDecision != null || d.restriction != null)) {
                    adminButton(AppAdminAction.CLEAR_RESOLUTION, "Clear Resolution", "danger")
                }
            } else {
                adminButton(AppAdminAction.UNPROTECT, "Remove Protection", null)
            }
        }
        if (isProtected) {
            context {
                markdownText("This app is protected: it can not be restricted or uninstalled, and only admins can approve it.")
            }
        }
    }

    private fun LayoutBlockDsl.footer(ctx: AppInfoContext, skippedSections: Int) {
        val d = ctx.details
        val lines = buildList {
            addAll(d.warnings)
            if (skippedSections > 0) add("$skippedSections sections are hidden to stay below the block limit.")
            // the details are cached for a while, so this is not always "now"
            add("Collected ${formatDate(d.collectedAt, withTime = true)}")
        }
        context { markdownText(lines.joinToString("\n").take(3000)) }
    }

    // ---- helpers ----

    private fun LayoutBlockDsl.detailButtons(d: AppDetails, vararg details: AppInfoDetail) {
        val visible = details.map { it to it.count(d) }.filter { it.second > 0 }
        if (visible.isEmpty()) return
        actions {
            for ((detail, count) in visible) {
                button {
                    text("${detail.buttonLabel} ($count)", true)
                    actionId("${ACTION_DETAIL}_${detail.name.lowercase()}")
                    value(detail.name)
                }
            }
        }
    }

    private fun ActionsBlockBuilder.adminButton(action: AppAdminAction, label: String, style: String?) {
        button {
            text(label, true)
            actionId("${ACTION_ADMIN}_${action.name.lowercase()}")
            value(action.name)
            if (style != null) style(style)
        }
    }

    // renders the first few items and "and N more"
    private fun <T> RichTextObjectDsl.preview(items: List<T>, render: RichTextObjectDsl.(T) -> Unit) {
        for ((index, item) in items.take(INLINE_PREVIEW).withIndex()) {
            if (index != 0) text(", ")
            render(item)
        }
        if (items.size > INLINE_PREVIEW) text(" and ${items.size - INLINE_PREVIEW} more")
    }

    private fun blocks(builder: LayoutBlockDsl.() -> Unit): List<LayoutBlock> = withBlocks(builder)

    internal fun modal(
        title: String,
        blocks: List<LayoutBlock>,
        callbackId: String? = null,
        metadata: String? = null,
        submit: String? = null,
        close: String = "Close",
    ): JsonObject = modalFromJson(
        title = title,
        callbackId = callbackId,
        metadata = metadata,
        submit = submit,
        blocks = blocks.map { SharedData.gson.toJsonTree(it).asJsonObject },
        close = close
    )

    private fun modalFromJson(
        title: String,
        blocks: List<JsonObject>,
        callbackId: String? = null,
        metadata: String? = null,
        submit: String? = null,
        close: String = "Close",
    ): JsonObject = JsonObject().apply {
        addProperty("type", "modal")
        if (callbackId != null) addProperty("callback_id", callbackId)
        if (metadata != null) addProperty("private_metadata", metadata.take(3000))
        add("title", plainText(title.take(24)))
        if (submit != null) add("submit", plainText(submit.take(24)))
        add("close", plainText(close.take(24)))
        val array = JsonArray()
        blocks.take(MAX_BLOCKS).forEach { array.add(it) }
        add("blocks", array)
    }

    private fun plainText(text: String): JsonObject = JsonObject().apply {
        addProperty("type", "plain_text")
        addProperty("text", text)
        addProperty("emoji", true)
    }
}

// ---- shared formatting helpers (also used by AppInfoDetail) ----


// escapes user provided text for mrkdwn
internal fun esc(text: String): String = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

// renders the date in the time zone of the viewer (mrkdwn)
internal fun formatDate(epochSeconds: Long, withTime: Boolean = false): String {
    val seconds = plausibleEpochSeconds(epochSeconds) ?: return "at an unknown time"
    val fallback = JavaInstant.ofEpochSecond(seconds).atOffset(ZoneOffset.UTC).let {
        if (withTime) "${it.toLocalDate()} ${it.toLocalTime().withNano(0)} UTC" else it.toLocalDate().toString()
    }
    val format = if (withTime) "{date_short_pretty} {time}" else "{date_short_pretty}"
    return "<!date^$seconds^$format|$fallback>"
}

// renders the date in the time zone of the viewer (rich text), broken timestamps are shown as "unknown date"
internal fun RichTextObjectDsl.date(epochSeconds: Long, withTime: Boolean = false) {
    val seconds = plausibleEpochSeconds(epochSeconds)
    if (seconds == null) {
        text("unknown date", style = TextStyle(italic = true))
        return
    }
    val fallback = JavaInstant.ofEpochSecond(seconds).atOffset(ZoneOffset.UTC).let {
        if (withTime) "${it.toLocalDate()} ${it.toLocalTime().withNano(0)} UTC" else it.toLocalDate().toString()
    }
    date(seconds.toInt(), if (withTime) "{date_short_pretty} {time}" else "{date_short_pretty}", null, null, fallback)
}

// a user element if the value is a user id, plain text otherwise (slack rejects user elements with anything else)
private fun RichTextObjectDsl.safeUser(userId: String?) {
    if (isUserId(userId)) user(userId!!) else text(cleanLine(userId, 40) ?: "unknown", style = TextStyle(code = true))
}

// the manager app with a marketplace link (if we know its id)
private fun RichTextObjectDsl.managerApp(manager: ManagerApp) {
    val name = cleanLine(manager.name, 80)
    val id = manager.id?.takeIf { isAppId(it) }
    when {
        name != null && id != null -> {
            link("$MARKETPLACE_URL$id", name)
            text(" (")
            text(id, style = TextStyle(code = true))
            text(")")
        }
        id != null -> link("$MARKETPLACE_URL$id", id)
        name != null -> text(name, style = TextStyle(bold = true))
        else -> text("an unknown app", style = TextStyle(italic = true))
    }
    text(" ")
    tag("manager app", TagColor.PURPLE)
}

private fun managerLabel(d: AppDetails, managerId: String): String =
    d.managerApp?.takeIf { it.id == managerId }?.name?.let { cleanLine(it, 40) } ?: managerId.take(20)

internal fun orgStatusLabel(status: String) = when (status) {
    "workspace_only" -> "this workspace only"
    "org_installed" -> "installed for the whole organisation"
    "org_ready" -> "can be installed for the whole organisation"
    "org_wide" -> "whole organisation"
    else -> cleanLine(status.replace('_', ' '), 40) ?: "unknown"
}

// the admin user this bot acts as (its decisions are made "in this bot")
private fun authorizedUserId(): String? = runCatching { SharedData.authorizedUserId }.getOrNull()

private fun historyColor(status: String) = when (status.uppercase()) {
    "APPROVED" -> TagColor.GREEN
    "DENIED" -> TagColor.RED
    "PENDING_REVIEW" -> TagColor.YELLOW
    "WITHDRAWN" -> TagColor.BLUE
    else -> TagColor.GRAY
}

internal fun threadUrl(channel: String?, ts: String): String =
    "https://slack.com/archives/${channel ?: Config.SLACK_CHANNEL_REVIEW}/p${ts.replace(".", "")}"

// the same status tag as in the review message and the app home
internal fun RichTextObjectDsl.statusTag(req: InstallRequestRecord) {
    if (req.status == RequestStatus.DENIED && req.resolution == null) {
        tag("Denied automatically", TagColor.RED)
    } else {
        tag(
            SlackWorkflowService.statusLabel(req.status, req.resolution),
            SlackWorkflowService.statusColor(req.status, req.resolution)
        )
    }
}

private fun developerTypeColor(type: String) = when (type.lowercase()) {
    "slack" -> TagColor.GREEN
    "internal" -> TagColor.BLUE
    "third_party" -> TagColor.RED
    else -> TagColor.BROWN
}

private fun scopeEntry(d: AppDetails, scope: ScopeIdentity, old: Boolean, added: Set<Pair<String, String>>): AppInfoEntry = {
    text(scope.name.take(80), style = TextStyle(code = true))
    text(" - ${scope.tokenType.lowercase().take(10)} ")
    when (d.scopeAction(scope)) {
        RuleAction.ALLOW -> tag("allowed", TagColor.GREEN)
        RuleAction.REVIEW -> tag("review", TagColor.YELLOW)
        RuleAction.BLOCK -> tag("blocked", TagColor.RED)
        null -> tag("no rule", TagColor.BLUE)
    }
    if (old) {
        text(" ")
        tag("only in older requests", TagColor.BROWN)
    } else {
        if (d.isOptional(scope)) {
            text(" ")
            tag("optional", TagColor.BLUE)
        }
        if (d.isExcluded(scope)) {
            text(" ")
            tag("not granted", TagColor.BROWN)
        }
        if (scope.key() in added) {
            text(" ")
            tag("new since last approval", TagColor.ORANGE)
        }
    }
    d.scopeDescription(scope)?.let { text("\n$it", style = TextStyle(italic = true)) }
}

internal fun String.isCallbackUrlLabel() = this !in NON_CALLBACK_URL_LABELS

private val NON_CALLBACK_URL_LABELS = setOf("Homepage", "Marketplace", "Support", "Configuration")

// all urls we know of, as (label, url)
internal fun AppDetails.urls(): List<Pair<String, String>> = buildList {
    appUrl?.let { add("Homepage" to it) }
    add("Marketplace" to "$MARKETPLACE_URL$appId")
    marketplace?.profile?.supportUrl?.let { add("Support" to it) }
    marketplace?.profile?.configUrl?.let { add("Configuration" to it) }
    marketplace?.commands.orEmpty().forEach { command ->
        command.url?.let { add("Request URL of ${command.name}" to it) }
    }
    marketplace?.mcpServers.orEmpty().forEach { server ->
        server.url?.let { add("MCP ${server.name}" to it) }
    }
}.distinctBy { it.second }

// whether the url points to one of our own (or slack's) domains, an app should never send requests there.
// urlHost handles the tricks (user info like "https://x@hackclub.com", a trailing dot, upper case, ...)
internal fun isDangerous(url: String): Boolean {
    val host = urlHost(url) ?: return false
    return Constants.DANGEROUS_DOMAINS.any { host == it || host.endsWith(".$it") }
}
