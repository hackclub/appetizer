package com.fantamomo.slack.approver.db

import org.jetbrains.exposed.v1.core.Table

// who authorized which installed app, read from the marketplace page of the app
// (see com.fantamomo.slack.approver.manager.UserAppsIndex)
object AppAuthorizationTable : Table("app_authorization") {
    val appId = varchar("app_id", 20)
        .comment("The app id")

    val userId = varchar("user_id", 20)
        .comment("The user who authorized the app")

    val authorizedAt = long("authorized_at")
        .nullable()
        .comment("When the user authorized the app (unix seconds, as the marketplace page shows it)")

    init {
        index(false, userId)
    }

    override val primaryKey = PrimaryKey(appId, userId)
}
