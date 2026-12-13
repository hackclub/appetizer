package com.fantamomo.slack.approver.model

import kotlin.time.Instant

// an app which can not be uninstalled or restricted by anyone, and only admins can approve it
data class ProtectedApp(
    val appId: String,
    val appName: String?,
    val protectedBy: String,
    val protectedAt: Instant,
    val reason: String?,
)

// the restriction of an app, as stored in our database
data class AppRestrictionInfo(
    val appId: String,
    val appName: String,
    val restrictedBy: String,
    val restrictedAt: Instant,
    val reason: String?,
    val type: AppRestrictionType = AppRestrictionType.PERMANENT,
) {
    // Slack allows new requests after scopes change. Pending requests created before
    // the restriction may still be processed locally, so keep blocking those.
    fun blocksRequest(requestedAt: Long): Boolean =
        type == AppRestrictionType.PERMANENT || requestedAt < restrictedAt.epochSeconds
}
