package com.fantamomo.slack.approver.db

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.timestamp

// when the marketplace page of an installed app was last read for app_authorization, so the index continues where it
// stopped after a restart (see com.fantamomo.slack.approver.manager.UserAppsIndex)
object AppAuthorizationCheckTable : Table("app_authorization_check") {
    val appId = varchar("app_id", 20)
        .comment("The app id")

    val checkedAt = timestamp("checked_at")
        .comment("When the marketplace page of the app was last read successfully")

    override val primaryKey = PrimaryKey(appId)
}
