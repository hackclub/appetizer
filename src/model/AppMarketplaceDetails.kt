package com.fantamomo.slack.approver.model

// everything we can find out about an app from the (undocumented) marketplace page and apps.profile.get,
// this is only fetched on demand (e.g. for the info modal) and never cached for a long time, because it can be large
data class AppMarketplaceDetails(
    val info: AppInfo,
    val name: String?,
    val botUsername: String?,
    // ids of the public channels the bot user is in
    val channelIds: List<String>,
    // users who authorized (installed) the app
    val authorizations: List<AppAuthorization>,
    val globalShortcuts: List<AppShortcut>,
    val messageShortcuts: List<AppShortcut>,
    val commands: List<AppCommandDetail>,
    val mcpServers: List<AppMcpServer>,
    // human readable list of what the app is allowed to do (from the marketplace auth summary)
    val permissions: List<String>,
    val isCallsApp: Boolean,
    val isOrgReadyApp: Boolean,
    val supportsEnterpriseManagedAuthorization: Boolean,
    // the rest of apps.profile.get and the marketplace page (see also slack-apps-info and app-radar)
    val profile: AppProfileDetails = AppProfileDetails(),
)

data class AppProfileDetails(
    val developerName: String? = null,
    // who installed the app (installation_summary or auth.created_by)
    val installerId: String? = null,
    // the collaborators of the app (owner_ids), only filled for apps of this organisation
    val collaboratorIds: List<String> = emptyList(),
    // the bot scopes which are granted at the moment
    val grantedBotScopes: List<String> = emptyList(),
    // unix seconds, when the current authorization was created
    val lastAuthorizedAt: Long? = null,
    // e.g. workspace_only, org_installed, org_ready
    val orgStatus: String? = null,
    val categories: List<String> = emptyList(),
    val isDirectoryPublished: Boolean = false,
    val isDistributed: Boolean = false,
    val isWorkflowApp: Boolean = false,
    val isSlackIntegration: Boolean = false,
    // legacy workspace app (xoxa tokens)
    val isLegacyWorkspaceApp: Boolean = false,
    val homeTabEnabled: Boolean = false,
    val messagesTabEnabled: Boolean = false,
    val supportUrl: String? = null,
    val configUrl: String? = null,
    val companyLocation: String? = null,
    val hasDataRetentionPolicy: Boolean = false,
    // from the marketplace page
    val pricing: String? = null,
    val languages: List<String> = emptyList(),
    val supportEmail: String? = null,
    val isSlackOwned: Boolean = false,
)

data class AppAuthorization(
    val userId: String?,
    val userDisplayName: String?,
    // unix timestamp in seconds
    val date: Long?,
    val description: String?,
)

data class AppShortcut(
    val name: String,
    val description: String,
    val callbackId: String?,
)

data class AppCommandDetail(
    val name: String,
    val description: String,
    val usageHint: String,
    // the request url the command is sent to
    val url: String?,
)

data class AppMcpServer(
    val name: String,
    val url: String?,
    val toolCount: Int,
)
