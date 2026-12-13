package com.fantamomo.slack.approver.decision

import com.fantamomo.slack.approver.model.*

// The main class that decides whether a request should be approved, denied, or forwarded for manual review.
//
// It follows these rules:
// 1. If Slack has already resolved the request through automation, we cannot do anything
// 2. If an app restriction blocks this request, the request is denied.
// 3. If the request is for an enterprise-wide installation, the request is denied and requires manual approval.
// 4. If an identical request (with the same scopes) was previously denied and has not been undone, the request is denied again.
// 5. If the application requests a command that is already registered by another application, the request is denied.
// 6. Each requested scope is evaluated against the custom rules of the requesting user and the configured scope rules.
//    A matching custom user rule always takes precedence over the scope rules (and the user's verification status).
//    Depending on its action, a custom user rule:
//    - ALLOW: allows the scope, even if a scope rule blocks it
//    - SKIP_REVIEW: allows the scope without a review (and without verification), but blocked scopes stay blocked
//    - TREAT_AS_VERIFIED: evaluates the scope rules as if the user was verified (review and block still apply)
//    - REVIEW / BLOCK: see a) and b)
//    a) If the request contains at least one scope blocked by a custom user rule, the request is denied.
//    b) If the request contains at least one scope a custom user rule requires a review for, the request is forwarded for review.
// 7. If all restricted scopes in the request were previously approved for the user (same scope and token type),
//    the request is automatically approved. Blocked scopes are never approved this way.
// 8. If the request contains at least one blocked scope, the request is denied.
// 9. If the request contains at least one scope requiring manual review, the request is forwarded for review.
// 10. If the user is unverified and requests scopes that are not explicitly allowed for unverified users, the request is denied.
// 11. Otherwise, the request is automatically approved (if a custom user rule allowed an otherwise not allowed scope, this is the reason).
// 12. If the request would be approved automatically, but the app is protected, it is forwarded for review (only admins can approve it).
// 13. If the request is forwarded for review, but it would be approved automatically without some of its optional
//     scopes, these scopes are reported in optionalReviewScopes, so the requester can continue without them.
object DecisionEngine {

    fun evaluate(context: DecisionContext): DecisionResult {
        val result = evaluateWithProtection(context)

        // 13. the requester may continue without the optional scopes which are the only reason for the review
        if (result.status == RequestStatus.PENDING_REVIEW) {
            val optionalReviewScopes = findOptionalReviewScopes(context, result)
            if (optionalReviewScopes.isNotEmpty()) {
                return result.copy(optionalReviewScopes = optionalReviewScopes)
            }
        }
        return result
    }

    // returns the optional scopes without which the request would be approved automatically, or an empty list if
    // the request would not be approved automatically even without them (or if it has no such optional scopes)
    private fun findOptionalReviewScopes(context: DecisionContext, initial: DecisionResult): List<ScopeIdentity> {
        // a protected app can only be approved by an admin, leaving out scopes does not change that
        if (initial.reason == RequestDecisionReason.PROTECTED_APPLICATION) return emptyList()

        var remaining = context.request.scopes
        val dropped = mutableListOf<SlackScope>()
        var result = initial
        // dropping scopes can lead to a different rule deciding (e.g. a custom user rule review first, then a scope
        // rule review), so we repeat until the request is no longer forwarded for review
        while (result.status == RequestStatus.PENDING_REVIEW) {
            if (result.reason == RequestDecisionReason.PROTECTED_APPLICATION) return emptyList()
            val relevant = result.relevantRestrictedScopes.mapTo(HashSet()) { it.trim() }
            val toDrop = remaining.filter { it.isOptional && it.name.trim() in relevant }
            // at least one scope requiring the review is not optional
            if (toDrop.isEmpty() || relevant.any { name -> remaining.any { !it.isOptional && it.name.trim() == name } }) {
                return emptyList()
            }
            dropped += toDrop
            remaining = remaining - toDrop.toSet()
            result = evaluateWithProtection(context.copy(request = context.request.copy(scopes = remaining)))
        }

        if (result.status != RequestStatus.APPROVED || result.reason == RequestDecisionReason.SLACK_AUTOMATION) return emptyList()
        return dropped.map { ScopeIdentity(it.name, it.tokenType) }
    }

    private fun evaluateWithProtection(context: DecisionContext): DecisionResult {
        val result = evaluateRules(context)

        // 12. protected apps can only be approved by admins
        if (context.isAppProtected && result.status == RequestStatus.APPROVED && result.reason != RequestDecisionReason.SLACK_AUTOMATION) {
            return DecisionResult(
                status = RequestStatus.PENDING_REVIEW,
                reason = RequestDecisionReason.PROTECTED_APPLICATION,
                relevantRestrictedScopes = result.relevantRestrictedScopes,
                catchAllScopes = result.catchAllScopes,
                requiresManualReview = true,
                explanation = "The application is protected and can only be approved by an admin (it would have been approved: ${result.explanation})"
            )
        }
        return result
    }

    private fun evaluateRules(context: DecisionContext): DecisionResult {
        val catchAll = mutableSetOf<String>()
        val result = evaluateRules(context, catchAll)
        val catchAllScopes = result.relevantRestrictedScopes.filterTo(LinkedHashSet()) { it in catchAll }
        return if (catchAllScopes.isEmpty()) result else result.copy(catchAllScopes = catchAllScopes)
    }

    // catchAll: gets the names of the scopes whose deciding rule is a catch-all rule
    private fun evaluateRules(context: DecisionContext, catchAll: MutableSet<String>): DecisionResult {

        // 1. if the request was resolved by slack automation, we cannot do anything, so return the resolution status
        val resolutionStatus = context.request.resolution?.status?.lowercase()?.let { status -> SlackResolution.entries.find { status == it.value } }
        if (resolutionStatus != null && resolutionStatus != SlackResolution.PENDING) {
            return DecisionResult(
                status = if (resolutionStatus == SlackResolution.APPROVED) RequestStatus.APPROVED else RequestStatus.DENIED,
                reason = RequestDecisionReason.SLACK_AUTOMATION,
                explanation = "The request was ${resolutionStatus.value} by slack automation."
            )
        }

        // 2. permanent restrictions block all requests. slack gates new requests for scope-based restrictions.
        if (context.isAppRestricted) {
            return DecisionResult(
                status = RequestStatus.DENIED,
                reason = RequestDecisionReason.RESTRICTED_APPLICATION,
                explanation = "The application is restricted from being installed."
            )
        }

        // 3. if the request is for an enterprise installation, deny the request
        if (context.request.enterprise != null) {
            return DecisionResult(
                status = RequestStatus.DENIED,
                reason = RequestDecisionReason.ENTERPRISE_INSTALL,
                explanation = "Enterprise installations require manual approval."
            )
        }

        val currentScopes = context.request.scopes.map {
            ScopeIdentity(it.name.trim().lowercase(), it.tokenType.trim().lowercase())
        }.toSet()

        val isRepeatedDenied = context.previousRequests.any { prev ->
            if (prev.isEnterprise) return@any false
            val wasDenied = (prev.status == RequestStatus.DENIED ||
                    prev.resolution == RequestDecision.DENIED ||
                    prev.resolution == RequestDecision.RESTRICTED) &&
                    prev.resolution != RequestDecision.UNDONE
            if (!wasDenied) return@any false
            val prevScopes = prev.scopes.map {
                ScopeIdentity(it.name.trim().lowercase(), it.tokenType.trim().lowercase())
            }.toSet()
            prevScopes == currentScopes
        }

        // 4. if the request has been previously denied with the same scopes, deny the request
        if (isRepeatedDenied) {
            return DecisionResult(
                status = RequestStatus.DENIED,
                reason = RequestDecisionReason.PREVIOUSLY_DENIED,
                isRepeatedRequest = true,
                explanation = "An identical request with the same scopes was previously denied."
            )
        }

        val commandsInUse = context.commandsAllReadyInUse

        // 5. if any command of the app is already in use be another app, we decline
        if (commandsInUse.isNotEmpty()) {
            return DecisionResult(
                status = RequestStatus.DENIED,
                reason = RequestDecisionReason.COMMAND_ALREADY_IN_USE,
                explanation = "One or more commands are already in use by another app.",
                relevantCommands = commandsInUse
            )
        }

        // 6. check all the scopes using rule evaluation, the custom rules of the user take precedence over the scope rules
        val blockedScopes = mutableListOf<String>()
        val reviewScopes = mutableListOf<String>()
        val unallowedForUnverifiedScopes = mutableListOf<String>()

        val userBlockedScopes = mutableListOf<String>()
        val userReviewScopes = mutableListOf<String>()
        // scopes which would not be allowed by the scope rules, but are allowed by a custom user rule
        val userAllowedOverriddenScopes = mutableListOf<String>()
        val appliedUserRules = mutableSetOf<CustomUserRule>()
        // the scopes (with their token type) which would need a review or are not allowed for unverified users,
        // used to check if they were previously approved
        val reviewOrUnverifiedIdentities = mutableSetOf<ScopeIdentity>()

        for ((name, _, _, tokenType1) in context.request.scopes) {
            val scopeName = name.trim()
            val tokenType = tokenType1.trim()
            val identity = ScopeIdentity(scopeName.lowercase(), tokenType.lowercase())

            val globalRule = findScopeRule(context, scopeName, tokenType)
            val globalAction = globalRule?.action

            val userRule = context.userRules
                .filter { rule -> rule.matches(context.request.user.id, scopeName, tokenType) }
                .minWithOrNull(CustomUserRulePrecedenceComparator)

            // the rule which decides the scope, used to know if a scope was only decided by a catch-all rule
            val decidingMatcher = when {
                userRule == null -> globalRule?.matcher
                // these user rules only change how the scope rules are applied
                userRule.action == UserRuleAction.SKIP_REVIEW || userRule.action == UserRuleAction.TREAT_AS_VERIFIED ->
                    (if (userRule.action == UserRuleAction.TREAT_AS_VERIFIED && !context.isUserVerified)
                        findScopeRule(context, scopeName, tokenType, isVerified = true) else globalRule)?.matcher
                        ?: userRule.matcher
                else -> userRule.matcher
            }
            if (decidingMatcher is ScopeMatcher.AllScopeMatcher) catchAll += scopeName

            if (userRule != null) {
                appliedUserRules += userRule
                val allowedWithoutUserRule = globalAction == RuleAction.ALLOW ||
                        (globalAction == null && context.isUserVerified)
                when (userRule.action) {
                    UserRuleAction.BLOCK -> userBlockedScopes.add(scopeName)
                    UserRuleAction.REVIEW -> userReviewScopes.add(scopeName)
                    UserRuleAction.ALLOW -> {
                        if (!allowedWithoutUserRule) userAllowedOverriddenScopes.add(scopeName)
                    }

                    // the user does not need a review (or verification), but blocked scopes stay blocked
                    UserRuleAction.SKIP_REVIEW -> when (globalAction) {
                        RuleAction.BLOCK -> blockedScopes.add(scopeName)
                        RuleAction.REVIEW -> userAllowedOverriddenScopes.add(scopeName)
                        RuleAction.ALLOW -> { /* explicitly allowed */ }
                        null -> if (!context.isUserVerified) userAllowedOverriddenScopes.add(scopeName)
                    }

                    // the scope rules are evaluated as if the user was verified
                    UserRuleAction.TREAT_AS_VERIFIED -> {
                        val verifiedAction =
                            if (context.isUserVerified) globalAction
                            else evaluateScopeRules(context, scopeName, tokenType, isVerified = true)
                        when (verifiedAction) {
                            RuleAction.BLOCK -> blockedScopes.add(scopeName)
                            RuleAction.REVIEW -> {
                                reviewScopes.add(scopeName)
                                reviewOrUnverifiedIdentities.add(identity)
                            }
                            RuleAction.ALLOW, null ->
                                if (!allowedWithoutUserRule) userAllowedOverriddenScopes.add(scopeName)
                        }
                    }
                }
                continue
            }

            when (globalAction) {
                RuleAction.BLOCK -> blockedScopes.add(scopeName)
                RuleAction.REVIEW -> {
                    reviewScopes.add(scopeName)
                    reviewOrUnverifiedIdentities.add(identity)
                }
                RuleAction.ALLOW -> { /* explicitly allowed */ }
                // no rule matches, so the scope is only allowed for verified users
                null -> if (!context.isUserVerified) {
                    unallowedForUnverifiedScopes.add(scopeName)
                    reviewOrUnverifiedIdentities.add(identity)
                }
            }
        }

        fun appliedUserRuleIds(filter: (UserRuleAction) -> Boolean) = appliedUserRules
            .filter { filter(it.action) }
            .map { it.id }
            .sorted()
            .joinToString(", ") { "#$it" }

        // 6a. if a custom user rule blocks at least one scope, deny the request
        if (userBlockedScopes.isNotEmpty()) {
            return DecisionResult(
                status = RequestStatus.DENIED,
                reason = RequestDecisionReason.CUSTOM_USER_RULE,
                relevantRestrictedScopes = userBlockedScopes.distinct(),
                requiresManualReview = false,
                explanation = "The request was denied by a custom rule for this user (${appliedUserRuleIds { it == UserRuleAction.BLOCK }})."
            )
        }

        // 6b. if a custom user rule requires a review for at least one scope, send to manual review
        if (userReviewScopes.isNotEmpty()) {
            return DecisionResult(
                status = RequestStatus.PENDING_REVIEW,
                reason = RequestDecisionReason.CUSTOM_USER_RULE,
                relevantRestrictedScopes = userReviewScopes.distinct(),
                requiresManualReview = true,
                explanation = "A custom rule for this user requires a manual review (${appliedUserRuleIds { it == UserRuleAction.REVIEW }})."
            )
        }

        val previousApprovedRequests = context.previousRequests.filter { prev ->
            !prev.isEnterprise && (prev.status == RequestStatus.APPROVED || prev.resolution == RequestDecision.APPROVED)
        }
        // compared with the token type, because e.g. a user token `chat:write` (posting as the user)
        // is something completely different from a bot token `chat:write`
        val previouslyApprovedScopes = previousApprovedRequests
            .flatMap { it.scopes.map { s -> ScopeIdentity(s.name.trim().lowercase(), s.tokenType.trim().lowercase()) } }
            .toSet()

        // blocked scopes can never be approved automatically, even if they were approved before the rule was added
        if (previousApprovedRequests.isNotEmpty() && blockedScopes.isEmpty()) {
            val newlyRestrictedScopes = reviewOrUnverifiedIdentities.filter { it !in previouslyApprovedScopes }
            // 7. if the request has been previously approved with some restricted scopes, but no new restricted scopes, approve the request
            if (newlyRestrictedScopes.isEmpty()) {
                return if (context.isUserVerified) {
                    DecisionResult(
                        status = RequestStatus.APPROVED,
                        reason = RequestDecisionReason.USER_VERIFIED,
                        explanation = "Request automatically approved: all requested restricted scopes were previously approved for this user."
                    )
                } else {
                    DecisionResult(
                        status = RequestStatus.APPROVED,
                        reason = RequestDecisionReason.USER_UNVERIFIED_ALLOWED_SCOPES,
                        explanation = "Request automatically approved: all requested scopes were previously approved."
                    )
                }
            }
        }

        // 8. if the request contains at least one blocked scope, deny the request
        if (blockedScopes.isNotEmpty()) {
            return DecisionResult(
                status = RequestStatus.DENIED,
                reason = RequestDecisionReason.RESTRICTED_SCOPE,
                relevantRestrictedScopes = blockedScopes.distinct(),
                requiresManualReview = false,
                explanation = "The request contains restricted scopes that cannot be approved."
            )
        }

        // 9. if the request contains reviewable scopes, send to manual review
        if (reviewScopes.isNotEmpty()) {
            return DecisionResult(
                status = RequestStatus.PENDING_REVIEW,
                reason = RequestDecisionReason.RESTRICTED_SCOPE,
                relevantRestrictedScopes = reviewScopes.distinct(),
                requiresManualReview = true,
                explanation = "The request contains restricted scopes requiring manual review."
            )
        }

        // 10. if the user is unverified and has scopes not explicitly allowed, deny
        if (unallowedForUnverifiedScopes.isNotEmpty()) {
            return DecisionResult(
                status = RequestStatus.DENIED,
                reason = RequestDecisionReason.USER_UNVERIFIED,
                relevantRestrictedScopes = unallowedForUnverifiedScopes.distinct(),
                requiresManualReview = false,
                explanation = "User is not verified and some requested scopes are not explicitly allowed for unverified users."
            )
        }

        // 11. approve the request
        return if (userAllowedOverriddenScopes.isNotEmpty()) {
            DecisionResult(
                status = RequestStatus.APPROVED,
                reason = RequestDecisionReason.CUSTOM_USER_RULE,
                relevantRestrictedScopes = userAllowedOverriddenScopes.distinct(),
                explanation = "Request automatically approved because a custom rule for this user allows the otherwise not approved scopes (${appliedUserRuleIds { it.canOverride }})."
            )
        } else if (context.isUserVerified) {
            DecisionResult(
                status = RequestStatus.APPROVED,
                reason = RequestDecisionReason.USER_VERIFIED,
                explanation = "Request automatically approved for verified user."
            )
        } else {
            DecisionResult(
                status = RequestStatus.APPROVED,
                reason = RequestDecisionReason.USER_UNVERIFIED_ALLOWED_SCOPES,
                explanation = "Request automatically approved because all requested scopes are allowed for unverified users."
            )
        }
    }

    // returns the action of the scope rule with the highest precedence, or null if no scope rule matches
    private fun evaluateScopeRules(
        context: DecisionContext,
        scopeName: String,
        tokenType: String,
        isVerified: Boolean = context.isUserVerified
    ): RuleAction? = findScopeRule(context, scopeName, tokenType, isVerified)?.action

    // the scope rule with the highest precedence, or null if no scope rule matches
    private fun findScopeRule(
        context: DecisionContext,
        scopeName: String,
        tokenType: String,
        isVerified: Boolean = context.isUserVerified
    ): ScopeRule? = findScopeRule(context.scopeRules, scopeName, tokenType, isVerified)

    // the scope rule with the highest precedence, or null if no scope rule matches
    // (also used by the public Scope Policy tab, so it shows exactly what the decision would be)
    fun findScopeRule(
        rules: List<ScopeRule>,
        scopeName: String,
        tokenType: String,
        isVerified: Boolean
    ): ScopeRule? =
        rules
            .filter { rule -> rule.matches(scopeName, tokenType, isVerified) }
            .minWithOrNull(ScopeRulePrecedenceComparator)
}
