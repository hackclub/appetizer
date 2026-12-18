package com.fantamomo.slack.approver.manager

import com.fantamomo.slack.approver.data.Config
import com.fantamomo.slack.approver.slack.SlackClientSession
import com.fantamomo.slack.approver.slack.SlackClientSession.sessionCookie
import com.fantamomo.slack.approver.data.Constants
import com.fantamomo.slack.approver.data.SharedData
import com.fantamomo.slack.approver.model.*
import com.fantamomo.slack.approver.utils.ExpiringCache
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.*
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.io.EOFException
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

// we use the following apis to gather as much information as possible
// 1. https://slack.com/api/apps.profile.get
// 2. https://slack.com/marketplace/
// I tried some more, but those two give all required infos
object AppInfoManager {
    private val logger = LoggerFactory.getLogger(AppInfoManager::class.java)

    // only the small AppInfo is cached, the cache is bounded so it can not grow forever
    private val cache = ExpiringCache<String, AppInfo>(maxSize = 200, defaultTtl = 5.minutes)
    private val requestMutex = Mutex()

    // the marketplace page has a lot of automount components, but we only need those,
    // all other components are skipped while streaming the page instead of being parsed (saves a lot of memory)
    private val NEEDED_COMPONENTS = setOf(
        "AppDirectoryAdditionalInfo",
        "AppDirectoryFeatures",
        "AppDirectoryAuthorizations",
        "AppDirectoryBotUser",
    )

    // props of a single component larger than this are ignored, so a broken page can not exhaust the memory
    private const val MAX_PROPS_LENGTH = 2 * 1024 * 1024

    fun canBeUsed() = SharedData.validClientTokens

    private const val COMPONENT_START = """<div data-automount-component=""""
    private const val PROPS_START = """data-automount-props=""""

    // apps slack says do not exist (deleted, or not visible for us anymore). This is a normal answer, not an error,
    // so callers can check it instead of retrying and logging every time
    private val notFound = ExpiringCache<String, Boolean>(maxSize = 1_000, defaultTtl = 6.hours)

    // thrown (and caught in this class) when slack says the app does not exist
    private class AppNotFoundException(appId: String, source: String) : Exception("$source: app $appId not found")

    // true if the last lookup of the app said it does not exist
    fun isKnownMissing(appId: String): Boolean = notFound[appId] == true

    suspend fun getAppInfo(id: String): AppInfo? {
        require(id.isNotBlank()) { "id cannot be blank" }
        require(id.startsWith("A")) { "id must start with A" }
        require(canBeUsed()) { "Client tokens are not valid" }

        cache[id]?.let { return it }

        return requestMutex.withLock {
            cache[id]?.let { return it }
            fetchDetails(id)?.info
        }
    }

    // the two parts which are loaded from slack, used to report the progress
    enum class Part { PROFILE, MARKETPLACE }

    // fetches everything we know about the app, this is never cached here (but the slim AppInfo is updated in the cache)
    // onPartDone is called when a part is loaded (success = false if it failed)
    suspend fun getAppDetails(
        id: String,
        onPartDone: ((part: Part, success: Boolean) -> Unit)? = null
    ): AppMarketplaceDetails? {
        require(id.isNotBlank()) { "id cannot be blank" }
        require(id.startsWith("A")) { "id must start with A" }
        require(canBeUsed()) { "Client tokens are not valid" }

        return fetchDetails(id, onPartDone)
    }

    // the result of one of the two sources
    private sealed interface Fetched<out T> {
        data class Ok<T>(val value: T) : Fetched<T>
        data object NotFound : Fetched<Nothing>
        data class Failed(val error: Throwable) : Fetched<Nothing>
    }

    private suspend fun <T> fetch(block: suspend () -> T): Fetched<T> = try {
        Fetched.Ok(block())
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: AppNotFoundException) {
        Fetched.NotFound
    } catch (e: Exception) {
        Fetched.Failed(e)
    }

    private suspend fun fetchDetails(
        id: String,
        onPartDone: ((part: Part, success: Boolean) -> Unit)? = null
    ): AppMarketplaceDetails? = coroutineScope {
        // both parts catch their own errors: before, a failed marketplace request threw inside the scope, which
        // cancelled the profile request too (and logged a JobCancellationException for it)
        val componentsDeferred = async {
            fetch { marketplaceData(id) }.also { onPartDone?.invoke(Part.MARKETPLACE, it is Fetched.Ok) }
        }
        val appProfileDeferred = async {
            fetch { appProfile(id) }.also { onPartDone?.invoke(Part.PROFILE, it is Fetched.Ok) }
        }

        val components = componentsDeferred.await()
        val appProfile = appProfileDeferred.await()

        if (components is Fetched.Failed) logger.warn("Failed to get the marketplace data of $id: ${components.error.message}")
        if (appProfile is Fetched.Failed) logger.warn("Failed to get the app profile of $id: ${appProfile.error.message}")

        val componentsValue = (components as? Fetched.Ok)?.value
        val profileValue = (appProfile as? Fetched.Ok)?.value

        if (componentsValue == null && profileValue == null) {
            if (components is Fetched.NotFound && appProfile is Fetched.NotFound) {
                // a deleted app (or one we can not see anymore), that is not a problem
                notFound[id] = true
                logger.debug("App {} was not found on the marketplace and by apps.profile.get", id)
            }
            return@coroutineScope null
        }
        notFound.remove(id)

        val details = parseDetails(id, componentsValue.orEmpty(), profileValue)
        cache[id] = details.info
        details
    }

    private fun parseDetails(id: String, components: Map<String, JsonObject>, appProfile: JsonObject?): AppMarketplaceDetails {
        val additionalInfo = components["AppDirectoryAdditionalInfo"]
        val features = components["AppDirectoryFeatures"]
        val authorizations = components["AppDirectoryAuthorizations"]
        val botUserComponent = components["AppDirectoryBotUser"]

        val botUser = appProfile?.get("bot_user")?.jsonObjectOrNull

        val botUserId = botUser?.get("id")?.jsonPrimitiveOrNull?.contentOrNull
            ?.takeIf { it.isNotBlank() && (it[0] == 'U' || it[0] == 'W') }

        val authorizationList = parseAuthorizations(authorizations).filter { it.userId != botUserId }

        val commandDetails = buildList {
            appProfile?.get("commands")?.jsonObjectOrNull?.values
                ?.mapNotNull { it.jsonObjectOrNull?.asCommandDetail() }
                ?.let { addAll(it) }
            features?.get("slashCommands")?.jsonArrayOrNull
                ?.mapNotNull { it.jsonObjectOrNull?.asCommandDetail() }
                ?.let { addAll(it) }
        }
            .groupBy { it.name }
            .map { (name, duplicates) ->
                AppCommandDetail(
                    name = name,
                    description = duplicates.firstNotNullOfOrNull { it.description.ifBlank { null } } ?: "",
                    usageHint = duplicates.firstNotNullOfOrNull { it.usageHint.ifBlank { null } } ?: "",
                    url = duplicates.firstNotNullOfOrNull { it.url?.ifBlank { null } },
                )
            }

        val channelIds = botUserComponent?.get("memberships")?.jsonArrayOrNull
            ?.mapNotNull { it.jsonPrimitiveOrNull?.contentOrNull ?: it.jsonObjectOrNull?.string("id") }
            .orEmpty()

        val info = AppInfo(
            id = id,
            publicChannelCount = botUserComponent?.get("memberships")?.jsonArrayOrNull?.size,
            otherChannelCount = botUserComponent?.get("otherGroups")?.jsonPrimitiveOrNull?.intOrNull,
            allChannelCount = botUser?.get("memberships_count")?.jsonPrimitiveOrNull?.intOrNull,
            botUserId = botUserId,
            isExternal = additionalInfo.flag("is_external"),
            isInstalled = appProfile.flag("is_installed"),
            isCertified = additionalInfo.flag("is_certified"),
            isAiApp = features.flag("is_ai_app") || features.flag("isAiApp"),
            isAgentApp = features.flag("is_agent_app") || features.flag("isAgentApp"),
            isSearchApp = features.flag("is_search_app") || features.flag("isSearchApp"),
            isAgentResponseModeEnabled = authorizations.flag("is_agent_response_mode_enabled"),
            dateInstalled = appProfile?.get("date_installed")?.jsonPrimitiveOrNull?.longOrNull,
            authorizationsCount = authorizationList.count { it.userId != null },
            commands = commandDetails.map { SlashCommand(it.name, it.description, it.usageHint) }
        )

        return AppMarketplaceDetails(
            info = info,
            name = features?.string("appName") ?: authorizations?.string("appName") ?: appProfile?.string("name"),
            botUsername = botUserComponent?.string("botUsername")?.takeIf { it.isNotBlank() },
            channelIds = channelIds,
            authorizations = authorizationList,
            globalShortcuts = features?.get("globalShortcuts").asShortcuts(),
            messageShortcuts = features?.get("messageShortcuts").asShortcuts(),
            commands = commandDetails,
            mcpServers = features?.get("mcpServers")?.jsonArrayOrNull
                ?.mapNotNull { it.jsonObjectOrNull }
                ?.map {
                    AppMcpServer(
                        name = it.string("name") ?: "Unnamed",
                        url = it.string("url"),
                        toolCount = it["tools"]?.jsonArrayOrNull?.size ?: 0
                    )
                }
                .orEmpty(),
            permissions = extractListItems(authorizations?.string("authSummary")),
            isCallsApp = features.flag("isCallsApp"),
            isOrgReadyApp = features.flag("isOrgReadyApp"),
            supportsEnterpriseManagedAuthorization = features.flag("appSupportsEnterpriseManagedAuthorization"),
            profile = parseProfileDetails(appProfile, additionalInfo),
        )
    }

    // the users who authorized (installed) the app, from the AppDirectoryAuthorizations component
    private fun parseAuthorizations(component: JsonObject?): List<AppAuthorization> =
        component?.get("authorizations")?.jsonArrayOrNull
            ?.mapNotNull { it.jsonObjectOrNull }
            ?.map { auth ->
                AppAuthorization(
                    userId = auth.string("encodedUserLink")?.takeIf { it.isNotBlank() },
                    userDisplayName = auth.string("userDisplayName")?.takeIf { it.isNotBlank() },
                    date = auth["date"]?.jsonPrimitiveOrNull?.longOrNull,
                    description = auth.string("fullDescription")?.trim()?.takeIf { it.isNotBlank() },
                )
            }
            .orEmpty()

    private val AUTHORIZATION_COMPONENTS = setOf("AppDirectoryAuthorizations")

    // Only the users who authorized the app, read from its marketplace page (the rest of the page is skipped).
    // Used by UserAppsIndex, which reads the page of every installed app. Empty if the app has no page (deleted or not
    // visible for us), null if the page could not be read (then the caller keeps what it knew before)
    suspend fun getAuthorizations(id: String): List<AppAuthorization>? {
        require(id.isNotBlank()) { "id cannot be blank" }
        require(id.startsWith("A")) { "id must start with A" }
        require(canBeUsed()) { "Client tokens are not valid" }

        return try {
            // without the component the page is not what we expect (e.g. the login page of an expired session)
            val component = marketplaceData(id, AUTHORIZATION_COMPONENTS)["AppDirectoryAuthorizations"] ?: return null
            parseAuthorizations(component)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: AppNotFoundException) {
            emptyList()
        } catch (e: Exception) {
            logger.debug("Could not read the authorizations of {}: {}", id, e.message)
            null
        }
    }

    private val installerPattern = Regex("<@([UW][A-Z0-9]+)>")

    // the parts of apps.profile.get and AppDirectoryAdditionalInfo which are not part of AppInfo
    // (the same fields slack-apps-info reads in parse-profile.ts and parse-marketplace.ts)
    private fun parseProfileDetails(profile: JsonObject?, additionalInfo: JsonObject?): AppProfileDetails {
        val auth = profile?.get("auth")?.jsonObjectOrNull
        val home = profile?.get("app_home_metadata")?.jsonObjectOrNull
        val compliance = profile?.get("security_compliance")?.jsonObjectOrNull
        fun JsonElement?.strings() = this?.jsonArrayOrNull
            ?.mapNotNull { it.jsonPrimitiveOrNull?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
            .orEmpty()
        fun String?.userId() = this?.takeIf { it.isNotBlank() && (it[0] == 'U' || it[0] == 'W') }

        return AppProfileDetails(
            developerName = profile?.string("developer_name")?.trim()?.takeIf { it.isNotEmpty() },
            installerId = profile?.string("installation_summary")?.let { installerPattern.find(it)?.groupValues?.get(1) }
                ?: auth?.string("created_by").userId(),
            collaboratorIds = profile?.get("owner_ids").strings().filter { it.userId() != null }.distinct(),
            grantedBotScopes = auth?.get("scopes").strings(),
            lastAuthorizedAt = auth?.get("date_created")?.jsonPrimitiveOrNull?.let { it.longOrNull ?: it.contentOrNull?.toLongOrNull() },
            orgStatus = profile?.string("org_status")?.takeIf { it.isNotBlank() },
            categories = profile?.get("categories")?.let { categories ->
                // an object of id -> category (sometimes an array)
                (categories.jsonObjectOrNull?.values ?: categories.jsonArrayOrNull.orEmpty())
                    .mapNotNull { it.jsonObjectOrNull?.string("name") }
                    .filter { it.isNotBlank() && it != "Featured" }
            }.orEmpty(),
            isDirectoryPublished = profile.flag("is_directory_published"),
            isDistributed = profile.flag("is_distributed"),
            isWorkflowApp = profile.flag("is_workflow_app"),
            isSlackIntegration = profile.flag("is_slack_integration"),
            isLegacyWorkspaceApp = profile.flag("is_xoxa_app"),
            homeTabEnabled = home.flag("home_tab_enabled"),
            messagesTabEnabled = home.flag("messages_tab_enabled"),
            supportUrl = profile?.string("support_url")?.takeIf { it.isNotBlank() },
            configUrl = profile?.string("config_url")?.takeIf { it.isNotBlank() },
            companyLocation = compliance?.string("company_location")?.takeIf { it.isNotBlank() },
            hasDataRetentionPolicy = !compliance?.string("data_retention_policy").isNullOrBlank(),
            pricing = additionalInfo?.string("pricing")?.takeIf { it.isNotBlank() },
            languages = additionalInfo?.get("supportedLanguages").strings(),
            supportEmail = additionalInfo?.string("supportEmail")?.takeIf { it.isNotBlank() },
            isSlackOwned = additionalInfo.flag("isSlackOwned"),
        )
    }

    private fun JsonElement?.asShortcuts(): List<AppShortcut> = this?.jsonArrayOrNull
        ?.mapNotNull { it.jsonObjectOrNull }
        ?.map {
            AppShortcut(
                name = it.string("name") ?: "Unnamed",
                description = it.string("desc") ?: "",
                callbackId = it.string("callback_id")?.takeIf { id -> id.isNotBlank() }
            )
        }
        .orEmpty()

    private fun JsonObject.asCommandDetail(): AppCommandDetail? {
        val name = string("name") ?: return null
        return AppCommandDetail(
            name = name,
            description = string("desc") ?: string("description") ?: "",
            usageHint = string("usage") ?: string("usage_hint") ?: "",
            url = string("url")?.takeIf { it.isNotBlank() }
        )
    }

    private val listItemRegex = Regex("<li[^>]*>(.*?)</li>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val tagRegex = Regex("<[^>]+>")
    private val whitespaceRegex = Regex("\\s+")

    private fun extractListItems(html: String?): List<String> {
        if (html.isNullOrBlank()) return emptyList()
        return listItemRegex.findAll(html)
            .map { decodeHtmlEntities(tagRegex.replace(it.groupValues[1], "")).replace(whitespaceRegex, " ").trim() }
            .filter { it.isNotBlank() }
            .toList()
    }

    // apps.about.info (undocumented), it has the scopes (with the unfurl domains in the descriptions of the links
    // scopes), shortcuts, slash commands (not always!), the app home and some features. Null if it failed
    suspend fun getAboutInfo(id: String): JsonObject? {
        require(id.isNotBlank()) { "id cannot be blank" }
        require(id.startsWith("A")) { "id must start with A" }
        require(canBeUsed()) { "Client tokens are not valid" }

        return try {
            val json = SlackClientSession.call("apps.about.info") { token ->
                val response = SharedData.httpClient.get("https://slack.com/api/apps.about.info") {
                    parameter("token", token)
                    parameter("app_id", id)
                    sessionCookie()
                }
                if (!response.status.isSuccess()) {
                    logger.warn("Failed to get apps.about.info for $id: ${response.status}")
                    null
                } else {
                    SharedData.json.parseToJsonElement(response.bodyAsText()).jsonObject
                }
            } ?: return null
            if (json["ok"]?.jsonPrimitiveOrNull?.booleanOrNull != true) {
                val error = json["error"]?.jsonPrimitiveOrNull?.contentOrNull
                if (error == "app_not_found") {
                    // deleted apps (or apps we can not see anymore), that is a normal answer
                    logger.debug("apps.about.info: app {} not found", id)
                } else {
                    logger.warn("Failed to get apps.about.info for $id: $error")
                }
                return null
            }
            json
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Failed to get apps.about.info for $id", e)
            null
        }
    }

    private suspend fun appProfile(id: String): JsonObject {
        val url = "https://slack.com/api/apps.profile.get"

        val responseJson = SlackClientSession.call("apps.profile.get") { token ->
            val response = SharedData.httpClient.get(url) {
                parameter("app", id)
                parameter("token", token)
                sessionCookie()
            }

            // the caller logs the failure (once, together with the other source)
            if (!response.status.isSuccess()) {
                throw IllegalStateException("apps.profile.get returned ${response.status}")
            }

            SharedData.json.parseToJsonElement(response.bodyAsText()).jsonObject
        } ?: throw IllegalStateException("apps.profile.get: no client token")
        if (responseJson["ok"]?.jsonPrimitiveOrNull?.booleanOrNull != true) {
            val error = responseJson["error"]?.jsonPrimitiveOrNull?.contentOrNull
            if (error == "app_not_found") throw AppNotFoundException(id, "apps.profile.get")
            throw IllegalStateException("apps.profile.get failed: $error")
        }
        return responseJson["app_profile"]?.jsonObjectOrNull
            ?: throw IllegalStateException("apps.profile.get returned no app_profile")
    }

    // Slack moved parts of the page (12/2026): the Configuration tab, with AppDirectoryAuthorizations (and
    // AppDirectoryBotUser), is loaded lazily from the `configPanelUrl` of this component
    // (/marketplace/<id>-<slug>?config_panel=1). Components missing on the page are read from there.
    private const val CONFIG_PANEL = "AppDetailConfigPanel"

    private suspend fun marketplaceData(id: String, needed: Set<String> = NEEDED_COMPONENTS): Map<String, JsonObject> {
        val page = readComponents(Constants.MARKETPLACE_URL + id, id, needed + CONFIG_PANEL, isPage = true)
        val components = page.filterKeys { it in needed }.toMutableMap()
        val missing = needed - components.keys
        val panelUrl = page[CONFIG_PANEL]?.get("configPanelUrl")?.jsonPrimitiveOrNull?.contentOrNull
        if (missing.isNotEmpty() && panelUrl != null) {
            val absolute = if (panelUrl.startsWith("http")) panelUrl else "https://slack.com$panelUrl"
            try {
                components += readComponents(absolute, id, missing, isPage = false)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // the page itself was read, its components are still worth returning
                logger.debug("Could not read the configuration panel of {}: {}", id, e.message)
            }
        }
        logger.debug("Found ${components.size} automount components for $id")
        return components
    }

    // the automount components in [needed] of one page; the page is streamed and only those are kept
    private suspend fun readComponents(url: String, id: String, needed: Set<String>, isPage: Boolean): Map<String, JsonObject> {
        val response = SharedData.httpClient.get(url) {
            if (SharedData.rawDCookie) {
                header("Cookie", "d=${Config.SLACK_SESSION_COOKIE}")
            } else {
                cookie("d", Config.SLACK_SESSION_COOKIE)
            }
            header(HttpHeaders.Accept, "text/html,application/xhtml+xml")
        }

        if (response.status == HttpStatusCode.NotFound && isPage) {
            // deleted apps, and apps that are not installed or listed anywhere, have no marketplace page
            throw AppNotFoundException(id, "marketplace")
        }
        if (!response.status.isSuccess()) {
            throw IllegalStateException("${if (isPage) "the marketplace page" else "the configuration panel"} returned ${response.status}")
        }

        // the panel may come as JSON that wraps the HTML (its quotes are escaped there), it is small
        if (response.contentType()?.match(ContentType.Application.Json) == true) {
            val body = response.bodyAsText()
            val texts = runCatching { jsonStrings(SharedData.json.parseToJsonElement(body)) }.getOrDefault(listOf(body))
            return buildMap {
                for (text in texts) putAll(componentsIn(ByteReadChannel(text), id, needed - keys))
            }
        }
        return componentsIn(response.bodyAsChannel(), id, needed)
    }

    private fun jsonStrings(element: JsonElement): List<String> = when (element) {
        is JsonPrimitive -> if (element.isString) listOf(element.content) else emptyList()
        is JsonArray -> element.flatMap(::jsonStrings)
        is JsonObject -> element.values.flatMap(::jsonStrings)
    }

    private suspend fun componentsIn(channel: ByteReadChannel, id: String, needed: Set<String>): Map<String, JsonObject> {
        val components = mutableMapOf<String, JsonObject>()
        if (needed.isEmpty()) return components

        while (!channel.isClosedForRead && components.size < needed.size) {
            try {
                channel.findString(COMPONENT_START) || break

                val componentName = channel.readUntil('"'.code.toByte(), maxLength = 200) ?: continue

                // The component name is followed by whitespace and data-automount-props, but some components have no
                // props (e.g. ModalContainer). The search stops at the end of the tag, before, it continued into the
                // next component and took its props (and logged a warning at the end of the page)
                if (!channel.findStringBefore(PROPS_START, '>'.code.toByte())) {
                    logger.debug("Component {} of {} has no props", componentName, id)
                    continue
                }

                if (componentName !in needed) {
                    // we don't need it, so we don't even store it
                    channel.skipUntil('"'.code.toByte())
                    continue
                }

                val props = channel.readUntil('"'.code.toByte(), maxLength = MAX_PROPS_LENGTH)
                if (props == null) {
                    logger.warn("Props of component $componentName of $id are too large, ignoring them")
                    channel.skipUntil('"'.code.toByte())
                    continue
                }

                try {
                    val json = SharedData.json.parseToJsonElement(decodeHtmlEntities(props))

                    components[componentName] = json.jsonObject
                } catch (e: Exception) {
                    logger.warn("Failed to parse props for component $componentName", e)
                }
            } catch (_: EOFException) {
                break
            }
        }

        // we stop reading as soon as we have everything, so cancel the rest of the download
        channel.cancel(null)
        return components
    }

    private val JsonElement.jsonPrimitiveOrNull get() = this as? JsonPrimitive
    private val JsonElement.jsonObjectOrNull get() = this as? JsonObject
    private val JsonElement.jsonArrayOrNull get() = this as? JsonArray

    private fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitiveOrNull?.contentOrNull
    private fun JsonObject?.flag(key: String): Boolean = this?.get(key)?.jsonPrimitiveOrNull?.booleanOrNull == true

    // reads until the delimiter, returns null (and stops reading) if the value is longer than maxLength
    private suspend fun ByteReadChannel.readUntil(delimiter: Byte, maxLength: Int): String? {
        val result = java.io.ByteArrayOutputStream()

        while (true) {
            val byte = readByte()

            if (byte == delimiter) {
                // the page is utf-8 (the old implementation converted every byte to a char, which broke non ascii names)
                return result.toString(Charsets.UTF_8)
            }
            if (result.size() >= maxLength) return null

            result.write(byte.toInt())
        }
    }

    private suspend fun ByteReadChannel.skipUntil(delimiter: Byte) {
        while (readByte() != delimiter) {
            // skip
        }
    }

    // like findString, but gives up (false) when the stop byte comes first
    private suspend fun ByteReadChannel.findStringBefore(target: String, stop: Byte): Boolean {
        var matched = 0
        while (true) {
            val byte = try {
                readByte()
            } catch (_: EOFException) {
                return false
            }
            if (byte == stop) return false
            val char = byte.toInt().toChar()
            if (char == target[matched]) {
                matched++
                if (matched == target.length) return true
            } else {
                matched = if (char == target[0]) 1 else 0
            }
        }
    }

    private suspend fun ByteReadChannel.findString(target: String): Boolean {
        var matched = 0

        while (true) {
            val byte = try {
                readByte().toInt().toChar()
            } catch (_: EOFException) {
                return false
            }

            if (byte == target[matched]) {
                matched++

                if (matched == target.length) {
                    return true
                }
            } else {
                matched = if (byte == target[0]) 1 else 0
            }
        }
    }

    private fun decodeHtmlEntities(value: String): String {
        return value
            .replace("&quot;", "\"")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            // &amp; must be last, otherwise "&amp;quot;" would become a quote instead of "&quot;"
            .replace("&amp;", "&")
    }

    fun removeFromCache(appId: String) {
        cache.remove(appId)
    }
}
