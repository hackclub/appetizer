package com.fantamomo.slack.approver.decision

import com.fantamomo.slack.approver.model.*

// all the infos the DecisionEngine gets to decide what it should do
data class DecisionContext(
    val request: AppRequested,
    val isUserVerified: Boolean,
    val scopeRules: List<ScopeRule> = emptyList(),
    // the custom rules of the requesting user, they take precedence over the scope rules
    val userRules: List<CustomUserRule> = emptyList(),
    // whether the app restriction blocks this particular request.
    val isAppRestricted: Boolean,
    // protected apps are never approved automatically, only admins can approve them
    val isAppProtected: Boolean = false,
    val previousRequests: List<PreviousRequestRecord>,
    val commands: List<SlashCommand>,
    val commandsAllReadyInUse: Map<String, String>,
    // currently not used in the decision
    val unfurlDomains: Set<String>,
    val appInfo: AppInfo?
) {
    val restrictedScopes: List<RestrictedScope>
        get() = scopeRules.map { RestrictedScope.fromScopeRule(it) }
}
