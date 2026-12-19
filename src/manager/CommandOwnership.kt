package com.fantamomo.slack.approver.manager

import kotlin.time.Instant

// where we learned who owns a command
enum class CommandOwnerSource(val value: String) {
    // from the periodic client.appCommands snapshot
    SNAPSHOT("SNAPSHOT"),

    // from a 'commands_changed' event of the client websocket (the same thing https://github.com/iauu/kasu does)
    EVENT("EVENT"),

    // from indexing the commands of a requesting app (never active)
    INDEX("INDEX");

    companion object {
        fun of(value: String?): CommandOwnerSource = entries.find { it.value == value } ?: SNAPSHOT
    }
}

data class CommandOwnerRow(
    val command: String,
    val app: String,
    val active: Boolean,
    val source: CommandOwnerSource,
    val updatedAt: Instant?,
)

// The pure (database free) part of the command ownership logic, so it can be tested.
//
// Why this exists: slash commands are not namespaced. If two apps register the same command, the most recently
// installed one receives it. client.appCommands (the snapshot) does not reflect that, it keeps reporting the first app
// (the same thing the client shows in the command completion). So the snapshot often says "/foo is owned by app B"
// while it actually belongs to app A, and A's next request was wrongly flagged as "overrides a command of B".
//
// Slack however pushes a 'commands_changed' event over the client websocket whenever an app registers (or removes)
// a command, and that event names the app that really owns it now. kasu uses exactly that event.
// So ownership learned from an event is trusted over the snapshot.
object CommandOwnership {

    fun normalize(command: String): String = command.trim().lowercase()

    // the owner of a command, if there are multiple active rows (which can happen with data from before this fix)
    // the most trustworthy and most recent one wins, so the result is deterministic
    fun pickOwner(rows: Collection<CommandOwnerRow>): CommandOwnerRow? = rows
        .filter { it.active }
        .maxWithOrNull(
            compareBy<CommandOwnerRow> { if (it.source == CommandOwnerSource.EVENT) 1 else 0 }
                .thenBy { it.updatedAt ?: Instant.DISTANT_PAST }
                // last resort, just to be deterministic
                .thenByDescending { it.app }
        )

    // command -> owner, for the given (normalized) commands
    fun owners(rows: Collection<CommandOwnerRow>): Map<String, String> = rows
        .groupBy { normalize(it.command) }
        .mapNotNull { (command, commandRows) -> pickOwner(commandRows)?.let { command to it.app } }
        .toMap()

    // the commands of the requesting app, which are owned by another app (or core)
    fun conflicts(appId: String, appCommands: Collection<String>, rows: Collection<CommandOwnerRow>): Map<String, String> {
        val wanted = appCommands.mapTo(mutableSetOf()) { normalize(it) }
        return owners(rows.filter { normalize(it.command) in wanted })
            .filter { (_, owner) -> owner != appId }
    }

    // every app we know of for one command, see registrations()
    data class Registrations(
        // the app which receives the command now (CORE for a built-in Slack command), null if nobody has it
        val owner: CommandOwnerRow?,
        // other rows which are still marked active (only with data from before the ownership fix)
        val alsoActive: List<CommandOwnerRow>,
        // apps which owned the command before: they removed it, were uninstalled or another app took it over.
        // newest change first
        val previous: List<CommandOwnerRow>,
        // apps which had the command in a request, but never owned it (as far as we know)
        val requested: List<CommandOwnerRow>,
    ) {
        val isEmpty get() = owner == null && alsoActive.isEmpty() && previous.isEmpty() && requested.isEmpty()
    }

    // sorts all rows of one command (the caller only passes rows of that command)
    fun registrations(rows: Collection<CommandOwnerRow>): Registrations {
        val owner = pickOwner(rows)
        val newestFirst = compareByDescending<CommandOwnerRow> { it.updatedAt ?: Instant.DISTANT_PAST }.thenBy { it.app }
        val others = rows.filter { it !== owner && it.app != owner?.app }
        return Registrations(
            owner = owner,
            alsoActive = others.filter { it.active }.sortedWith(newestFirst),
            previous = others.filter { !it.active && it.source != CommandOwnerSource.INDEX }.sortedWith(newestFirst),
            requested = others.filter { !it.active && it.source == CommandOwnerSource.INDEX }.sortedWith(newestFirst),
        )
    }

    private val COMMAND = Regex("^/[^\\s/<>|`*]{1,31}$")

    // a command typed by a user ("/foo", "foo", "`/Foo`"), normalized, null if it can not be a slash command
    fun parseCommand(input: String?): String? {
        val value = input?.trim()?.removeSurrounding("`")?.trim() ?: return null
        val command = normalize(if (value.startsWith('/')) value else "/$value")
        return command.takeIf { COMMAND.matches(it) }
    }

    data class SnapshotPlan(
        // command -> the app which should be the (only) active owner
        val owners: Map<String, String>,
        // commands which no longer exist at all (every row gets deactivated)
        val removed: Set<String>,
    )

    // decides the ownership after a client.appCommands snapshot
    // snapshot: command name -> all apps the snapshot lists for it (normally exactly one)
    // snapshotTime: when the snapshot was created (cache_ts), events after it are newer than the snapshot
    fun reconcileSnapshot(
        rows: Collection<CommandOwnerRow>,
        snapshot: Map<String, List<String>>,
        snapshotTime: Instant?,
    ): SnapshotPlan {
        val rowsByCommand = rows.groupBy { normalize(it.command) }
        val normalizedSnapshot = snapshot.entries
            .groupBy({ normalize(it.key) }, { it.value })
            .mapValues { (_, apps) -> apps.flatten().distinct() }

        val owners = mutableMapOf<String, String>()
        for ((command, snapshotApps) in normalizedSnapshot) {
            if (snapshotApps.isEmpty()) continue
            val current = pickOwner(rowsByCommand[command].orEmpty())

            owners[command] = when {
                // an event told us who really owns it, the snapshot does not know about the precedence
                current?.source == CommandOwnerSource.EVENT -> current.app
                // the snapshot lists more than one app, keep the current owner if it is one of them
                current != null && current.app in snapshotApps -> current.app
                else -> snapshotApps.first()
            }
        }

        val removed = rowsByCommand
            .filter { (command, commandRows) ->
                command !in owners && commandRows.any { row ->
                    // an event newer than the snapshot is not in the snapshot yet, so it is not removed
                    row.active && !(row.source == CommandOwnerSource.EVENT && snapshotTime != null &&
                            row.updatedAt != null && row.updatedAt > snapshotTime)
                }
            }
            .keys

        return SnapshotPlan(owners, removed)
    }
}
