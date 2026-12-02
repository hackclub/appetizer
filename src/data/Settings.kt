package com.fantamomo.slack.approver.data

import kotlin.contracts.contract

// All settings the program knows. Settings are stored in the database (see SettingsManager) and can be changed at
// runtime with `/app-approver settings`, unlike the Config they do not need a restart.
//
// Before this registry existed every setting was a free-form string that was compared with "true" all over the code
// base, so a typo ("ture", "yes", "on") silently disabled a feature. Now every setting has a type, a default and a
// description, and values are validated (and normalized) when they are set.
object Settings {

    enum class Type(val label: String) {
        BOOLEAN("true/false"),
        CHANNEL("channel"),
        TEXT("text"),
    }

    class Setting(
        val name: String,
        val type: Type,
        val default: String?,
        val description: String,
        // internal settings are used by the program itself to remember state, they are hidden in the list
        val internal: Boolean = false,
    )

    // must be declared before the settings, the object is initialized from top to bottom
    val entries: List<Setting>
        field = mutableListOf<Setting>()

    private fun register(setting: Setting): Setting {
        require(setting.name.length <= 24) { "Setting names are limited to 24 characters: ${setting.name}" }
        entries += setting
        return setting
    }

    private fun bool(name: String, default: Boolean, description: String) =
        register(Setting(name, Type.BOOLEAN, default.toString(), description))

    private fun channel(name: String, description: String) =
        register(Setting(name, Type.CHANNEL, null, description))

    private fun internal(name: String, description: String) =
        register(Setting(name, Type.TEXT, null, description, internal = true))

    // ---- existing settings (names must never change, they are stored in the database) ----

    val ALT_CHECKING = bool(
        "alt_checking_enabled", false,
        "Treats alt accounts of verified users as verified."
    )

    val SCOPE_INFO_SCREEN = bool(
        "scope_info_screen", false,
        "Shows the public *Scope Policy* tab in the App Home."
    )

    val MODAL_UNINSTALL = bool(
        "modal_uninstall_enabled", false,
        "Shows the *Uninstall* button in the app info modal (admins only)."
    )

    val MODAL_RESTRICT = bool(
        "modal_restrict_enabled", false,
        "Shows the *Restrict* button in the app info modal (admins only)."
    )

    // ---- review channel anchor ----

    val REVIEW_ANCHOR = bool(
        "review_anchor", false,
        "Keeps a message at the bottom of the review channel that links all open requests and open discussion " +
                "threads. Needs the bot scopes `channels:history`/`groups:history` and the `message.channels`/" +
                "`message.groups` events."
    )

    val REVIEW_ANCHOR_TS = internal("review_anchor_ts", "The ts of the current anchor message.")

    // ---- #slack-app-approvals ----

    val APPROVALS_CHANNEL = channel(
        "approvals_channel",
        "The channel in which Slack posts the app requests (e.g. #slack-app-approvals). Empty disables the " +
                "features below. The bot must be a member of it and needs `channels:history` (`groups:history` for " +
                "a private channel)."
    )

    val APPROVALS_REACTIONS = bool(
        "approvals_reactions", true,
        "Reacts to the request messages in the approvals channel when a request is withdrawn, cancelled or " +
                "denied (needs `reactions:write`)."
    )

    val APPROVALS_ACTOR_POSTS = bool(
        "approvals_actor_posts", true,
        "Posts who approved, denied or restricted a request in its thread in the approvals channel (with " +
                "`chat:write.customize` as that person)."
    )

    fun find(name: String): Setting? = entries.find { it.name.equals(name, ignoreCase = true) }

    private val TRUE_VALUES = setOf("true", "yes", "on", "1", "enable", "enabled")
    private val FALSE_VALUES = setOf("false", "no", "off", "0", "disable", "disabled")
    private val CHANNEL_MENTION = Regex("^<#([CG][A-Z0-9]+)(?:\\|[^>]*)?>$")
    private val CHANNEL_ID = Regex("^[CG][A-Z0-9]{2,}$")

    // validates the value of a setting and returns it the way it is stored, or an error message
    fun normalize(setting: Setting, raw: String): Result<String> {
        val value = raw.trim()
        return when (setting.type) {
            Type.BOOLEAN -> when (value.lowercase()) {
                in TRUE_VALUES -> Result.success("true")
                in FALSE_VALUES -> Result.success("false")
                else -> Result.failure(IllegalArgumentException("`${setting.name}` must be `true` or `false`."))
            }

            Type.CHANNEL -> {
                val id = CHANNEL_MENTION.matchEntire(value)?.groupValues?.get(1)
                    ?: value.uppercase().takeIf { CHANNEL_ID.matches(it) }
                if (id == null) Result.failure(IllegalArgumentException("`${setting.name}` must be a channel (`#channel` or a channel id like `C0123456`)."))
                else Result.success(id)
            }

            Type.TEXT -> Result.success(value)
        }
    }

    fun parseBoolean(value: String?): Boolean? = when (value?.trim()?.lowercase()) {
        null -> null
        in TRUE_VALUES -> true
        in FALSE_VALUES -> false
        else -> null
    }
}
