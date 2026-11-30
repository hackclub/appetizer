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
)
