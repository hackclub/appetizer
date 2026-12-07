package com.fantamomo.slack.approver.decision

import com.fantamomo.slack.approver.manager.KnownScope
import com.fantamomo.slack.approver.model.RuleAction
import com.fantamomo.slack.approver.model.ScopeMatcher
import com.fantamomo.slack.approver.model.ScopeRule

// Resolves what App Approver's scope rules do with every known scope, for the public Scope Policy tab.
// Uses the same rule lookup as the DecisionEngine. Custom user rules, previous approvals and app specific things
// (restricted/protected apps, commands) are not part of the policy, they depend on the user or the app.
object ScopePolicy {

    enum class Outcome { BLOCKED, REVIEW, ALLOWED }

    data class Entry(
        val scope: KnownScope,
        // null if the outcome is the same for all token types the scope can be requested with
        val tokenType: String?,
        val outcome: Outcome,
        // the scope rule which decides the scope (never the catch-all *), null if none
        val rule: ScopeRule?,
        // true if no scope rule decides and the scope is only blocked because the user is not verified
        val needsVerification: Boolean = false,
    ) {
        val displayName: String get() = if (tokenType == null) scope.name else "${scope.name} ($tokenType)"
    }

    fun resolve(scopes: Collection<KnownScope>, rules: List<ScopeRule>, isVerified: Boolean): List<Entry> {
        val enabledRules = rules.filter { it.enabled }
        return scopes.flatMap { scope ->
            val types = scope.requestTokenTypes.ifEmpty { listOf("bot", "user") }
            val perType = types.map { type -> resolve(scope, type, enabledRules, isVerified) }
            val first = perType.first()
            val same = perType.all {
                it.outcome == first.outcome && it.rule?.id == first.rule?.id &&
                        it.needsVerification == first.needsVerification
            }
            if (same) listOf(first.copy(tokenType = null)) else perType
        }
    }

    private fun resolve(scope: KnownScope, tokenType: String, rules: List<ScopeRule>, isVerified: Boolean): Entry {
        val rule = DecisionEngine.findScopeRule(rules, scope.name, tokenType, isVerified)
        // the catch-all rule is described in plain words instead of being shown as a rule
        val explicitRule = rule?.takeUnless { it.matcher is ScopeMatcher.AllScopeMatcher }
        val outcome = when (rule?.action) {
            RuleAction.BLOCK -> Outcome.BLOCKED
            RuleAction.REVIEW -> Outcome.REVIEW
            RuleAction.ALLOW -> Outcome.ALLOWED
            // without any rule a scope is only allowed for verified users (DecisionEngine step 10)
            null -> if (isVerified) Outcome.ALLOWED else Outcome.BLOCKED
        }
        return Entry(scope, tokenType, outcome, explicitRule, needsVerification = rule == null && !isVerified)
    }
}
