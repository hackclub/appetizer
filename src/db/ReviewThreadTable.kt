package com.fantamomo.slack.approver.db

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.timestamp

// threads people started in the review channel (not the review messages of the bot), they are linked in the anchor
// message until they are finished (see com.fantamomo.slack.approver.manager.ReviewAnchorManager)
object ReviewThreadTable : Table("review_thread") {
    val channelId = varchar("channel_id", 20)
        .comment("The channel of the thread")

    val threadTs = varchar("thread_ts", 30)
        .comment("The ts of the message which started the thread")

    val userId = varchar("user_id", 20)
        .nullable()
        .comment("Who started the thread")

    val excerpt = varchar("excerpt", 200)
        .comment("The beginning of the message (without mentions), shown in the anchor message")

    val createdAt = timestamp("created_at")
        .comment("When the thread was started")

    val lastActivityAt = timestamp("last_activity_at")
        .comment("When the last reply was written, the thread is finished automatically after some time without a reply")

    val finishedAt = timestamp("finished_at")
        .nullable()
        .comment("When the thread was marked as finished, null if it is still open")

    val finishedBy = varchar("finished_by", 20)
        .nullable()
        .comment("Who marked the thread as finished (AUTO if it was finished automatically)")

    init {
        index(false, finishedAt)
    }

    override val primaryKey = PrimaryKey(channelId, threadTs)
}
