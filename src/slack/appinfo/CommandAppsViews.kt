package com.fantamomo.slack.approver.slack.appinfo

import com.fantamomo.slack.approver.manager.CommandOwnerRow
import com.fantamomo.slack.approver.manager.CommandOwnerSource
import com.fantamomo.slack.approver.manager.CommandOwnership
import com.fantamomo.slack.approver.utils.blockkit.TagColor
import com.fantamomo.slack.approver.utils.blockkit.TextStyle
import com.fantamomo.slack.approver.utils.blockkit.tag
import com.google.gson.JsonObject
import com.slack.api.model.block.LayoutBlock
import com.slack.api.model.kotlin_extension.block.dsl.LayoutBlockDsl
import com.slack.api.model.kotlin_extension.block.element.ListStyle
import com.slack.api.model.kotlin_extension.block.element.RichTextSectionElementBuilder
import com.slack.api.model.kotlin_extension.block.withBlocks

// everything known about the apps of one slash command (see AppCommandManager.registrations)
data class CommandApps(
    val command: String,
    val registrations: CommandOwnership.Registrations,
    // app id -> name (installed apps snapshot, otherwise the newest request)
    val names: Map<String, String>,
    // null if the installed apps are unknown (no client tokens or not synced yet)
    val installed: Set<String>?,
    // true if the owner is a built-in Slack command
    val ownerIsCore: Boolean,
    // unix seconds
    val collectedAt: Long,
)

// the modal of "/app-approver command </command>"
object CommandAppsViews {
    const val CALLBACK = "command_apps_view"
    const val ACTION_APP_INFO = "command_apps_app_info"

    private const val TITLE = "Slash Command"

    // per list, so the view stays below Slack's limits
    private const val MAX_ITEMS = 40

    // Slack allows 100 options in a select
    private const val MAX_OPTIONS = 100

    fun loadingModal(command: String): JsonObject = AppInfoViews.modal(
        title = TITLE,
        blocks = blocks {
            richText {
                richTextSection {
                    text(":hourglass_flowing_sand: Collecting all apps which registered ")
                    text(command, style = TextStyle(code = true))
                    text("…")
                }
            }
        },
    )

    fun mainModal(d: CommandApps): JsonObject {
        val r = d.registrations
        val blocks = blocks {
            header { text("Apps with ${d.command}".take(150), true) }

            richText {
                richTextSection { text("Currently receives the command", style = TextStyle(bold = true)) }
                val owner = r.owner
                when {
                    owner == null -> richTextSection {
                        text("No app owns this command right now.", style = TextStyle(italic = true))
                    }

                    d.ownerIsCore -> richTextSection {
                        text("Slack itself", style = TextStyle(bold = true))
                        text(" (built-in command) ")
                        tag("core", TagColor.GRAY)
                    }

                    else -> richTextList {
                        style(ListStyle.BULLET)
                        elements { richTextSection { entry(d, owner, current = true) } }
                    }
                }
            }

            list(
                d, r.alsoActive,
                "Also marked as active (${r.alsoActive.size})",
                null,
            )
            list(
                d, r.previous,
                "Previously registered (${r.previous.size})",
                "Apps which owned the command before. They removed it, were uninstalled or another app was installed later with the same command.",
            )
            list(
                d, r.requested,
                "Requested with this command (${r.requested.size})",
                "Apps which had the command in an install request, but never owned it as far as we know.",
            )

            if (r.isEmpty) {
                section { markdownText("_Nothing is known about this command. Either no app ever registered it, or it was registered before the bot started to track commands._") }
            }

            val apps = (listOfNotNull(r.owner?.takeIf { !d.ownerIsCore }) + r.alsoActive + r.previous + r.requested)
                .map { it.app }
                .filter { isAppId(it) }
                .distinct()
            if (apps.isNotEmpty()) {
                divider()
                actions {
                    staticSelect {
                        actionId(ACTION_APP_INFO)
                        placeholder(if (apps.size > MAX_OPTIONS) "App info (first $MAX_OPTIONS)" else "App info…")
                        options {
                            for (appId in apps.take(MAX_OPTIONS)) option {
                                val label = d.names[appId]?.let { "$it ($appId)" } ?: appId
                                plainText(if (label.length > 75) label.take(74) + "…" else label)
                                value(appId)
                            }
                        }
                    }
                }
            }

            context {
                markdownText(
                    listOfNotNull(
                        "Slash commands are not namespaced: if several apps register the same command, the app installed most recently receives it.",
                        "The owner comes from Slack's command list and the live `commands_changed` events, the requested apps from the install requests.",
                        if (d.installed == null) ":information_source: Whether an app is still installed is unknown (needs the client tokens)." else null,
                        "Collected ${formatDate(d.collectedAt, withTime = true)}",
                    ).joinToString("\n")
                )
            }
        }

        return AppInfoViews.modal(title = TITLE, callbackId = CALLBACK, metadata = d.command, blocks = blocks)
    }

    private fun LayoutBlockDsl.list(d: CommandApps, rows: List<CommandOwnerRow>, title: String, hint: String?) {
        if (rows.isEmpty()) return
        divider()
        richText {
            richTextSection { text(title, style = TextStyle(bold = true)) }
            richTextList {
                style(ListStyle.BULLET)
                elements { for (row in rows.take(MAX_ITEMS)) richTextSection { entry(d, row, current = false) } }
            }
            if (rows.size > MAX_ITEMS) richTextSection {
                text("…and ${rows.size - MAX_ITEMS} more", style = TextStyle(italic = true))
            }
        }
        hint?.let { context { markdownText(it) } }
    }

    private fun RichTextSectionElementBuilder.entry(d: CommandApps, row: CommandOwnerRow, current: Boolean) {
        val name = d.names[row.app]
        text(name?.take(80) ?: "unknown app", style = TextStyle(bold = name != null, italic = name == null))
        text(" ")
        text(row.app, style = TextStyle(code = true))
        when (d.installed?.contains(row.app)) {
            true -> {
                text(" ")
                tag("installed", TagColor.GREEN)
            }

            false -> {
                text(" ")
                tag("not installed", TagColor.RED)
            }

            null -> {}
        }
        if (current && row.source == CommandOwnerSource.EVENT) {
            text(" ")
            tag("confirmed by event", TagColor.BLUE)
        }
        row.updatedAt?.let {
            text(if (current) " since " else if (row.source == CommandOwnerSource.INDEX) " seen " else " until ")
            date(it.epochSeconds, withTime = true)
        }
    }

    private fun blocks(builder: LayoutBlockDsl.() -> Unit): List<LayoutBlock> = withBlocks(builder)
}
