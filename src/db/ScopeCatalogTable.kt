package com.fantamomo.slack.approver.db

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.timestamp

// the last successfully fetched list of all Slack scopes, used when the list can not be fetched on startup
// (see com.fantamomo.slack.approver.manager.SlackScopeCatalog)
object ScopeCatalogTable : Table("scope_catalog") {
    val name = varchar("name", 50)
        .comment("Where the list comes from (currently only 'slack_docs')")

    val content = text("content")
        .comment("The list of scopes as JSON (name, description, token_types)")

    val fetchedAt = timestamp("fetched_at")
        .comment("When the list was fetched")

    override val primaryKey = PrimaryKey(name)
}
