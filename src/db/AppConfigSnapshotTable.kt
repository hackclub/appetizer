package com.fantamomo.slack.approver.db

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.timestamp

// the last known configuration of every approved app, to find changes that do not need a new approval request
// (see com.fantamomo.slack.approver.manager.AppChangeManager)
object AppConfigSnapshotTable : Table("app_config_snapshot") {
    val appId = varchar("app_id", 20)
        .comment("The app id")

    val requestId = varchar("request_id", 20)
        .comment("The approved request this configuration belongs to (changes are reported in its thread)")

    val snapshot = text("snapshot")
        .comment("The last known (and reported) configuration as JSON")

    val pendingSnapshot = text("pending_snapshot")
        .nullable()
        .comment("A changed configuration that was seen once, it is reported when it is seen a second time")

    val checkedAt = timestamp("checked_at")
        .comment("When the app was last checked")

    val updatedAt = timestamp("updated_at")
        .comment("When the snapshot was last changed")

    override val primaryKey = PrimaryKey(appId)
}
