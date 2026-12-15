package com.fantamomo.slack.approver.slack.appinfo

import com.fantamomo.slack.approver.model.AppDevelopmentType
import com.fantamomo.slack.approver.model.AppRestrictionType
import com.fantamomo.slack.approver.model.OrgDecisionStatus
import com.fantamomo.slack.approver.model.RequestStatus
import com.fantamomo.slack.approver.model.RuleAction
import com.fantamomo.slack.approver.utils.blockkit.TagColor

// how important a check is, decides the order and the color of the tag
enum class CheckLevel(val label: String, val color: TagColor) {
    DANGER("danger", TagColor.RED),
    WARNING("warning", TagColor.ORANGE),
    INFO("info", TagColor.BLUE),
}

// something a reviewer should know about the app, e.g. "the app was renamed"
data class AppCheck(val id: String, val level: CheckLevel, val text: String)

// Things which are easy to miss when looking at all the details, but matter when deciding about an app.
// All of them are hints, none of them changes a decision.
//
// To add a new check, add it here (with a unique id, the ids are used in tests).
object AppChecks {
    private const val DAY = 24 * 60 * 60L

    private const val PENDING_TOO_LONG_DAYS = 7
    private const val MANY_REQUESTERS = 5
    private const val MANY_CHANNELS = 100
    private const val MONITOR_STALE_DAYS = 3

    // words in app names which pretend to be something official
    private val OFFICIAL_WORDS = listOf("slackbot", "slack bot", "slack admin", "workspace admin", "official", "verification", "security team")

    fun of(d: AppDetails, nowSeconds: Long = System.currentTimeMillis() / 1000): List<AppCheck> = buildList {
        val info = d.marketplace?.info
        val latest = d.latestRequest

        if (d.isSelf) {
            add(AppCheck("self", CheckLevel.INFO, "This is the approver bot itself, it can not be restricted or uninstalled from here."))
        }

        // ---- policy ----
        if (d.restriction?.type == AppRestrictionType.PERMANENT && info?.isInstalled == true) {
            add(AppCheck("restricted_but_installed", CheckLevel.DANGER, "The app is restricted here, but Slack says it is still installed."))
        }
        if (d.restriction != null && d.protection != null) {
            add(AppCheck("protected_and_restricted", CheckLevel.WARNING, "The app is protected and restricted at the same time."))
        }
        if (info?.isInstalled == true && d.requests.isEmpty()) {
            add(AppCheck("installed_never_requested", CheckLevel.WARNING, "The app is installed, but was never requested through this bot (installed directly by an admin or before the bot existed)."))
        } else if (info?.isInstalled == true && d.requests.none { it.status == RequestStatus.APPROVED }) {
            add(AppCheck("installed_not_approved", CheckLevel.WARNING, "The app is installed, but none of its requests was approved here."))
        }

        // ---- slack's own decision (made in the admin settings, or by this bot) ----
        val decision = d.orgDecision
        if (decision?.status == OrgDecisionStatus.RESTRICTED && d.restriction == null && d.requests.any { it.status == RequestStatus.APPROVED }) {
            add(AppCheck("slack_restricted_approved_here", CheckLevel.WARNING, "Slack shows the app as restricted for the organisation, but it was approved here."))
        }
        if (decision?.status == OrgDecisionStatus.APPROVED && d.restriction?.type == AppRestrictionType.PERMANENT) {
            add(AppCheck("slack_approved_restricted_here", CheckLevel.WARNING, "Slack shows the app as approved for the organisation, but it is restricted here."))
        }

        // ---- manager apps ----
        d.managerApp?.let { manager ->
            add(AppCheck("managed_by_app", CheckLevel.INFO, "The app was created through ${manager.label.take(60)} and is managed by it, whoever controls that app can change this one."))
        }
        if (d.managedApps.isNotEmpty()) {
            add(AppCheck("manages_apps", CheckLevel.INFO, "This app creates and manages other apps (${plural(d.managedApps.size, "app")} known), approving it lets its users create new apps. (they still need approval)"))
        }
        if (d.marketplace?.profile?.isLegacyWorkspaceApp == true) {
            add(AppCheck("legacy_workspace_app", CheckLevel.INFO, "This is a legacy workspace app (xoxa tokens), Slack no longer supports them."))
        }

        // ---- urls ----
        val dangerous = d.urls().filter { it.first.isCallbackUrlLabel() && isDangerous(it.second) }
        if (dangerous.isNotEmpty()) {
            add(AppCheck("protected_domain_urls", CheckLevel.DANGER, "${plural(dangerous.size, "URL")} of the app point to protected domains (${dangerous.joinToString(", ") { urlHost(it.second) ?: "?" }.take(200)})."))
        }
        val insecure = d.urls().filter { it.first.isCallbackUrlLabel() && it.second.trim().startsWith("http://", ignoreCase = true) }
        if (insecure.isNotEmpty()) {
            add(AppCheck("insecure_urls", CheckLevel.WARNING, "${plural(insecure.size, "URL")} of the app use plain http, the payloads are sent unencrypted."))
        }

        // ---- scopes ----
        val blocked = d.currentScopes.filter { d.scopeAction(it) == RuleAction.BLOCK }
        if (blocked.isNotEmpty()) {
            add(AppCheck("blocked_scopes", CheckLevel.DANGER, "${plural(blocked.size, "scope")} of the newest request ${if (blocked.size == 1) "is" else "are"} blocked by the scope rules: ${names(blocked.map { it.name })}."))
        }
        val added = d.scopesAddedSinceApproval
        if (!added.isNullOrEmpty()) {
            add(AppCheck("scopes_added", CheckLevel.WARNING, "The newest request asks for ${plural(added.size, "scope")} which ${if (added.size == 1) "was" else "were"} not granted by the last approval: ${names(added.map { it.name })}."))
        }

        // ---- identity ----
        val otherNames = d.otherNames
        if (otherNames.isNotEmpty()) {
            add(AppCheck("renamed", CheckLevel.WARNING, "The app was renamed, it was also called: ${names(otherNames)}."))
        }
        val rawNames = d.requests.map { it.appName } + listOfNotNull(d.marketplace?.name)
        if (rawNames.any { hasInvisibleCharacters(it) }) {
            add(AppCheck("invisible_characters", CheckLevel.DANGER, "The name of the app contains invisible characters, this is often used to imitate other apps."))
        }
        val lowerName = d.name.lowercase()
        if (d.developerType != AppDevelopmentType.SLACK && OFFICIAL_WORDS.any { it in lowerName }) {
            add(AppCheck("official_name", CheckLevel.WARNING, "The name sounds official, but the app is not made by Slack. Make sure it does not imitate anyone."))
        }
        val botName = d.marketplace?.botUsername?.let { cleanLine(it) }
        if (botName != null && normalizeName(botName) != normalizeName(d.name) && OFFICIAL_WORDS.any { it in botName.lowercase() }) {
            add(AppCheck("official_bot_name", CheckLevel.WARNING, "The bot user is called @$botName, which sounds official."))
        }

        // ---- requests ----
        val pending = d.requests.filter { it.status == RequestStatus.PENDING_REVIEW }
        val oldestPending = pending.mapNotNull { plausibleEpochSeconds(it.requestedAt) }.minOrNull()
        if (oldestPending != null) {
            val days = (nowSeconds - oldestPending) / DAY
            if (days >= PENDING_TOO_LONG_DAYS) {
                add(AppCheck("pending_too_long", CheckLevel.WARNING, "A request has been waiting for a review for $days days."))
            }
        }
        if (pending.size > 1) {
            add(AppCheck("multiple_pending", CheckLevel.INFO, "${pending.size} requests are pending at the same time."))
        }
        if (d.requests.any { it.teamId == null && it.enterpriseId != null }) {
            add(AppCheck("org_wide", CheckLevel.WARNING, "The app was requested for the whole organisation."))
        }
        if (latest != null && !latest.userVerified && latest.altOwner == null) {
            add(AppCheck("unverified_requester", CheckLevel.INFO, "The newest requester was not verified when they requested the app."))
        }
        if (latest != null && !latest.isUserAppCollaborator) {
            add(AppCheck("not_collaborator", CheckLevel.INFO, "The newest requester is not a collaborator of the app (someone else made it)."))
        }
        val requesters = d.requesters.size
        if (requesters >= MANY_REQUESTERS) {
            add(AppCheck("many_requesters", CheckLevel.INFO, "$requesters different people requested this app."))
        }
        if (d.developerType == AppDevelopmentType.THIRD_PARTY) {
            add(AppCheck("third_party", CheckLevel.INFO, "The app is made by a third party (not by Slack and not inside this organisation)."))
        }

        // ---- capabilities ----
        val conflicts = d.otherCommandOwners.filterValues { owners -> owners.any { it.active } }
        val ownActive = d.indexedCommands.filterValues { it }.keys
        val stolen = conflicts.keys.filter { it in d.indexedCommands && it !in ownActive }
        if (stolen.isNotEmpty()) {
            add(AppCheck("commands_owned_by_others", CheckLevel.WARNING, "${plural(stolen.size, "command")} of this app ${if (stolen.size == 1) "is" else "are"} active for another app: ${names(stolen)}."))
        }
        if (d.marketplace?.mcpServers?.isNotEmpty() == true) {
            add(AppCheck("mcp", CheckLevel.INFO, "The app has ${plural(d.marketplace.mcpServers.size, "MCP server")}, AI clients can use it as a tool."))
        }
        val channelCount = info?.allChannelCount ?: d.marketplace?.channelIds?.size
        if (channelCount != null && channelCount >= MANY_CHANNELS) {
            add(AppCheck("many_channels", CheckLevel.INFO, "The bot is in $channelCount channels."))
        }

        // ---- monitoring ----
        val monitor = d.configMonitor
        if (monitor != null) {
            if (monitor.hasPendingChange) {
                add(AppCheck("config_change_pending", CheckLevel.WARNING, "A change of the configuration was detected and is reported when it is seen again."))
            }
            val days = (nowSeconds - monitor.checkedAt.epochSeconds) / DAY
            if (days >= MONITOR_STALE_DAYS) {
                add(AppCheck("monitor_stale", CheckLevel.INFO, "The configuration was not checked for $days days."))
            }
        } else if (d.lastApprovedRequest != null && info?.isInstalled == true) {
            add(AppCheck("not_monitored", CheckLevel.INFO, "The app is not monitored for configuration changes yet."))
        }
    }.sortedBy { it.level.ordinal }

    private fun plural(count: Int, word: String) = if (count == 1) "1 $word" else "$count ${word}s"

    // at most 5 names, joined with commas
    private fun names(values: List<String>): String {
        val shown = values.take(5).joinToString(", ") { it.take(40) }
        return if (values.size > 5) "$shown and ${values.size - 5} more" else shown
    }

    private fun normalizeName(name: String) = name.lowercase().filter { it.isLetterOrDigit() }
}
