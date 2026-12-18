package com.fantamomo.slack.approver.slack.appinfo

import com.fantamomo.slack.approver.data.Constants.BULLET
import com.fantamomo.slack.approver.manager.UserAppsIndex
import com.fantamomo.slack.approver.model.InstallRequestRecord
import com.fantamomo.slack.approver.model.RequestStatus
import com.fantamomo.slack.approver.model.UserInstalledApps
import com.fantamomo.slack.approver.utils.blockkit.TagColor
import com.fantamomo.slack.approver.utils.blockkit.TextStyle
import com.fantamomo.slack.approver.utils.blockkit.tag
import com.google.gson.JsonObject
import com.slack.api.model.block.LayoutBlock
import com.slack.api.model.kotlin_extension.block.ActionsBlockBuilder
import com.slack.api.model.kotlin_extension.block.dsl.LayoutBlockDsl
import com.slack.api.model.kotlin_extension.block.element.ListStyle
import com.slack.api.model.kotlin_extension.block.element.RichTextSectionElementBuilder
import com.slack.api.model.kotlin_extension.block.withBlocks

// everything known about the apps of one user: the requests in our database, the apps Slack says the user installed
// (admin.apps.installed.list with user_id) and the apps the user authorized (the marketplace pages, see UserAppsIndex)
data class UserApps(
    val userId: String,
    // newest first
    val requests: List<InstallRequestRecord>,
    val requestLimitReached: Boolean,
    // null if Slack's list could not be loaded (or the client tokens are missing)
    val installed: UserInstalledApps?,
    val installedAvailable: Boolean,
    val authorizations: List<UserAppsIndex.Authorization>,
    // null if the index can not be used (no client tokens)
    val index: UserAppsIndex.Status?,
    // names of apps that are only known by id (from the installed apps snapshot)
    val knownNames: Map<String, String>,
    // unix seconds
    val collectedAt: Long,
) {
    // one app the user requested, the newest request decides the status
    data class RequestedApp(val appId: String, val name: String?, val latest: InstallRequestRecord, val count: Int)

    // one app the user installed or authorized
    data class OwnedApp(
        val appId: String,
        val name: String?,
        val installed: Boolean,
        val authorized: Boolean,
        val authorizedAt: Long?,
        val requested: Boolean,
    )

    val requestedApps: List<RequestedApp> by lazy {
        // the order of the map follows the requests, so the app with the newest request is first
        requests.groupBy { it.appId }.map { (appId, appRequests) ->
            val latest = appRequests.first()
            RequestedApp(appId, cleanLine(latest.appName) ?: knownNames[appId], latest, appRequests.size)
        }
    }

    val ownedApps: List<OwnedApp> by lazy {
        val installedById = installed?.apps.orEmpty().associateBy { it.id }
        val authorizedById = authorizations.associateBy { it.appId }
        val requestedById = requestedApps.associateBy { it.appId }
        (authorizations.map { it.appId } + installedById.keys).distinct().map { appId ->
            OwnedApp(
                appId = appId,
                name = cleanLine(installedById[appId]?.name) ?: requestedById[appId]?.name ?: knownNames[appId],
                installed = appId in installedById,
                authorized = appId in authorizedById,
                authorizedAt = authorizedById[appId]?.date,
                requested = appId in requestedById,
            )
        }
    }

    // every app of the user (installed / authorized first), for the "App info" menu
    val allApps: List<Pair<String, String?>> by lazy {
        (ownedApps.map { it.appId to it.name } + requestedApps.map { it.appId to it.name }).distinctBy { it.first }
    }
}

// one entry of a user apps list: the app it belongs to (for the "App info" menu) and how it is rendered
class UserAppsItem(val appId: String, val name: String?, val render: RichTextSectionElementBuilder.() -> Unit)

// the lists of the user apps modal, each one is shown in its own (paginated) modal
enum class UserAppsDetail(val title: String, val buttonLabel: String) {
    OWNED("Installed / authorized", "Installed / authorized") {
        override fun items(d: UserApps) = d.ownedApps.map { app ->
            UserAppsItem(app.appId, app.name) {
                appName(app.appId, app.name)
                if (app.installed) {
                    text(" ")
                    tag("installed", TagColor.GREEN)
                }
                if (app.authorized) {
                    text(" ")
                    tag("authorized", TagColor.BLUE)
                    app.authorizedAt?.let {
                        text(" on ")
                        date(it)
                    }
                }
                if (app.requested) {
                    text(" ")
                    tag("requested", TagColor.PURPLE)
                }
            }
        }
    },
    REQUESTED("Requested apps", "Requested apps") {
        override fun items(d: UserApps) = d.requestedApps.map { app ->
            UserAppsItem(app.appId, app.name) {
                appName(app.appId, app.name)
                text(" ")
                statusTag(app.latest)
                text(" on ")
                date(app.latest.requestedAt)
                if (app.count > 1) text(" (${app.count} requests)")
            }
        }
    },
    REQUESTS("Requests", "All requests") {
        override fun items(d: UserApps) = d.requests.map { req ->
            val name = cleanLine(req.appName) ?: d.knownNames[req.appId]
            UserAppsItem(req.appId, name) {
                appName(req.appId, name)
                text(" ")
                statusTag(req)
                text(" on ")
                date(req.requestedAt)
                text("\n")
                text(req.requestId, style = TextStyle(code = true))
                req.reviewMessageTs?.let {
                    text(" - ")
                    link(threadUrl(req.reviewChannelId, it), "View Thread")
                }
                cleanLine(req.message, 150)?.let { text("\n“$it”", style = TextStyle(italic = true)) }
            }
        }

        override fun footer(d: UserApps): String? =
            if (d.requestLimitReached) "Only the newest ${d.requests.size} requests are shown." else null
    };

    abstract fun items(d: UserApps): List<UserAppsItem>

    open fun footer(d: UserApps): String? = null
}

private fun RichTextSectionElementBuilder.appName(appId: String, name: String?) {
    text(name?.take(80) ?: "unknown app", style = TextStyle(bold = name != null, italic = name == null))
    text(" ")
    text(appId, style = TextStyle(code = true))
}

object UserAppsViews {
    const val CALLBACK_MAIN = "user_apps_view"
    const val CALLBACK_DETAIL = "user_apps_detail_view"
    const val ACTION_DETAIL = "user_apps_detail"
    const val ACTION_PAGE = "user_apps_page"
    const val ACTION_APP_INFO = "user_apps_app_info"

    private const val TITLE = "User Apps"
    private const val INLINE_PREVIEW = 5
    const val ITEMS_PER_PAGE = 20

    // Slack allows 100 options in a select
    private const val MAX_OPTIONS = 100

    fun loadingModal(userId: String): JsonObject = AppInfoViews.modal(
        title = TITLE,
        blocks = blocks {
            richText {
                richTextSection {
                    text(":hourglass_flowing_sand: Collecting the apps of ")
                    user(userId)
                    text(": the requests from the database, the installed apps from Slack and the authorizations " +
                            "from the marketplace index. Slack can take a few seconds.")
                }
            }
        },
    )

    fun mainModal(d: UserApps): JsonObject {
        val owned = UserAppsDetail.OWNED.items(d)
        val requested = UserAppsDetail.REQUESTED.items(d)

        val blocks = blocks {
            header { text("Apps of a user", true) }
            richText {
                richTextSection {
                    text("User: ", style = TextStyle(bold = true))
                    user(d.userId)
                    text("\nInstalled: ", style = TextStyle(bold = true))
                    when {
                        d.installed == null -> text("unknown", style = TextStyle(italic = true))
                        else -> text(plural(d.installed.apps.size, "app") + if (d.installed.complete) "" else " (incomplete)")
                    }
                    text("\nAuthorized: ", style = TextStyle(bold = true))
                    if (d.index == null) text("unknown", style = TextStyle(italic = true))
                    else text(plural(d.authorizations.size, "app"))
                    text("\nRequested: ", style = TextStyle(bold = true))
                    text("${plural(d.requestedApps.size, "app")} in ${plural(d.requests.size, "request")}")
                    val byStatus = d.requestedApps.groupingBy { it.latest.status }.eachCount()
                    for ((status, color) in STATUS_COLORS) {
                        val count = byStatus[status] ?: continue
                        text(" ")
                        tag("$count ${STATUS_LABELS.getValue(status)}", color)
                    }
                }
            }

            preview(d, UserAppsDetail.OWNED, owned, "No installed or authorized apps found.")
            preview(d, UserAppsDetail.REQUESTED, requested, "No requests.")

            divider()
            actions {
                for ((detail, count) in listOf(
                    UserAppsDetail.OWNED to owned.size,
                    UserAppsDetail.REQUESTED to requested.size,
                    UserAppsDetail.REQUESTS to d.requests.size,
                )) {
                    if (count == 0) continue
                    button {
                        text("${detail.buttonLabel} ($count)", true)
                        actionId("${ACTION_DETAIL}_${detail.name.lowercase()}")
                        value(detail.name)
                    }
                }
                appInfoSelect(d.allApps)
            }
            context { markdownText(sourceNotes(d).joinToString("\n").take(3000)) }
        }

        return AppInfoViews.modal(
            title = TITLE,
            callbackId = CALLBACK_MAIN,
            metadata = d.userId,
            blocks = blocks,
        )
    }

    fun detailModal(d: UserApps, detail: UserAppsDetail, requestedPage: Int): JsonObject {
        val items = detail.items(d)
        val pageCount = ((items.size + ITEMS_PER_PAGE - 1) / ITEMS_PER_PAGE).coerceAtLeast(1)
        val page = requestedPage.coerceIn(0, pageCount - 1)
        val pageItems = items.drop(page * ITEMS_PER_PAGE).take(ITEMS_PER_PAGE)

        val blocks = blocks {
            richText {
                richTextSection {
                    text(detail.title, style = TextStyle(bold = true))
                    text(" of ")
                    user(d.userId)
                    text(" (${items.size})")
                }
                if (pageItems.isEmpty()) {
                    richTextSection { text("\nNothing to show.", style = TextStyle(italic = true)) }
                } else {
                    richTextList {
                        style(ListStyle.BULLET)
                        elements { for (item in pageItems) richTextSection(item.render) }
                    }
                }
            }
            val footer = listOfNotNull(
                detail.footer(d),
                if (pageCount > 1) "Page ${page + 1} of $pageCount" else null
            )
            if (footer.isNotEmpty()) context { markdownText(footer.joinToString(" $BULLET ")) }
            val pageApps = pageItems.map { it.appId to it.name }.distinctBy { it.first }
            if (pageCount > 1 || pageApps.isNotEmpty()) {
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
                    appInfoSelect(pageApps)
                }
            }
        }

        return AppInfoViews.modal(
            title = detail.title,
            callbackId = CALLBACK_DETAIL,
            metadata = d.userId,
            blocks = blocks,
            close = "Back",
        )
    }

    // ---- helpers ----

    private val STATUS_COLORS = listOf(
        RequestStatus.PENDING_REVIEW to TagColor.YELLOW,
        RequestStatus.APPROVED to TagColor.GREEN,
        RequestStatus.DENIED to TagColor.RED,
    )
    private val STATUS_LABELS = mapOf(
        RequestStatus.PENDING_REVIEW to "pending",
        RequestStatus.APPROVED to "approved",
        RequestStatus.DENIED to "denied",
    )

    private fun LayoutBlockDsl.preview(d: UserApps, detail: UserAppsDetail, items: List<UserAppsItem>, empty: String) {
        divider()
        richText {
            richTextSection { text("${detail.title} (${items.size})", style = TextStyle(bold = true)) }
            if (items.isEmpty()) {
                richTextSection { text(empty, style = TextStyle(italic = true)) }
            } else {
                richTextList {
                    style(ListStyle.BULLET)
                    elements { for (item in items.take(INLINE_PREVIEW)) richTextSection(item.render) }
                }
                if (items.size > INLINE_PREVIEW) {
                    richTextSection {
                        text("…and ${items.size - INLINE_PREVIEW} more", style = TextStyle(italic = true))
                    }
                }
            }
        }
        detail.footer(d)?.let { context { markdownText(it) } }
    }

    // a menu which opens the app info modal of the selected app
    private fun ActionsBlockBuilder.appInfoSelect(apps: List<Pair<String, String?>>) {
        if (apps.isEmpty()) return
        staticSelect {
            actionId(ACTION_APP_INFO)
            placeholder(if (apps.size > MAX_OPTIONS) "App info (first $MAX_OPTIONS)" else "App info…")
            options {
                for ([appId, name] in apps.take(MAX_OPTIONS)) {
                    option {
                        val label = name?.let { "$it ($appId)" } ?: appId
                        plainText(if (label.length > 75) label.take(74) + "…" else label)
                        value(appId)
                    }
                }
            }
        }
    }

    // where the data comes from, and how complete it is
    internal fun sourceNotes(d: UserApps): List<String> = buildList {
        add(
            when {
                !d.installedAvailable -> ":information_source: Installed apps need the client tokens, they are not configured (or not valid)."
                d.installed == null -> ":warning: Slack's list of the apps the user installed could not be loaded."
                !d.installed.complete -> ":warning: Slack's list of the apps the user installed could only be loaded partly."
                else -> ":information_source: _installed_ comes from Slack."
            }
        )
        val index = d.index
        add(
            when {
                index == null -> ":information_source: Authorizations need the client tokens, they are not configured (or not valid)."
                index.total == 0 ->
                    ":hourglass_flowing_sand: _authorized_ comes from the marketplace pages, the list of installed apps is not loaded yet (a few minutes after startup)."
                index.checked < index.total ->
                    ":hourglass_flowing_sand: _authorized_ comes from the marketplace pages, ${index.checked} of ${index.total} installed apps are read so far" +
                            (if (index.running) " (still reading)" else "") + ", so apps can be missing."
                else -> ":information_source: _authorized_ comes from the marketplace pages of all ${index.total} installed apps" +
                        (index.oldestCheck?.let { ", the oldest was read ${formatDate(it.epochSeconds, withTime = true)}" } ?: "") + "."
            }
        )
        if (d.requestLimitReached) add(":information_source: Only the newest ${d.requests.size} requests are loaded.")
        add("Collected ${formatDate(d.collectedAt, withTime = true)}")
    }

    private fun plural(count: Int, word: String) = "$count $word${if (count == 1) "" else "s"}"

    private fun blocks(builder: LayoutBlockDsl.() -> Unit): List<LayoutBlock> = withBlocks(builder)
}
