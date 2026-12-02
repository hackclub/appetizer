package com.fantamomo.slack.approver.model

data class DecisionResult(
    val status: RequestStatus,
    val reason: RequestDecisionReason,
    val relevantRestrictedScopes: List<String> = emptyList(),
    val relevantCommands: Map<String, String> = emptyMap(),
    val requiresManualReview: Boolean = false,
    val isRepeatedRequest: Boolean = false,
    val explanation: String = "",
    // only set if the request needs a review: optional scopes (with their original name and token type) without
    // which the request would have been approved automatically, so the requester can continue without them
    val optionalReviewScopes: List<ScopeIdentity> = emptyList(),
    // the scopes of relevantRestrictedScopes which were only decided by a catch-all rule (pattern `*`), they are
    // still relevant for the decision, but they are not highlighted in the review and log messages (every scope
    // without a more specific rule matches a catch-all rule, so highlighting them says nothing)
    val catchAllScopes: Set<String> = emptySet(),
) {
    // the restricted scopes that are shown (bold / in the "Restricted scopes" list)
    val shownRestrictedScopes: List<String>
        get() = relevantRestrictedScopes.filter { it !in catchAllScopes }
}
