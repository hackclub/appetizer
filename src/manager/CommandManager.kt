package com.fantamomo.slack.approver.manager

import com.fantamomo.slack.approver.data.Config
import com.fantamomo.slack.approver.data.Constants.BULLET
import com.fantamomo.slack.approver.data.Settings
import com.fantamomo.slack.approver.model.InstallRequestRecord
import com.fantamomo.slack.approver.model.RestrictionLevel
import com.fantamomo.slack.approver.model.RuleAction
import com.fantamomo.slack.approver.model.RuleUserTarget
import com.fantamomo.slack.approver.model.ScopeType
import com.fantamomo.slack.approver.model.UserInstalledApps
import com.fantamomo.slack.approver.slack.SlackWorkflowService
import com.fantamomo.slack.approver.slack.appinfo.cleanLine
import com.fantamomo.slack.approver.slack.appinfo.esc
import com.fantamomo.slack.approver.slack.appinfo.formatDate
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory

// handles the slack /app-approver command: team members, settings, review threads and scope restricting (deprecated)
object CommandManager {
    private val logger = LoggerFactory.getLogger(CommandManager::class.java)

    private val USER_ID = Regex("^[UW][A-Z0-9]{2,}$")
    private val USER_MENTION = Regex("^<@([UW][A-Z0-9]+)(?:\\|[^>]*)?>$")
    private val SCOPE = Regex("^[a-zA-Z0-9_.:*-]+$")
    private const val MAX_SCOPE_LENGTH = 40

    private data class ScopeArgs(val scope: String, val type: ScopeType, val review: Boolean)

    suspend fun execute(responseUrl: Url, args: List<String>, userId: String? = null) {
        try {
            val rest = args.drop(1)
            when (args.firstOrNull()?.lowercase()) {
                null, "help" -> SlackWorkflowService.sendHelpMessage(responseUrl)
                "team" -> team(responseUrl, rest)
                "scopes" -> scopes(responseUrl, rest)
                "settings", "setting" -> settings(responseUrl, rest)
                "threads", "thread" -> threads(responseUrl, rest, userId)
                "anchor" -> anchor(responseUrl, rest)
                "user", "apps" -> userApps(responseUrl, rest)
                else -> reply(responseUrl, ":question: Unknown command `${args.first().take(40).replace("`", "'")}`. Use `${Config.SLACK_SLASH_COMMAND} help` to see all commands.")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Error while executing command $args", e)
            reply(responseUrl, ":x: An internal error occurred while executing the command.")
        }
    }

    private const val SETTINGS_USAGE = "Usage: `settings [list]`, `settings get <name>`, `settings set <name> <value>`, `settings reset <name>`"

    private fun describeValue(setting: Settings.Setting): String {
        val value = SettingsManager[setting.name]
        val shown = when {
            value == null -> (setting.default?.let { "`$it` (default)" } ?: "_not set_")
            setting.type == Settings.Type.CHANNEL -> "<#$value>"
            else -> "`$value`"
        }
        return shown
    }

    private suspend fun settings(responseUrl: Url, args: List<String>) {
        when (val subcommand = args.firstOrNull()?.lowercase()) {
            null, "list" -> {
                val text = buildString {
                    append("*Settings* (change them with `${Config.SLACK_SLASH_COMMAND} settings set <name> <value>`):\n")
                    for (setting in Settings.entries.filter { !it.internal }) {
                        append("$BULLET `${setting.name}` [${setting.type.label}] = ${describeValue(setting)}\n")
                        append("      ${setting.description}\n")
                    }
                    val unknown = SettingsManager.entries.filter { (name, _) -> Settings.find(name) == null }
                    if (unknown.isNotEmpty()) {
                        append("\n*Other stored values* (not used by the program):\n")
                        unknown.forEach { (name, value) -> append("$BULLET `$name` = `$value`\n") }
                    }
                }
                reply(responseUrl, text.trim())
            }

            "get" -> {
                val name = args.getOrNull(1) ?: return reply(responseUrl, ":warning: Please provide a setting name. $SETTINGS_USAGE")
                val setting = Settings.find(name)
                if (setting != null) {
                    reply(responseUrl, "`${setting.name}` [${setting.type.label}] = ${describeValue(setting)}\n${setting.description}")
                } else {
                    val value = SettingsManager[name] ?: return reply(responseUrl, ":warning: Setting `$name` does not exist. Use `settings` to see all settings.")
                    reply(responseUrl, "`$name` = `$value` (not a setting the program knows)")
                }
            }

            "set", "add" -> {
                val name = args.getOrNull(1) ?: return reply(responseUrl, ":warning: Please provide a setting name. $SETTINGS_USAGE")
                if (args.size < 3) return reply(responseUrl, ":warning: Please provide a value. $SETTINGS_USAGE")
                val raw = args.drop(2).joinToString(" ")
                val setting = Settings.find(name)
                if (setting?.internal == true) return reply(responseUrl, ":warning: `${setting.name}` is used by the program itself and can not be changed.")
                if (setting == null && name.length > SettingsManager.MAX_SETTINGS_NAME_LENGTH) {
                    return reply(responseUrl, ":warning: Setting names can not be longer than ${SettingsManager.MAX_SETTINGS_NAME_LENGTH} characters.")
                }
                val value = if (setting != null) {
                    Settings.normalize(setting, raw).getOrElse { return reply(responseUrl, ":warning: ${it.message}") }
                } else raw
                if (value.length > SettingsManager.MAX_SETTINGS_VALUE_LENGTH) {
                    return reply(responseUrl, ":warning: Values can not be longer than ${SettingsManager.MAX_SETTINGS_VALUE_LENGTH} characters.")
                }
                val key = setting?.name ?: name
                val existed = key in SettingsManager
                SettingsManager[key] = value
                val warning = if (setting == null) "\n:information_source: `$name` is not a setting the program knows (typo?). Use `settings` to see all settings." else ""
                reply(responseUrl, ":white_check_mark: Setting `$key` ${if (existed) "updated" else "set"} to ${if (setting?.type == Settings.Type.CHANNEL) "<#$value>" else "`$value`"}.$warning${afterSettingChanged(key)}")
            }

            "reset", "delete", "remove", "unset" -> {
                val name = args.getOrNull(1) ?: return reply(responseUrl, ":warning: Please provide a setting name. $SETTINGS_USAGE")
                val setting = Settings.find(name)
                if (setting?.internal == true) return reply(responseUrl, ":warning: `${setting.name}` is used by the program itself and can not be changed.")
                val key = setting?.name ?: name
                if (key.length > SettingsManager.MAX_SETTINGS_NAME_LENGTH || key !in SettingsManager) {
                    return reply(responseUrl, ":information_source: Setting `$key` is not set${setting?.default?.let { ", it already uses the default `$it`" } ?: ""}.")
                }
                SettingsManager.remove(key)
                reply(responseUrl, ":white_check_mark: Setting `$key` was reset${setting?.default?.let { " to the default `$it`" } ?: ""}.${afterSettingChanged(key)}")
            }

            else -> reply(responseUrl, ":question: Unknown argument `${subcommand.take(40).replace("`", "'")}`. $SETTINGS_USAGE")
        }
    }

    // some settings take effect right away, returns a hint for the reply
    private suspend fun afterSettingChanged(name: String): String = when (name) {
        Settings.REVIEW_ANCHOR.name -> if (SettingsManager.bool(Settings.REVIEW_ANCHOR)) {
            ReviewAnchorManager.channelMessagePosted()
            "\nThe anchor message is posted in <#${Config.SLACK_CHANNEL_REVIEW}> in a few seconds." +
                    (if (!SlackScopes.hasBotScope("channels:history") && !SlackScopes.hasBotScope("groups:history"))
                        "\n:warning: Without the bot scopes `channels:history`/`groups:history` (and the message events) the anchor only moves down when this bot posts, and threads are not tracked."
                    else "") +
                    (if (!SlackScopes.hasBotScope("pins:write"))
                        "\n:information_source: Grant the bot scope `pins:write` to pin (highlight) the anchor message."
                    else "")
        } else {
            ReviewAnchorManager.disable()
            "\nThe anchor message was removed."
        }

        Settings.APPROVALS_CHANNEL.name, Settings.APPROVALS_REACTIONS.name, Settings.APPROVALS_ACTOR_POSTS.name -> buildString {
            if (ApprovalsChannelManager.channel() == null) return@buildString
            val missing = buildList {
                if (!SlackScopes.hasBotScope("channels:history") && !SlackScopes.hasBotScope("groups:history")) add("`channels:history`")
                if (SettingsManager.bool(Settings.APPROVALS_REACTIONS) && !SlackScopes.hasBotScope("reactions:write")) add("`reactions:write`")
            }
            if (missing.isNotEmpty()) append("\n:warning: The bot is missing the scopes ${missing.joinToString(", ")}, the feature starts working once the app was reinstalled with them.")
            append("\nMake sure the bot is a member of <#${ApprovalsChannelManager.channel()}>.")
        }

        else -> ""
    }

    private const val THREADS_USAGE = "Usage: `threads [list]`, `threads done <link>`, `threads reopen <link>`"

    private val PERMALINK = Regex("""/archives/([CG][A-Z0-9]+)/p(\d{10})(\d{6})""")
    private val TS = Regex("""^\d{10}\.\d{6}$""")

    // a thread as a permalink (with < > from slack) or as a ts, returns channel and ts of the thread start
    internal fun parseThreadReference(arg: String, defaultChannel: String): Pair<String, String>? {
        val value = arg.trim().removePrefix("<").removeSuffix(">").substringBefore('|')
        // a link to a reply contains the ts of the thread
        Regex("""thread_ts=(\d{10}\.\d{6})""").find(value)?.let { match ->
            val channel = PERMALINK.find(value)?.groupValues?.get(1) ?: defaultChannel
            return channel to match.groupValues[1]
        }
        PERMALINK.find(value)?.let { return it.groupValues[1] to "${it.groupValues[2]}.${it.groupValues[3]}" }
        if (TS.matches(value)) return defaultChannel to value
        return null
    }

    private suspend fun threads(url: Url, args: List<String>, userId: String?) {
        val channel = Config.SLACK_CHANNEL_REVIEW
        when (val subcommand = args.firstOrNull()?.lowercase()) {
            null, "list" -> {
                val threads = ReviewAnchorManager.openThreads(channel)
                if (threads.isEmpty()) return reply(url, ":tada: There are no open threads in <#$channel>.")
                val text = "*Open threads in <#$channel> (${threads.size}):*\n" + threads.joinToString("\n") { thread ->
                    "$BULLET <${SlackManager.permalink(thread.channel, thread.ts)}|${thread.excerpt.replace("|", "¦").replace(">", "›")}>"
                } + "\nThreads are done automatically after ${ReviewAnchorManager.AUTO_FINISH_AFTER.inWholeDays} days without a reply."
                reply(url, text)
            }

            "done", "finish", "close", "reopen", "open", "track" -> {
                val reference = args.getOrNull(1)?.let { parseThreadReference(it, channel) }
                    ?: return reply(url, ":warning: Please provide a link to the thread (or its ts). $THREADS_USAGE")
                val (threadChannel, ts) = reference
                if (threadChannel != channel) return reply(url, ":warning: Only threads in <#$channel> are tracked.")
                val by = userId ?: "COMMAND"
                if (subcommand in setOf("done", "finish", "close")) {
                    if (ReviewAnchorManager.finishThread(threadChannel, ts, by)) reply(url, ":white_check_mark: The thread is done, it is no longer shown in the anchor message.")
                    else reply(url, ":information_source: This thread is not open (it is not tracked or already done).")
                } else {
                    if (ReviewAnchorManager.reopenThread(threadChannel, ts, userId)) reply(url, ":white_check_mark: The thread is open and shown in the anchor message.")
                    else reply(url, ":information_source: This thread is already open.")
                }
            }

            else -> reply(url, ":question: Unknown argument `${subcommand.take(40).replace("`", "'")}`. $THREADS_USAGE")
        }
    }

    private suspend fun anchor(url: Url, args: List<String>) {
        when (args.firstOrNull()?.lowercase()) {
            null, "refresh", "repost" -> {
                if (!ReviewAnchorManager.isEnabled()) {
                    return reply(url, ":information_source: The anchor message is disabled. Enable it with `${Config.SLACK_SLASH_COMMAND} settings set ${Settings.REVIEW_ANCHOR.name} true`.")
                }
                ReviewAnchorManager.channelMessagePosted()
                reply(url, ":white_check_mark: The anchor message is posted again in a few seconds.")
            }

            else -> reply(url, ":question: Usage: `anchor [refresh]`")
        }
    }

    private const val MAX_USER_REQUESTS = 500

    // all apps the user requested (our database), installed (admin.apps.installed.list with user_id, asked now) and
    // authorized (the marketplace pages, see UserAppsIndex)
    private suspend fun userApps(url: Url, args: List<String>) {
        val target = parseUser(args.firstOrNull()) ?: return reply(url, "$USER_USAGE Usage: `user <user>`")
        val requests = InstallRequestRepository.getUserRequests(target, limit = MAX_USER_REQUESTS)
        val installed = try {
            AppDirectoryManager.installedAppsForUser(target)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Could not load the installed apps of {}", target, e)
            null
        }
        val sections = userAppsSections(
            userId = target,
            requests = requests,
            requestLimitReached = requests.size >= MAX_USER_REQUESTS,
            installed = installed,
            installedAvailable = AppDirectoryManager.canListInstalled(),
            authorizations = UserAppsIndex.authorizationsOf(target),
            index = if (UserAppsIndex.canBeUsed()) UserAppsIndex.status() else null,
            appName = { AppDirectoryManager.installedApp(it)?.name },
        )
        SlackManager.sendEphemeral(url) {
            for (text in sections) section { markdownText(text) }
        }
    }

    // Slack allows 50 blocks in a message and 3000 characters in a section
    private const val MAX_SECTIONS = 45
    private const val MAX_SECTION_LENGTH = 2900

    // the text of the reply to `user <user>`, one entry per section block. Pure, so it can be tested
    internal fun userAppsSections(
        userId: String,
        requests: List<InstallRequestRecord>,
        requestLimitReached: Boolean,
        installed: UserInstalledApps?,
        installedAvailable: Boolean,
        authorizations: List<UserAppsIndex.Authorization>,
        index: UserAppsIndex.Status?,
        appName: (String) -> String?,
    ): List<String> {
        fun name(appId: String, known: String?): String =
            cleanLine(known ?: appName(appId))?.let { "*${esc(it)}*" } ?: "_unknown app_"

        val lines = mutableListOf<String>()
        lines += "*Apps of <@$userId>*"

        // ---- requested ----
        val byApp = requests.groupBy { it.appId } // newest request first, the order of the map follows it
        lines += ""
        lines += "*Requested (${byApp.size} app${if (byApp.size == 1) "" else "s"}, ${requests.size} request${if (requests.size == 1) "" else "s"}${if (requestLimitReached) ", only the newest $MAX_USER_REQUESTS" else ""}):*"
        if (byApp.isEmpty()) lines += "_No requests._"
        for ((appId, appRequests) in byApp) {
            val latest = appRequests.first()
            val status = ":${SlackWorkflowService.statusEmoji(latest.status)}: ${SlackWorkflowService.statusLabel(latest.status, latest.resolution)}"
            val more = if (appRequests.size > 1) " (${appRequests.size} requests)" else ""
            lines += "$BULLET ${name(appId, latest.appName)} `$appId`: $status, ${formatDate(latest.requestedAt)}$more"
        }

        // ---- installed / authorized ----
        val installedById = installed?.apps.orEmpty().associateBy { it.id }
        val authorizedById = authorizations.associateBy { it.appId }
        val ids = (authorizations.map { it.appId } + installedById.keys).distinct()
        lines += ""
        lines += "*Installed / authorized (${ids.size} app${if (ids.size == 1) "" else "s"}):*"
        if (ids.isEmpty()) lines += "_None found._"
        for (appId in ids) {
            val tags = buildList {
                if (appId in installedById) add("installed")
                authorizedById[appId]?.let { auth -> add("authorized" + (auth.date?.let { " ${formatDate(it)}" } ?: "")) }
                if (appId in byApp) add("requested")
            }
            val known = installedById[appId]?.name ?: byApp[appId]?.first()?.appName
            lines += "$BULLET ${name(appId, known)} `$appId`: ${tags.joinToString(", ")}"
        }

        // ---- where the data comes from ----
        lines += ""
        lines += when {
            !installedAvailable -> ":information_source: Installed apps need the client tokens, they are not configured (or not valid)."
            installed == null -> ":warning: Slack's list of the apps the user installed could not be loaded."
            !installed.complete -> ":warning: Slack's list of the apps the user installed could only be loaded partly."
            else -> ":information_source: _installed_ comes from Slack (just now)."
        }
        lines += when {
            index == null -> ":information_source: Authorizations need the client tokens, they are not configured (or not valid)."
            index.total == 0 ->
                ":hourglass_flowing_sand: _authorized_ comes from the marketplace pages, the list of installed apps is not loaded yet (a few minutes after startup)."
            index.checked < index.total ->
                ":hourglass_flowing_sand: _authorized_ comes from the marketplace pages, ${index.checked} of ${index.total} installed apps are read so far" +
                        (if (index.running) " (still reading)" else "") + ", so apps can be missing."
            else -> ":information_source: _authorized_ comes from the marketplace pages of all ${index.total} installed apps" +
                    (index.oldestCheck?.let { ", the oldest was read ${formatDate(it.epochSeconds, withTime = true)}" } ?: "") + "."
        }

        // ---- split into sections ----
        val sections = mutableListOf<String>()
        val current = StringBuilder()
        var left = lines.size
        for (line in lines) {
            if (current.isNotEmpty() && current.length + line.length + 1 > MAX_SECTION_LENGTH) {
                if (sections.size == MAX_SECTIONS - 1) {
                    current.append("\n_…and $left more lines, the message is too long._")
                    break
                }
                sections += current.toString()
                current.clear()
            }
            if (current.isNotEmpty()) current.append('\n')
            current.append(line.take(MAX_SECTION_LENGTH))
            left--
        }
        if (current.isNotEmpty()) sections += current.toString()
        // a section can not be empty, blank lines at the start of one are dropped
        return sections.map { it.trim('\n').ifEmpty { " " } }
    }

    private suspend fun team(url: Url, args: List<String>) {
        when (args.firstOrNull()?.lowercase()) {
            null, "list" -> {
                val members = InstallRequestRepository.getTeamMembers()
                if (members.isEmpty()) {
                    reply(url, ":busts_in_silhouette: There are no team members yet.")
                } else {
                    reply(url, "*Team members (${members.size}):*\n" + members.joinToString("\n") { "$BULLET <@$it>" })
                }
            }

            "add" -> {
                val member = parseUser(args.getOrNull(1)) ?: return reply(url, USER_USAGE)
                if (InstallRequestRepository.addTeamMember(member)) {
                    reply(url, ":white_check_mark: <@$member> was added to the team.")
                } else {
                    reply(url, ":information_source: <@$member> is already a team member.")
                }
            }

            "remove" -> {
                val member = parseUser(args.getOrNull(1)) ?: return reply(url, USER_USAGE)
                if (InstallRequestRepository.removeTeamMember(member)) {
                    reply(url, ":white_check_mark: <@$member> was removed from the team.")
                } else {
                    reply(url, ":information_source: <@$member> is not a team member.")
                }
            }

            else -> reply(url, ":question: Usage: `team [list]`, `team add <user>`, `team remove <user>`")
        }
    }

    private const val USER_USAGE =
        ":warning: Please provide a user, either as a mention (`@user`) or as a user ID (`U123ABC`)."

    private fun parseUser(arg: String?): String? {
        if (arg == null) return null
        USER_MENTION.matchEntire(arg)?.let { return it.groupValues[1] }
        return arg.takeIf { USER_ID.matches(it) }
    }

    private suspend fun scopes(url: Url, args: List<String>) {
        val rest = args.drop(1)
        when (args.firstOrNull()?.lowercase()) {
            null, "list" -> listScopes(url)
            "allow" -> setScope(url, rest, RestrictionLevel.ALLOWED, allowReview = false)
            "allow-unverified" -> setScope(url, rest, RestrictionLevel.ALLOWED_FOR_UNVERIFIED, allowReview = false)
            "restrict" -> setScope(url, rest, RestrictionLevel.RESTRICTED, allowReview = true)
            "reset" -> resetScope(url, rest)
            else -> SlackWorkflowService.sendUnknownArgMessage(url)
        }
    }

    private suspend fun listScopes(url: Url) {
        val rules = InstallRequestRepository.getScopeRules()
        if (rules.isEmpty()) {
            reply(url, ":information_source: No scope rules configured yet.")
            return
        }
        val text = buildString {
            append("*Scope Rules (${rules.size}):*\n")
            for ((id, pattern, action, userTarget, scopeType, enabled) in rules) {
                val statusBadge = if (enabled) ":white_check_mark:" else ":double_vertical_bar:"
                val actionBadge = when (action) {
                    RuleAction.ALLOW -> "*ALLOW*"
                    RuleAction.REVIEW -> "*REVIEW*"
                    RuleAction.BLOCK -> "*BLOCK*"
                }
                val targetLabel = when (userTarget) {
                    RuleUserTarget.ALL -> "Everyone"
                    RuleUserTarget.VERIFIED -> "Verified Users"
                    RuleUserTarget.UNVERIFIED -> "Unverified Users"
                }
                append("$BULLET $statusBadge `#$id` `$pattern` [$scopeType] → $actionBadge for *$targetLabel*\n")
            }
        }
        reply(url, text.trim())
    }

    private suspend fun setScope(url: Url, args: List<String>, level: RestrictionLevel, allowReview: Boolean) {
        val parsed = parseScopeArgs(args, allowReview) ?: return reply(url, SCOPE_USAGE)
        InstallRequestRepository.setScope(parsed.scope, level, parsed.type, parsed.review)
        val what = when (level) {
            RestrictionLevel.ALLOWED -> "allowed"
            RestrictionLevel.ALLOWED_FOR_UNVERIFIED -> "allowed for unverified users"
            RestrictionLevel.RESTRICTED -> if (parsed.review) "restricted (sent to review)" else "restricted (declined)"
        }
        reply(url, ":white_check_mark: `${parsed.scope}` [${parsed.type}] is now $what.")
    }

    private suspend fun resetScope(url: Url, args: List<String>) {
        val parsed = parseScopeArgs(args, allowReview = false) ?: return reply(url, SCOPE_USAGE)
        val removed = InstallRequestRepository.resetScope(parsed.scope, parsed.type)
        if (removed > 0) {
            reply(url, ":white_check_mark: Configuration for `${parsed.scope}` [${parsed.type}] was reset.")
        } else {
            reply(url, ":information_source: No configuration found for `${parsed.scope}` [${parsed.type}].")
        }
    }

    private const val SCOPE_USAGE =
        ":warning: Invalid arguments. Use `help` to see the correct usage."

    private fun parseScopeArgs(args: List<String>, allowReview: Boolean): ScopeArgs? {
        val scope = args.firstOrNull() ?: return null
        if (scope.length > MAX_SCOPE_LENGTH || !SCOPE.matches(scope)) return null

        var type: ScopeType? = null
        var review: Boolean? = null
        for (arg in args.drop(1)) {
            val t = ScopeType.entries.find { it.name.equals(arg, ignoreCase = true) }
            val r = arg.lowercase().toBooleanStrictOrNull()
            when {
                t != null && type == null -> type = t
                r != null && allowReview && review == null -> review = r
                else -> return null
            }
        }
        return ScopeArgs(scope, type ?: ScopeType.BOTH, review ?: false)
    }

    private suspend fun reply(url: Url, text: String) {
        SlackManager.sendEphemeral(url) {
            section {
                markdownText(text.take(3000))
            }
        }
    }
}