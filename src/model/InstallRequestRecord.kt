package com.fantamomo.slack.approver.model

import kotlin.time.Instant

data class InstallRequestRecord(
    val requestId: String,
    val appId: String,
    val appName: String,
    val appDescription: String,
    val appUrl: String?,
    val developerType: AppDevelopmentType,
    val userId: String,
    val teamId: String?,
    val enterpriseId: String?,
    val message: String?,
    val isUserAppCollaborator: Boolean,
    val requestedAt: Long,
    val userVerified: Boolean,
    val altOwner: String?,
    val automaticDecision: RequestStatus,
    val automaticDecisionReason: RequestDecisionReason?,
    val status: RequestStatus,
    val resolvedBy: String?,
    val resolvedAt: Instant?,
    val resolutionMessage: String?,
    val resolution: RequestDecision?,
    val reviewChannelId: String?,
    val reviewMessageTs: String?,
    val scopes: List<ScopeIdentity>,
    val slackResolution: SlackResolution?,

    // used in the "value" of buttons in the home view and review threads, to only allow the newest state to be clicked
    // (to prevent buttons clicked on an older state)
    val stateId: String?,

    // the optional scopes of the request, they can be left out when the request is approved
    val optionalScopes: Set<ScopeIdentity> = emptySet(),
    // optional scopes which are the only reason this request needs a review, the requester can continue without them
    val optionalReviewScopes: Set<ScopeIdentity> = emptySet(),
    // optional scopes which were left out when the request was approved (they were not granted)
    val excludedScopes: Set<ScopeIdentity> = emptySet(),
    // the descriptions of the scopes (from slack)
    val scopeDescriptions: Map<ScopeIdentity, String> = emptyMap(),
    // the app which manages this app and made the request for it (e.g. ChatGPT or Vercel create apps for their users)
    val managerAppId: String? = null,
) {
    // the scopes which are granted when the request is approved without the given optional scopes
    fun grantedScopes(excluded: Set<ScopeIdentity> = excludedScopes): List<ScopeIdentity> =
        scopes.filter { it !in excluded }
}