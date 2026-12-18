package com.fantamomo.slack.approver.model

// one entry of admin.apps.installed.list, only the parts we use (the list has thousands of apps)
data class InstalledAppEntry(
    val id: String,
    val name: String,
    // true if the app was created and is managed by another app (e.g. ChatGPT, Vercel or Superagent)
    val isManaged: Boolean,
    // the name of the managing app, slack does not give its id here
    val managerAppName: String?,
    val declaredBotScopes: List<String>,
    val declaredUserScopes: List<String>,
    val socketMode: Boolean,
    val mcpEnabled: Boolean,
    val isDirectoryApproved: Boolean,
    // unix seconds
    val createdAt: Long?,
    val functionCount: Int,
    val workflowCount: Int,
)

// the apps one user installed (admin.apps.installed.list with user_id), complete is false if a page failed
data class UserInstalledApps(val apps: List<InstalledAppEntry>, val complete: Boolean)

enum class OrgDecisionStatus { APPROVED, RESTRICTED }

// the decision of the organisation as Slack has it (admin.apps.approved.list / admin.apps.restricted.list),
// this includes decisions made directly in the admin settings, outside this bot
data class OrgDecision(
    val status: OrgDecisionStatus,
    val resolvedBy: String?,
    // e.g. "user"
    val resolvedByType: String?,
    // unix seconds
    val resolvedAt: Long?,
    val scopeCount: Int,
    val domains: List<String>,
)

// the app which manages another app. Either part can be unknown: requests only have the id, the installed list only
// has the name, and some installed apps only have the flag
data class ManagerApp(val id: String?, val name: String?) {
    val label: String get() = name ?: id ?: "an unknown app"
}
