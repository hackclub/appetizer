package com.fantamomo.slack.approver.db

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.timestamp

// the message Slack posted for a request in the approvals channel (e.g. #slack-app-approvals), and the reaction we
// added to it (see com.fantamomo.slack.approver.manager.ApprovalsChannelManager)
object ApprovalMessageTable : Table("approval_message") {
    val requestId = varchar("request_id", 20)
        .comment("The request id")

    val channelId = varchar("channel_id", 20)
        .comment("The approvals channel")

    val messageTs = varchar("message_ts", 30)
        .comment("The ts of the message Slack posted for the request")

    val reaction = varchar("reaction", 50)
        .nullable()
        .comment("The reaction we added to the message (to remove it when the outcome changes)")

    val updatedAt = timestamp("updated_at")
        .comment("When this row was last changed")

    init {
        index(false, channelId, messageTs)
    }

    override val primaryKey = PrimaryKey(requestId)
}
