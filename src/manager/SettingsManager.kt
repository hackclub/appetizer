package com.fantamomo.slack.approver.manager

import com.fantamomo.slack.approver.data.Settings
import com.fantamomo.slack.approver.db.SettingsTable
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.upsert
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// manager for the settings table, the settings are kept in memory and written to the database in the background
object SettingsManager {
    const val MAX_SETTINGS_NAME_LENGTH = 24
    const val MAX_SETTINGS_VALUE_LENGTH = 64

    private val logger = LoggerFactory.getLogger(SettingsManager::class.java)

    // settings are read from many coroutines at the same time, a plain map is not safe for that.
    // A setting without a value does not exist (the old "set to null" and "delete" are the same now)
    private val settings = ConcurrentHashMap<String, String>()

    private sealed interface Action {
        val name: String

        data class Upsert(override val name: String, val value: String) : Action
        data class Delete(override val name: String) : Action
    }

    private val actionsQuery = Channel<Action>(Channel.UNLIMITED)

    suspend fun start() {
        DatabaseManager.transaction {
            SettingsTable.selectAll()
                .collect { row ->
                    val value = row[SettingsTable.value]
                    if (value != null) settings[row[SettingsTable.name]] = value
                }
        }
    }

    suspend fun run() = coroutineScope {
        while (isActive) {
            val actions = mutableListOf(actionsQuery.receive())
            // a short pause collects changes that are made together (before, every write waited 30 seconds)
            delay(500.milliseconds)
            while (true) actions += actionsQuery.tryReceive().getOrNull() ?: break

            try {
                putInDatabase(actions)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to store ${actions.size} setting changes, retrying", e)
                // the in-memory value is already changed, so the change must not get lost
                actions.forEach { actionsQuery.trySend(it) }
                delay(10.seconds)
            }
        }
    }

    operator fun get(name: String): String? = settings[name]

    // the stored value, or the default of the setting
    operator fun get(setting: Settings.Setting): String? = settings[setting.name] ?: setting.default

    fun bool(setting: Settings.Setting): Boolean =
        Settings.parseBoolean(get(setting)) ?: Settings.parseBoolean(setting.default) ?: false

    fun isSet(setting: Settings.Setting): Boolean = settings.containsKey(setting.name)

    operator fun set(name: String, value: String?) {
        if (value == null) {
            remove(name)
            return
        }
        checkName(name)
        require(value.length <= MAX_SETTINGS_VALUE_LENGTH) { "Value cannot be longer than $MAX_SETTINGS_VALUE_LENGTH characters" }
        if (settings.put(name, value) != value) {
            actionsQuery.trySend(Action.Upsert(name, value))
        }
    }

    operator fun set(setting: Settings.Setting, value: String?) = set(setting.name, value)

    fun remove(name: String) {
        checkName(name)
        settings.remove(name)
        actionsQuery.trySend(Action.Delete(name))
    }

    operator fun contains(name: String) = settings.containsKey(name)

    val entries: List<Pair<String, String>> get() = settings.toList().sortedBy { it.first }

    private fun checkName(name: String) {
        require(name.isNotBlank()) { "Name cannot be blank" }
        require(name.length <= MAX_SETTINGS_NAME_LENGTH) { "Name cannot be longer than $MAX_SETTINGS_NAME_LENGTH characters" }
    }

    private suspend fun putInDatabase(actions: List<Action>) {
        // only the last change of every setting matters
        val latest = actions.associateBy { it.name }.values
        DatabaseManager.transaction {
            for (action in latest) {
                when (action) {
                    is Action.Delete -> SettingsTable.deleteWhere { SettingsTable.name eq action.name }
                    // upsert instead of insert/update, so it does not matter if the row exists
                    is Action.Upsert -> SettingsTable.upsert {
                        it[SettingsTable.name] = action.name
                        it[SettingsTable.value] = action.value
                    }
                }
            }
        }
    }
}
