package com.fantamomo.slack.approver.model

import kotlin.time.Instant

// one entry of the history of a request (see InstallRequestHistoryTable)
data class RequestHistoryEntry(
    val status: String,
    val actorId: String?,
    // e.g. ADMIN, USER, BOT, SLACK
    val actorType: String,
    // e.g. APPROVE, DENY, WITHDRAW, AUTO_APPROVE_VERIFIED
    val action: String,
    val reason: String?,
    val message: String?,
    val createdAt: Instant,
)

// another app which registered the same slash command (from the command index)
data class CommandOwner(
    val appId: String,
    val active: Boolean,
)

// the state of the configuration monitoring of an approved app (see AppChangeManager)
data class AppConfigMonitorState(
    // the approved request the configuration belongs to
    val requestId: String,
    val checkedAt: Instant,
    val updatedAt: Instant,
    // a changed configuration was seen once and is reported when it is seen again
    val hasPendingChange: Boolean,
)
