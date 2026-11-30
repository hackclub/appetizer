package com.fantamomo.slack.approver.manager

import kotlinx.serialization.Serializable

// The part of an app configuration that can change WITHOUT a new approval request (because the scopes stay the same):
// slash commands (and where they are sent to), unfurl domains, shortcuts, MCP servers, the bot user, the app home,
// links and some features. A null field means "unknown" (the source failed or is known to be unreliable), unknown
// fields are never compared and the last known value is kept.
@Serializable
data class AppConfigSnapshot(
    val name: String? = null,
    val description: String? = null,
    val homeUrl: String? = null,
    val supportUrl: String? = null,
    val privacyUrl: String? = null,
    val botUsername: String? = null,
    // command -> details
    val commands: Map<String, CommandConfig>? = null,
    val unfurlDomains: Set<String>? = null,
    // "<token type>:<scope>", scopes can only be added with a request, but they can be removed without one
    val scopes: Set<String>? = null,
    // callback id (or name) -> name
    val globalShortcuts: Map<String, String>? = null,
    val messageShortcuts: Map<String, String>? = null,
    // name -> url
    val mcpServers: Map<String, String>? = null,
    // feature -> enabled
    val features: Map<String, Boolean>? = null,
) {
    @Serializable
    data class CommandConfig(
        val description: String = "",
        val usageHint: String = "",
        // where slack sends the command to (only known from the marketplace page)
        val url: String? = null,
    )
}

data class AppConfigChange(
    val category: String,
    val kind: Kind,
    val item: String,
    val before: String? = null,
    val after: String? = null,
) {
    enum class Kind { ADDED, REMOVED, CHANGED }
}

object AppConfigDiff {

    // fills every unknown part of the new snapshot with the last known one, so a failed source never looks like a
    // removal and is never reported
    fun mergeUnknown(new: AppConfigSnapshot, old: AppConfigSnapshot?): AppConfigSnapshot {
        if (old == null) return new
        return AppConfigSnapshot(
            name = new.name ?: old.name,
            description = new.description ?: old.description,
            homeUrl = new.homeUrl ?: old.homeUrl,
            supportUrl = new.supportUrl ?: old.supportUrl,
            privacyUrl = new.privacyUrl ?: old.privacyUrl,
            botUsername = new.botUsername ?: old.botUsername,
            commands = mergeCommands(new.commands, old.commands),
            unfurlDomains = new.unfurlDomains ?: old.unfurlDomains,
            scopes = new.scopes ?: old.scopes,
            globalShortcuts = new.globalShortcuts ?: old.globalShortcuts,
            messageShortcuts = new.messageShortcuts ?: old.messageShortcuts,
            mcpServers = new.mcpServers ?: old.mcpServers,
            features = when {
                new.features == null -> old.features
                old.features == null -> new.features
                // a feature that is missing now is unknown, not removed
                else -> old.features + new.features
            },
        )
    }

    private fun mergeCommands(
        new: Map<String, AppConfigSnapshot.CommandConfig>?,
        old: Map<String, AppConfigSnapshot.CommandConfig>?,
    ): Map<String, AppConfigSnapshot.CommandConfig>? {
        if (new == null) return old
        if (old == null) return new
        // slack often returns no commands for apps that clearly have commands, so "all commands are gone" is unknown
        if (new.isEmpty() && old.isNotEmpty()) return old
        return new.mapValues { (name, command) ->
            val previous = old[name] ?: return@mapValues command
            // a blank (or missing) value only means the source that knows it failed this time
            AppConfigSnapshot.CommandConfig(
                description = command.description.ifBlank { previous.description },
                usageHint = command.usageHint.ifBlank { previous.usageHint },
                url = command.url ?: previous.url,
            )
        }
    }

    fun diff(old: AppConfigSnapshot, new: AppConfigSnapshot): List<AppConfigChange> = buildList {
        value("Name", old.name, new.name)
        value("Description", old.description, new.description)
        value("Homepage", old.homeUrl, new.homeUrl)
        value("Support link", old.supportUrl, new.supportUrl)
        value("Privacy policy", old.privacyUrl, new.privacyUrl)
        value("Bot username", old.botUsername, new.botUsername)

        if (old.commands != null && new.commands != null) {
            for ((name, command) in new.commands) {
                val before = old.commands[name]
                when {
                    before == null -> add(
                        AppConfigChange("Slash command", AppConfigChange.Kind.ADDED, name, after = describe(command))
                    )

                    before.url != null && command.url != null && before.url != command.url -> add(
                        AppConfigChange("Slash command request URL", AppConfigChange.Kind.CHANGED, name, before.url, command.url)
                    )
                }
                if (before != null && (before.description != command.description || before.usageHint != command.usageHint)) {
                    add(AppConfigChange("Slash command", AppConfigChange.Kind.CHANGED, name, describe(before), describe(command)))
                }
            }
            for ((name, command) in old.commands) {
                if (name !in new.commands) {
                    add(AppConfigChange("Slash command", AppConfigChange.Kind.REMOVED, name, before = describe(command)))
                }
            }
        }

        set("Unfurl domain", old.unfurlDomains, new.unfurlDomains)
        // added scopes always need a new request (and a review), so only removed ones are interesting here
        if (old.scopes != null && new.scopes != null) {
            (old.scopes - new.scopes).sorted().forEach { add(AppConfigChange("Scope", AppConfigChange.Kind.REMOVED, it)) }
        }
        map("Global shortcut", old.globalShortcuts, new.globalShortcuts)
        map("Message shortcut", old.messageShortcuts, new.messageShortcuts)
        map("MCP server", old.mcpServers, new.mcpServers)

        if (old.features != null && new.features != null) {
            for ((feature, enabled) in new.features) {
                val before = old.features[feature] ?: continue
                if (before != enabled) {
                    add(AppConfigChange("Feature", AppConfigChange.Kind.CHANGED, feature, onOff(before), onOff(enabled)))
                }
            }
        }
    }

    private fun onOff(value: Boolean) = if (value) "on" else "off"

    private fun describe(command: AppConfigSnapshot.CommandConfig): String =
        listOf(command.description, command.usageHint.takeIf { it.isNotBlank() }?.let { "usage: $it" })
            .filter { !it.isNullOrBlank() }
            .joinToString(", ")

    private fun MutableList<AppConfigChange>.value(category: String, old: String?, new: String?) {
        if (old != null && new != null && old != new) add(AppConfigChange(category, AppConfigChange.Kind.CHANGED, category, old, new))
    }

    private fun MutableList<AppConfigChange>.set(category: String, old: Set<String>?, new: Set<String>?) {
        if (old == null || new == null) return
        (new - old).sorted().forEach { add(AppConfigChange(category, AppConfigChange.Kind.ADDED, it)) }
        (old - new).sorted().forEach { add(AppConfigChange(category, AppConfigChange.Kind.REMOVED, it)) }
    }

    private fun MutableList<AppConfigChange>.map(category: String, old: Map<String, String>?, new: Map<String, String>?) {
        if (old == null || new == null) return
        for ((key, value) in new) {
            val before = old[key]
            when {
                key !in old -> add(AppConfigChange(category, AppConfigChange.Kind.ADDED, key, after = value))
                before != value -> add(AppConfigChange(category, AppConfigChange.Kind.CHANGED, key, before, value))
            }
        }
        for ((key, value) in old) {
            if (key !in new) add(AppConfigChange(category, AppConfigChange.Kind.REMOVED, key, before = value))
        }
    }

    // a stable, human readable line per change (used for the message and to avoid reporting the same change twice)
    fun format(change: AppConfigChange): String {
        val item = "`${change.item.replace("`", "'")}`"
        fun quote(value: String?) = value?.takeIf { it.isNotBlank() }?.let { "`${it.replace("`", "'").take(200)}`" } ?: "_(empty)_"
        return when (change.kind) {
            AppConfigChange.Kind.ADDED -> "Added ${change.category.lowercase()} $item" +
                    (change.after?.takeIf { it.isNotBlank() }?.let { ": ${quote(it)}" } ?: "")

            AppConfigChange.Kind.REMOVED -> "Removed ${change.category.lowercase()} $item"
            AppConfigChange.Kind.CHANGED -> if (change.category == change.item) {
                "Changed ${change.category.lowercase()}: ${quote(change.before)} → ${quote(change.after)}"
            } else {
                "Changed ${change.category.lowercase()} $item: ${quote(change.before)} → ${quote(change.after)}"
            }
        }
    }
}
