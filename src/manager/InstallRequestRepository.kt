package com.fantamomo.slack.approver.manager

import com.fantamomo.slack.approver.data.Config
import com.fantamomo.slack.approver.db.*
import com.fantamomo.slack.approver.model.*
import com.fantamomo.slack.approver.utils.randomString
import io.ktor.utils.io.*
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.toSet
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.r2dbc.*
import org.slf4j.LoggerFactory
import kotlin.time.Clock

// has methods to store, retrieve and many more things for the install request table
object InstallRequestRepository {

    private val logger = LoggerFactory.getLogger(InstallRequestRepository::class.java)

    suspend fun isAppRestricted(appId: String): Boolean {
        return try {
            DatabaseManager.transaction {
                AppRestrictionTable.select(AppRestrictionTable.appId)
                    .where { (AppRestrictionTable.appId eq appId) and (AppRestrictionTable.deleted eq false) }
                    .singleOrNull() != null
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while checking if app $appId is restricted", e)
            throw e
        }
    }

    suspend fun restrictApp(
        appId: String,
        appName: String,
        restrictedBy: String,
        reason: String?,
        type: AppRestrictionType,
    ) {
        try {
            DatabaseManager.transaction {
                saveAppRestriction(AppRestrictionInfo(appId, appName, restrictedBy, Clock.System.now(), reason, type))
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while restricting app $appId", e)
            throw e
        }
    }

    private suspend fun saveAppRestriction(restriction: AppRestrictionInfo) {
        AppRestrictionTable.upsert(
            AppRestrictionTable.appId,
            where = { AppRestrictionTable.appId eq restriction.appId }
        ) {
            it[appId] = restriction.appId
            it[appName] = restriction.appName
            it[restrictedBy] = restriction.restrictedBy
            it[restrictedAt] = restriction.restrictedAt
            it[reason] = restriction.reason
            it[restrictionType] = restriction.type
            it[deleted] = false
        }
    }

    suspend fun unrestrictApp(appId: String) {
        try {
            DatabaseManager.transaction {
                AppRestrictionTable.update({ AppRestrictionTable.appId eq appId }) {
                    it[deleted] = true
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while unrestricting app $appId", e)
            throw e
        }
    }

    suspend fun isTeamMemberAuthorized(userId: String): Boolean {
        return try {
            DatabaseManager.transaction {
                ApproveTeamMemberTable.select(ApproveTeamMemberTable.userId)
                    .where { (ApproveTeamMemberTable.userId eq userId) and (ApproveTeamMemberTable.deleted eq false) }
                    .singleOrNull() != null
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while checking if member $userId is authorized", e)
            throw e
        }
    }

    suspend fun exists(requestId: String): Boolean {
        return try {
            DatabaseManager.transaction {
                InstallRequestTable.select(InstallRequestTable.requestId)
                    .where { InstallRequestTable.requestId eq requestId }
                    .singleOrNull() != null
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while checking if request $requestId exists", e)
            throw e
        }
    }

    suspend fun getRequest(requestId: String): InstallRequestRecord? {
        return try {
            DatabaseManager.transaction {
                val row = InstallRequestTable.selectAll()
                    .where { InstallRequestTable.requestId eq requestId }
                    .singleOrNull() ?: return@transaction null

                val scopes = loadScopes(listOf(requestId))[requestId].orEmpty()

                mapRowToRecord(row, scopes)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while finding request $requestId", e)
            throw e
        }
    }

    suspend fun findPreviousRequests(
        appId: String,
        userId: String,
        excludeRequestId: String? = null
    ): List<PreviousRequestRecord> {
        return try {
            DatabaseManager.transaction {
                val query = InstallRequestTable.select(
                    InstallRequestTable.requestId,
                    InstallRequestTable.status,
                    InstallRequestTable.resolution,
                    InstallRequestTable.enterpriseId,
                    InstallRequestTable.teamId,
                    InstallRequestTable.resolvedBy
                ).where {
                    if (excludeRequestId != null) {
                        (InstallRequestTable.appId eq appId) and
                                (InstallRequestTable.userId eq userId) and
                                (InstallRequestTable.requestId neq excludeRequestId)
                    } else {
                        (InstallRequestTable.appId eq appId) and
                                (InstallRequestTable.userId eq userId)
                    }
                }

                val rows = query.toList()
                val allScopes = loadScopes(rows.map { it[InstallRequestTable.requestId] })
                val result = ArrayList<PreviousRequestRecord>(rows.size)

                for (row in rows) {
                    val reqId = row[InstallRequestTable.requestId]
                    // scopes which were left out when the request was approved were never granted
                    val scopes = allScopes[reqId].orEmpty().filter { !it.excluded }.map { it.identity }

                    result.add(
                        PreviousRequestRecord(
                            requestId = reqId,
                            status = row[InstallRequestTable.status],
                            resolution = row[InstallRequestTable.resolution],
                            isEnterprise = row[InstallRequestTable.enterpriseId] != null,
                            teamId = row[InstallRequestTable.teamId],
                            enterpriseId = row[InstallRequestTable.enterpriseId],
                            scopes = scopes,
                            resolvedBy = row[InstallRequestTable.resolvedBy]
                        )
                    )
                }
                result
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while finding previous requests of $appId for user $userId", e)
            throw e
        }
    }

    suspend fun getUserRequests(userId: String, limit: Int = 20): List<InstallRequestRecord> {
        return try {
            DatabaseManager.transaction {
                val query = InstallRequestTable.selectAll()
                    .where { InstallRequestTable.userId eq userId }
                    .orderBy(InstallRequestTable.requestedAt, SortOrder.DESC)
                    .limit(limit)

                query.toList().toRecords()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while finding requests of $userId", e)
            throw e
        }
    }

    suspend fun getPendingRequests(limit: Int = 20): List<InstallRequestRecord> {
        return try {
            DatabaseManager.transaction {
                val query = InstallRequestTable.selectAll()
                    .where { InstallRequestTable.status eq RequestStatus.PENDING_REVIEW }
                    .orderBy(InstallRequestTable.requestedAt, SortOrder.DESC)
                    .limit(limit)

                query.toList().toRecords()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while finding pending requests", e)
            throw e
        }
    }

    suspend fun getAutoDeniedRequests(limit: Int = 10): List<InstallRequestRecord> {
        return try {
            DatabaseManager.transaction {
                val query = InstallRequestTable.selectAll()
                    .where { (InstallRequestTable.status eq RequestStatus.DENIED) and (InstallRequestTable.resolution.isNull()) }
                    .orderBy(InstallRequestTable.requestedAt, SortOrder.DESC)
                    .limit(limit)

                query.toList().toRecords()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while finding auto denied requests", e)
            throw e
        }
    }

    suspend fun getRecentResolvedRequests(limit: Int = 10): List<InstallRequestRecord> {
        return try {
            DatabaseManager.transaction {
                val query = InstallRequestTable.selectAll()
                    .where { InstallRequestTable.resolution.isNotNull() or (InstallRequestTable.status eq RequestStatus.APPROVED) }
                    .orderBy(InstallRequestTable.updatedAt, SortOrder.DESC)
                    .limit(limit)

                query.toList().toRecords()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Failed to find recent resolved requests", e)
            throw e
        }
    }

    suspend fun findPendingOrBlockedRequestsForUser(userId: String): List<InstallRequestRecord> {
        return try {
            DatabaseManager.transaction {
                val query = InstallRequestTable.selectAll()
                    .where {
                        (InstallRequestTable.userId eq userId) and
                                (
                                        (InstallRequestTable.status eq RequestStatus.PENDING_REVIEW) or
                                                ((InstallRequestTable.status eq RequestStatus.DENIED) and (InstallRequestTable.resolution.isNull()))
                                        )
                    }

                query.toList().toRecords()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Failed to find pending or blocked requests for user $userId", e)
            throw e
        }
    }

    // all requests of the user which are currently approved
    suspend fun findApprovedRequestsForUser(userId: String): List<InstallRequestRecord> {
        return try {
            DatabaseManager.transaction {
                InstallRequestTable.selectAll()
                    .where { (InstallRequestTable.userId eq userId) and (InstallRequestTable.status eq RequestStatus.APPROVED) }
                    .orderBy(InstallRequestTable.requestedAt, SortOrder.DESC)
                    .toList()
                    .toRecords()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Failed to find approved requests for user $userId", e)
            throw e
        }
    }

    // the most recent approved request of every app (the app is currently approved), newest first.
    // Requests with a review thread are preferred, so there is a thread to report changes in
    suspend fun findLatestApprovedRequestPerApp(): List<InstallRequestRecord> {
        return try {
            DatabaseManager.transaction {
                InstallRequestTable.selectAll()
                    .where { InstallRequestTable.status eq RequestStatus.APPROVED }
                    .orderBy(InstallRequestTable.requestedAt, SortOrder.DESC)
                    .toList()
                    .groupBy { it[InstallRequestTable.appId] }
                    .values
                    .map { rows -> rows.firstOrNull { it[InstallRequestTable.reviewMessageTs] != null } ?: rows.first() }
                    .toRecords()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Failed to find the approved apps", e)
            throw e
        }
    }

    // adds an entry to the history without changing the request (and its state id)
    suspend fun addHistoryNote(
        record: InstallRequestRecord,
        actorType: String,
        action: String,
        reason: RequestDecisionReason?,
        message: String?
    ) {
        try {
            DatabaseManager.transaction {
                InstallRequestHistoryTable.insert {
                    it[requestId] = record.requestId
                    it[status] = record.status.name
                    it[actorId] = null
                    it[this.actorType] = actorType
                    it[this.action] = action
                    it[this.reason] = reason?.name
                    it[this.message] = message?.take(2000)
                    it[createdAt] = Clock.System.now()
                    it[stateId] = record.stateId
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Failed to add the history note $action to request ${record.requestId}", e)
            throw e
        }
    }

    // the newest history action of the request, out of the given actions
    suspend fun latestHistoryAction(requestId: String, actions: Collection<String>): String? {
        return DatabaseManager.transaction {
            InstallRequestHistoryTable.select(InstallRequestHistoryTable.action)
                .where { (InstallRequestHistoryTable.requestId eq requestId) and (InstallRequestHistoryTable.action inList actions) }
                .orderBy(InstallRequestHistoryTable.id, SortOrder.DESC)
                .limit(1)
                .singleOrNull()
                ?.get(InstallRequestHistoryTable.action)
        }
    }

    // a scope of a request as it is stored in the database
    private class StoredScope(
        val identity: ScopeIdentity,
        val description: String?,
        val optional: Boolean,
        val optionalReview: Boolean,
        val excluded: Boolean,
    )

    // loads the scopes of all given requests with ONE query, instead of one query per request
    private suspend fun loadScopes(requestIds: Collection<String>): Map<String, List<StoredScope>> {
        if (requestIds.isEmpty()) return emptyMap()
        val result = HashMap<String, MutableList<StoredScope>>(requestIds.size)
        InstallRequestScopeTable.select(
            InstallRequestScopeTable.requestId,
            InstallRequestScopeTable.scope,
            InstallRequestScopeTable.tokenType,
            InstallRequestScopeTable.description,
            InstallRequestScopeTable.optional,
            InstallRequestScopeTable.optionalReview,
            InstallRequestScopeTable.excluded
        )
            .where { InstallRequestScopeTable.requestId inList requestIds }
            .collect {
                result.getOrPut(it[InstallRequestScopeTable.requestId]) { mutableListOf() } += StoredScope(
                    identity = ScopeIdentity(
                        name = it[InstallRequestScopeTable.scope],
                        tokenType = it[InstallRequestScopeTable.tokenType]
                    ),
                    description = it[InstallRequestScopeTable.description],
                    optional = it[InstallRequestScopeTable.optional],
                    optionalReview = it[InstallRequestScopeTable.optionalReview],
                    excluded = it[InstallRequestScopeTable.excluded]
                )
            }
        return result
    }

    private suspend fun List<ResultRow>.toRecords(): List<InstallRequestRecord> {
        val scopes = loadScopes(map { it[InstallRequestTable.requestId] })
        return map { row -> mapRowToRecord(row, scopes[row[InstallRequestTable.requestId]].orEmpty()) }
    }

    private fun mapRowToRecord(row: ResultRow, scopes: List<StoredScope>): InstallRequestRecord {
        return try {
            InstallRequestRecord(
                requestId = row[InstallRequestTable.requestId],
                appId = row[InstallRequestTable.appId],
                appName = row[InstallRequestTable.appName],
                appDescription = row[InstallRequestTable.appDescription],
                appUrl = row[InstallRequestTable.appUrl],
                developerType = row[InstallRequestTable.developerType],
                userId = row[InstallRequestTable.userId],
                teamId = row[InstallRequestTable.teamId],
                enterpriseId = row[InstallRequestTable.enterpriseId],
                message = row[InstallRequestTable.message],
                isUserAppCollaborator = row[InstallRequestTable.isUserAppCollaborator],
                requestedAt = row[InstallRequestTable.requestedAt],
                userVerified = row[InstallRequestTable.userVerified],
                altOwner = row[InstallRequestTable.altOwner],
                automaticDecision = row[InstallRequestTable.automaticDecision],
                automaticDecisionReason = row[InstallRequestTable.automaticDecisionReason],
                status = row[InstallRequestTable.status],
                resolvedBy = row[InstallRequestTable.resolvedBy],
                resolvedAt = row[InstallRequestTable.resolvedAt],
                resolutionMessage = row[InstallRequestTable.resolutionMessage],
                resolution = row[InstallRequestTable.resolution],
                reviewChannelId = row[InstallRequestTable.reviewMessageChannel],
                reviewMessageTs = row[InstallRequestTable.reviewMessageTs],
                scopes = scopes.map { it.identity },
                slackResolution = row[InstallRequestTable.slackResolution],
                stateId = row[InstallRequestTable.stateId],
                optionalScopes = scopes.filter { it.optional }.mapTo(LinkedHashSet()) { it.identity },
                optionalReviewScopes = scopes.filter { it.optional && it.optionalReview }.mapTo(LinkedHashSet()) { it.identity },
                excludedScopes = scopes.filter { it.excluded }.mapTo(LinkedHashSet()) { it.identity },
                scopeDescriptions = scopes.mapNotNull { s -> s.description?.let { s.identity to it } }.toMap(),
                managerAppId = row[InstallRequestTable.managerAppId],
            )
        } catch (e: Exception) {
            logger.error("Error mapping row to InstallRequestRecord", e)
            throw e
        }
    }

    suspend fun saveRequest(
        request: AppRequested,
        isUserVerified: Boolean,
        altOwner: String?,
        decision: DecisionResult,
        reviewMessageTs: String? = null,
        stateId: String
    ) {
        val now = Clock.System.now()
        val devType = AppDevelopmentType.entries.find { it.value.equals(request.app.developerType, ignoreCase = true) }
            ?: AppDevelopmentType.INTERNAL

        try {
            DatabaseManager.transaction {
                InstallRequestTable.insert {
                    it[requestId] = request.id
                    it[appId] = request.app.id
                    it[appName] = request.app.name.take(100)
                    it[appDescription] = request.app.description.take(1000)
                    it[appUrl] = request.app.appHomepageUrl.ifBlank { request.app.appDirectoryUrl }.take(255)
                    it[developerType] = devType
                    it[userId] = request.user.id
                    it[teamId] = request.team?.id
                    it[enterpriseId] = request.enterprise?.id
                    it[message] = request.message?.take(1000)
                    it[isUserAppCollaborator] = request.isUserAppCollaborator
                    it[managerAppId] = request.managerAppId?.trim()?.takeIf { id -> isManagerAppId(id) }
                    it[requestedAt] = request.dateCreated
                    it[slackResolution] = request.resolution
                        ?.status
                        ?.lowercase()
                        ?.let { status -> SlackResolution.entries.first { s -> status == s.value } }
                    it[userVerified] = isUserVerified
                    it[this.altOwner] = altOwner
                    it[automaticDecision] = decision.status
                    it[automaticDecisionReason] = decision.reason
                    it[status] = decision.status
                    if (decision.reason == RequestDecisionReason.SLACK_AUTOMATION) {
                        it[resolution] = when (decision.status) {
                            RequestStatus.PENDING_REVIEW -> null
                            RequestStatus.APPROVED -> RequestDecision.APPROVED
                            RequestStatus.DENIED -> RequestDecision.DENIED
                            RequestStatus.WITHDRAWN -> RequestDecision.WITHDRAWN
                        }
                    }
                    it[reviewMessageChannel] = Config.SLACK_CHANNEL_REVIEW
                    it[this.reviewMessageTs] = reviewMessageTs
                    it[this.stateId] = stateId
                    it[createdAt] = now
                    it[updatedAt] = now
                }

                if (request.scopes.isNotEmpty()) {
                    val optionalReviewScopes = decision.optionalReviewScopes.toSet()
                    InstallRequestScopeTable.batchInsert(request.scopes) { scope ->
                        this[InstallRequestScopeTable.requestId] = request.id
                        this[InstallRequestScopeTable.scope] = scope.name.take(50)
                        this[InstallRequestScopeTable.description] = scope.description.take(500)
                        this[InstallRequestScopeTable.sensitive] = scope.isSensitive
                        this[InstallRequestScopeTable.tokenType] = scope.tokenType
                        this[InstallRequestScopeTable.optional] = scope.isOptional
                        this[InstallRequestScopeTable.previousApproved] = scope.isApproved
                        this[InstallRequestScopeTable.optionalReview] = scope.isOptional &&
                                ScopeIdentity(scope.name, scope.tokenType) in optionalReviewScopes
                    }
                }

                request.previousResolution?.let { prev ->
                    InstallRequestPreviousResolutionTable.insert {
                        it[requestId] = request.id
                        it[status] = prev.status
                        it[resolvedByType] = prev.lastResolvedBy.actorType
                        it[resolvedById] = prev.lastResolvedBy.actorId
                        it[resolvedAt] = null
                        it[rawScopes] = prev.scopes.joinToString(",") { s -> "${s.tokenType}:${s.name}" }
                    }
                }

                InstallRequestHistoryTable.insert {
                    it[InstallRequestHistoryTable.requestId] = request.id
                    it[InstallRequestHistoryTable.status] = decision.status.name
                    it[InstallRequestHistoryTable.actorId] = null
                    it[InstallRequestHistoryTable.actorType] =
                        if (decision.reason == RequestDecisionReason.SLACK_AUTOMATION) "SLACK " else "BOT"
                    it[InstallRequestHistoryTable.action] = "AUTOMATIC_DECISION"
                    it[InstallRequestHistoryTable.reason] = decision.reason.name
                    it[InstallRequestHistoryTable.message] = decision.explanation
                    it[InstallRequestHistoryTable.stateId] = stateId
                    it[InstallRequestHistoryTable.createdAt] = now
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error saving requests $request", e)
            throw e
        }
        RequestEvents.changed(request.id)
    }

    suspend fun updateReviewMessageTs(requestId: String, ts: String) {
        try {
            DatabaseManager.transaction {
                InstallRequestTable.update({ InstallRequestTable.requestId eq requestId }) {
                    it[reviewMessageTs] = ts
                    it[updatedAt] = Clock.System.now()
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error updating review message timestamp for request $requestId", e)
            throw e
        }
    }

    // a marker for the expectedStateId parameters, which means that the state id is not checked
    const val ANY_STATE = "\u0000ANY"

    // the where clause for an update, if expectedStateId is not ANY_STATE, the update is only done if the state id
    // still matches (compare-and-set), so two simultaneous actions on the same request can not both succeed
    private fun stateCondition(requestId: String, expectedStateId: String?): Op<Boolean> {
        val byId = InstallRequestTable.requestId eq requestId
        return when (expectedStateId) {
            ANY_STATE -> byId
            null -> byId and InstallRequestTable.stateId.isNull()
            else -> byId and (InstallRequestTable.stateId eq expectedStateId)
        }
    }

    // returns the new state id, or null if the state id did not match expectedStateId (someone else changed the request)
    suspend fun updateResolutionIfState(
        requestId: String,
        expectedStateId: String?,
        newStatus: RequestStatus,
        resolution: RequestDecision,
        resolvedBy: String,
        resolutionMessage: String?,
        actorType: String = "ADMIN",
        action: String = resolution.name,
        reason: RequestDecisionReason = RequestDecisionReason.MANUAL_OVERRIDE,
        // optional scopes which are left out of the approval, they are marked as excluded (and all others not)
        excludedScopes: Set<ScopeIdentity>? = null,
        appRestriction: AppRestrictionInfo? = null,
    ): String? {
        val now = Clock.System.now()
        val newState = randomString(20)
        try {
            return DatabaseManager.transaction {
                val updated = InstallRequestTable.update({ stateCondition(requestId, expectedStateId) }) {
                    it[status] = newStatus
                    it[this.resolution] = resolution
                    it[this.resolvedBy] = resolvedBy
                    it[resolvedAt] = now
                    it[this.resolutionMessage] = resolutionMessage
                    it[updatedAt] = now
                    it[stateId] = newState
                }
                if (updated == 0) return@transaction null

                if (appRestriction != null) saveAppRestriction(appRestriction)

                if (excludedScopes != null) {
                    InstallRequestScopeTable.update({ InstallRequestScopeTable.requestId eq requestId }) {
                        it[excluded] = false
                    }
                    for (scope in excludedScopes) {
                        InstallRequestScopeTable.update({
                            (InstallRequestScopeTable.requestId eq requestId) and
                                    (InstallRequestScopeTable.scope eq scope.name) and
                                    (InstallRequestScopeTable.tokenType eq scope.tokenType) and
                                    (InstallRequestScopeTable.optional eq true)
                        }) {
                            it[excluded] = true
                        }
                    }
                }

                InstallRequestHistoryTable.insert {
                    it[InstallRequestHistoryTable.requestId] = requestId
                    it[InstallRequestHistoryTable.status] = newStatus.name
                    it[InstallRequestHistoryTable.actorId] = resolvedBy
                    it[InstallRequestHistoryTable.actorType] = actorType
                    it[InstallRequestHistoryTable.action] = action
                    it[InstallRequestHistoryTable.reason] = reason.name
                    it[InstallRequestHistoryTable.message] = resolutionMessage
                    it[InstallRequestHistoryTable.createdAt] = now
                    it[InstallRequestHistoryTable.stateId] = newState
                }
                newState
            }.also { if (it != null) RequestEvents.changed(requestId) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error updating resolution for request $requestId", e)
            throw e
        }
    }

    suspend fun updateResolution(
        requestId: String,
        newStatus: RequestStatus,
        resolution: RequestDecision,
        resolvedBy: String,
        resolutionMessage: String?,
        actorType: String = "ADMIN",
        action: String = resolution.name,
        reason: RequestDecisionReason = RequestDecisionReason.MANUAL_OVERRIDE
    ): String {
        val now = Clock.System.now()
        val newState = randomString(20)
        try {
            DatabaseManager.transaction {
                InstallRequestTable.update({ InstallRequestTable.requestId eq requestId }) {
                    it[status] = newStatus
                    it[this.resolution] = resolution
                    it[this.resolvedBy] = resolvedBy
                    it[resolvedAt] = now
                    it[this.resolutionMessage] = resolutionMessage
                    it[updatedAt] = now
                    it[stateId] = newState
                }

                InstallRequestHistoryTable.insert {
                    it[InstallRequestHistoryTable.requestId] = requestId
                    it[InstallRequestHistoryTable.status] = newStatus.name
                    it[InstallRequestHistoryTable.actorId] = resolvedBy
                    it[InstallRequestHistoryTable.actorType] = actorType
                    it[InstallRequestHistoryTable.action] = action
                    it[InstallRequestHistoryTable.reason] = reason.name
                    it[InstallRequestHistoryTable.message] = resolutionMessage
                    it[InstallRequestHistoryTable.createdAt] = now
                    it[InstallRequestHistoryTable.stateId] = newState
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error updating resolution for request $requestId", e)
            throw e
        }
        RequestEvents.changed(requestId)
        return newState
    }

    // like updateStatus, but returns null (and changes nothing) if the state id does not match expectedStateId
    suspend fun updateStatusIfState(
        requestId: String,
        expectedStateId: String?,
        newStatus: RequestStatus,
        actorId: String?,
        actorType: String,
        action: String,
        reason: RequestDecisionReason?,
        message: String?
    ): String? = updateStatusInternal(requestId, expectedStateId, newStatus, actorId, actorType, action, reason, message)

    suspend fun updateStatus(
        requestId: String,
        newStatus: RequestStatus,
        actorId: String?,
        actorType: String,
        action: String,
        reason: RequestDecisionReason?,
        message: String?
    ): String = updateStatusInternal(requestId, ANY_STATE, newStatus, actorId, actorType, action, reason, message)
        ?: throw IllegalStateException("Request $requestId does not exist")

    private suspend fun updateStatusInternal(
        requestId: String,
        expectedStateId: String?,
        newStatus: RequestStatus,
        actorId: String?,
        actorType: String,
        action: String,
        reason: RequestDecisionReason?,
        message: String?
    ): String? {
        val now = Clock.System.now()
        val newStateId = randomString(20)
        try {
            return DatabaseManager.transaction {
                val updated = InstallRequestTable.update({ stateCondition(requestId, expectedStateId) }) {
                    it[status] = newStatus
                    it[updatedAt] = now
                    it[stateId] = newStateId
                }
                if (updated == 0) return@transaction null

                InstallRequestHistoryTable.insert {
                    it[InstallRequestHistoryTable.requestId] = requestId
                    it[InstallRequestHistoryTable.status] = newStatus.name
                    it[InstallRequestHistoryTable.actorId] = actorId
                    it[InstallRequestHistoryTable.actorType] = actorType
                    it[InstallRequestHistoryTable.action] = action
                    it[InstallRequestHistoryTable.reason] = reason?.name
                    it[InstallRequestHistoryTable.message] = message
                    it[InstallRequestHistoryTable.createdAt] = now
                    it[InstallRequestHistoryTable.stateId] = newStateId
                }
                newStateId
            }.also { if (it != null) RequestEvents.changed(requestId) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error updating status for request $requestId", e)
            throw e
        }
    }

    suspend fun getScopeRules(): List<ScopeRule> {
        return try {
            DatabaseManager.transaction {
                val rules = ScopeRulesTable.selectAll()
                    .orderBy(ScopeRulesTable.id to SortOrder.ASC)
                    .map {
                        ScopeRule(
                            id = it[ScopeRulesTable.id],
                            pattern = it[ScopeRulesTable.pattern],
                            action = it[ScopeRulesTable.action],
                            userTarget = it[ScopeRulesTable.userTarget],
                            scopeType = it[ScopeRulesTable.scopeType],
                            enabled = it[ScopeRulesTable.enabled],
                            description = it[ScopeRulesTable.description],
                            publicDescription = it[ScopeRulesTable.publicDescription],
                            createdAt = it[ScopeRulesTable.createdAt],
                            updatedAt = it[ScopeRulesTable.updatedAt]
                        )
                    }.toList()

                if (rules.isEmpty()) {
                    // Check if there are legacy restricted scopes to migrate
                    val legacyScopes = RestrictedScopesTable.selectAll().map {
                        RestrictedScope(
                            it[RestrictedScopesTable.scope],
                            it[RestrictedScopesTable.restricted],
                            it[RestrictedScopesTable.scopeType],
                            it[RestrictedScopesTable.review]
                        )
                    }.toList()

                    if (legacyScopes.isNotEmpty()) {
                        val now = Clock.System.now()
                        legacyScopes.forEach { legacy ->
                            val rule = legacy.toScopeRule()
                            ScopeRulesTable.insert {
                                it[pattern] = rule.pattern
                                it[action] = rule.action
                                it[userTarget] = rule.userTarget
                                it[scopeType] = rule.scopeType
                                it[enabled] = true
                                it[description] = "Migrated from legacy restricted scope"
                                it[publicDescription] = null
                                it[createdAt] = now
                                it[updatedAt] = now
                            }
                        }

                        return@transaction ScopeRulesTable.selectAll().orderBy(ScopeRulesTable.id to SortOrder.ASC)
                            .map {
                                ScopeRule(
                                    id = it[ScopeRulesTable.id],
                                    pattern = it[ScopeRulesTable.pattern],
                                    action = it[ScopeRulesTable.action],
                                    userTarget = it[ScopeRulesTable.userTarget],
                                    scopeType = it[ScopeRulesTable.scopeType],
                                    enabled = it[ScopeRulesTable.enabled],
                                    description = it[ScopeRulesTable.description],
                                    publicDescription = it[ScopeRulesTable.publicDescription],
                                    createdAt = it[ScopeRulesTable.createdAt],
                                    updatedAt = it[ScopeRulesTable.updatedAt]
                                )
                            }.toList()
                    }
                }

                rules
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error getting scope rules", e)
            throw e
        }
    }

    suspend fun getScopeRule(id: Long): ScopeRule? {
        return try {
            DatabaseManager.transaction {
                ScopeRulesTable.selectAll()
                    .where { ScopeRulesTable.id eq id }
                    .singleOrNull()
                    ?.let {
                        ScopeRule(
                            id = it[ScopeRulesTable.id],
                            pattern = it[ScopeRulesTable.pattern],
                            action = it[ScopeRulesTable.action],
                            userTarget = it[ScopeRulesTable.userTarget],
                            scopeType = it[ScopeRulesTable.scopeType],
                            enabled = it[ScopeRulesTable.enabled],
                            description = it[ScopeRulesTable.description],
                            publicDescription = it[ScopeRulesTable.publicDescription],
                            createdAt = it[ScopeRulesTable.createdAt],
                            updatedAt = it[ScopeRulesTable.updatedAt]
                        )
                    }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error getting scope rule $id", e)
            throw e
        }
    }

    suspend fun addScopeRule(rule: ScopeRule): ScopeRule {
        return try {
            DatabaseManager.transaction {
                val now = Clock.System.now()
                val id = ScopeRulesTable.insert {
                    it[pattern] = rule.pattern.trim()
                    it[action] = rule.action
                    it[userTarget] = rule.userTarget
                    it[scopeType] = rule.scopeType
                    it[enabled] = rule.enabled
                    it[description] = rule.description?.trim()
                    it[publicDescription] = rule.publicDescription?.trim()
                    it[createdAt] = now
                    it[updatedAt] = now
                }[ScopeRulesTable.id]

                rule.copy(id = id, createdAt = now, updatedAt = now)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error adding scope rule ${rule.pattern}", e)
            throw e
        }
    }

    suspend fun updateScopeRule(rule: ScopeRule): Boolean {
        return try {
            DatabaseManager.transaction {
                val now = Clock.System.now()
                ScopeRulesTable.update({ ScopeRulesTable.id eq rule.id }) {
                    it[pattern] = rule.pattern.trim()
                    it[action] = rule.action
                    it[userTarget] = rule.userTarget
                    it[scopeType] = rule.scopeType
                    it[enabled] = rule.enabled
                    it[description] = rule.description?.trim()
                    it[publicDescription] = rule.publicDescription?.trim()
                    it[updatedAt] = now
                } > 0
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error updating scope rule ${rule.id}", e)
            throw e
        }
    }

    suspend fun deleteScopeRule(id: Long): Boolean {
        return try {
            DatabaseManager.transaction {
                ScopeRulesTable.deleteWhere { ScopeRulesTable.id eq id } > 0
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error deleting scope rule $id", e)
            throw e
        }
    }

    suspend fun toggleScopeRule(id: Long): Boolean {
        return try {
            DatabaseManager.transaction {
                val current = ScopeRulesTable.select(ScopeRulesTable.enabled)
                    .where { ScopeRulesTable.id eq id }
                    .singleOrNull() ?: return@transaction false

                val newEnabled = !current[ScopeRulesTable.enabled]
                val now = Clock.System.now()
                ScopeRulesTable.update({ ScopeRulesTable.id eq id }) {
                    it[enabled] = newEnabled
                    it[updatedAt] = now
                } > 0
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error toggling scope rule $id", e)
            throw e
        }
    }

    private fun ResultRow.toCustomUserRule() = CustomUserRule(
        id = this[CustomUserRuleTable.id],
        userId = this[CustomUserRuleTable.userId],
        pattern = this[CustomUserRuleTable.pattern],
        action = this[CustomUserRuleTable.action],
        scopeType = this[CustomUserRuleTable.scopeType],
        enabled = this[CustomUserRuleTable.enabled],
        description = this[CustomUserRuleTable.description],
        createdBy = this[CustomUserRuleTable.createdBy],
        createdAt = this[CustomUserRuleTable.createdAt],
        updatedBy = this[CustomUserRuleTable.updatedBy],
        updatedAt = this[CustomUserRuleTable.updatedAt]
    )

    suspend fun getCustomUserRules(): List<CustomUserRule> {
        return try {
            DatabaseManager.transaction {
                CustomUserRuleTable.selectAll()
                    .orderBy(CustomUserRuleTable.id to SortOrder.ASC)
                    .map { it.toCustomUserRule() }
                    .toList()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error getting custom user rules", e)
            throw e
        }
    }

    suspend fun getCustomUserRules(userId: String): List<CustomUserRule> {
        return try {
            DatabaseManager.transaction {
                CustomUserRuleTable.selectAll()
                    .where { CustomUserRuleTable.userId eq userId }
                    .orderBy(CustomUserRuleTable.id to SortOrder.ASC)
                    .map { it.toCustomUserRule() }
                    .toList()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error getting custom user rules for user $userId", e)
            throw e
        }
    }

    suspend fun getCustomUserRule(id: Long): CustomUserRule? {
        return try {
            DatabaseManager.transaction {
                CustomUserRuleTable.selectAll()
                    .where { CustomUserRuleTable.id eq id }
                    .singleOrNull()
                    ?.toCustomUserRule()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error getting custom user rule $id", e)
            throw e
        }
    }

    suspend fun addCustomUserRule(rule: CustomUserRule, createdBy: String): CustomUserRule {
        return try {
            DatabaseManager.transaction {
                val now = Clock.System.now()
                val id = CustomUserRuleTable.insert {
                    it[userId] = rule.userId
                    it[pattern] = rule.pattern.trim()
                    it[action] = rule.action
                    it[scopeType] = rule.scopeType
                    it[enabled] = rule.enabled
                    it[description] = rule.description?.trim()
                    it[CustomUserRuleTable.createdBy] = createdBy
                    it[createdAt] = now
                    it[updatedBy] = createdBy
                    it[updatedAt] = now
                }[CustomUserRuleTable.id]

                rule.copy(
                    id = id,
                    createdBy = createdBy,
                    createdAt = now,
                    updatedBy = createdBy,
                    updatedAt = now
                )
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error adding custom user rule for user ${rule.userId}", e)
            throw e
        }
    }

    suspend fun updateCustomUserRule(rule: CustomUserRule, updatedBy: String): Boolean {
        return try {
            DatabaseManager.transaction {
                CustomUserRuleTable.update({ CustomUserRuleTable.id eq rule.id }) {
                    it[userId] = rule.userId
                    it[pattern] = rule.pattern.trim()
                    it[action] = rule.action
                    it[scopeType] = rule.scopeType
                    it[enabled] = rule.enabled
                    it[description] = rule.description?.trim()
                    it[CustomUserRuleTable.updatedBy] = updatedBy
                    it[updatedAt] = Clock.System.now()
                } > 0
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error updating custom user rule ${rule.id}", e)
            throw e
        }
    }

    suspend fun deleteCustomUserRule(id: Long): Boolean {
        return try {
            DatabaseManager.transaction {
                CustomUserRuleTable.deleteWhere { CustomUserRuleTable.id eq id } > 0
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error deleting custom user rule $id", e)
            throw e
        }
    }

    suspend fun toggleCustomUserRule(id: Long, updatedBy: String): Boolean {
        return try {
            DatabaseManager.transaction {
                val current = CustomUserRuleTable.select(CustomUserRuleTable.enabled)
                    .where { CustomUserRuleTable.id eq id }
                    .singleOrNull() ?: return@transaction false

                CustomUserRuleTable.update({ CustomUserRuleTable.id eq id }) {
                    it[enabled] = !current[CustomUserRuleTable.enabled]
                    it[CustomUserRuleTable.updatedBy] = updatedBy
                    it[updatedAt] = Clock.System.now()
                } > 0
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error toggling custom user rule $id", e)
            throw e
        }
    }

    suspend fun getRestrictedScopes(): List<RestrictedScope> {
        return try {
            getScopeRules().map { RestrictedScope.fromScopeRule(it) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error getting restricted scopes", e)
            throw e
        }
    }

    suspend fun getTeamMembers(): List<String> {
        return try {
            DatabaseManager.transaction {
                ApproveTeamMemberTable.select(ApproveTeamMemberTable.userId)
                    .where { ApproveTeamMemberTable.deleted eq false }
                    .map { it[ApproveTeamMemberTable.userId] }
                    .toList()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while loading team members", e)
            throw e
        }
    }

    suspend fun teamMemberCount(): Long {
        return try {
            DatabaseManager.transaction {
                ApproveTeamMemberTable.selectAll()
                    .where { ApproveTeamMemberTable.deleted eq false }
                    .count()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while loading team members", e)
            throw e
        }
    }

    suspend fun addTeamMember(member: String): Boolean {
        return try {
            DatabaseManager.transaction {
                val existing = ApproveTeamMemberTable.select(ApproveTeamMemberTable.deleted)
                    .where { ApproveTeamMemberTable.userId eq member }
                    .singleOrNull()
                when {
                    existing == null -> {
                        ApproveTeamMemberTable.insert {
                            it[ApproveTeamMemberTable.userId] = member
                            it[ApproveTeamMemberTable.since] = Clock.System.now()
                        }
                        true
                    }

                    existing[ApproveTeamMemberTable.deleted] -> {
                        ApproveTeamMemberTable.update({ ApproveTeamMemberTable.userId eq member }) {
                            it[ApproveTeamMemberTable.deleted] = false
                            it[ApproveTeamMemberTable.since] = Clock.System.now()
                        }
                        true
                    }

                    else -> false
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while adding team member $member", e)
            throw e
        }
    }

    suspend fun removeTeamMember(member: String): Boolean {
        return try {
            DatabaseManager.transaction {
                ApproveTeamMemberTable.update({
                    (ApproveTeamMemberTable.userId eq member) and (ApproveTeamMemberTable.deleted eq false)
                }) {
                    it[ApproveTeamMemberTable.deleted] = true
                } > 0
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while removing team member $member", e)
            throw e
        }
    }

    suspend fun setScope(pattern: String, level: RestrictionLevel, type: ScopeType, requiresReview: Boolean) {
        try {
            val legacy = RestrictedScope(pattern, level, type, requiresReview)
            val rule = legacy.toScopeRule()
            DatabaseManager.transaction {
                val now = Clock.System.now()
                ScopeRulesTable.deleteWhere {
                    (ScopeRulesTable.pattern eq pattern) and (ScopeRulesTable.scopeType eq type)
                }
                ScopeRulesTable.insert {
                    it[ScopeRulesTable.pattern] = rule.pattern
                    it[ScopeRulesTable.action] = rule.action
                    it[ScopeRulesTable.userTarget] = rule.userTarget
                    it[ScopeRulesTable.scopeType] = rule.scopeType
                    it[ScopeRulesTable.enabled] = true
                    it[ScopeRulesTable.createdAt] = now
                    it[ScopeRulesTable.updatedAt] = now
                }

                RestrictedScopesTable.deleteWhere {
                    (RestrictedScopesTable.scope eq pattern) and (RestrictedScopesTable.scopeType eq type)
                }
                RestrictedScopesTable.insert {
                    it[RestrictedScopesTable.scope] = pattern
                    it[RestrictedScopesTable.restricted] = level
                    it[RestrictedScopesTable.scopeType] = type
                    it[RestrictedScopesTable.review] = requiresReview
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while setting scope $pattern", e)
            throw e
        }
    }

    suspend fun resetScope(pattern: String, type: ScopeType): Int {
        return try {
            DatabaseManager.transaction {
                ScopeRulesTable.deleteWhere {
                    (ScopeRulesTable.pattern eq pattern) and
                            (if (type == ScopeType.BOTH) Op.TRUE else (ScopeRulesTable.scopeType eq type))
                }
                RestrictedScopesTable.deleteWhere {
                    (RestrictedScopesTable.scope eq pattern) and
                            (if (type == ScopeType.BOTH) Op.TRUE else (RestrictedScopesTable.scopeType eq type))
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while resetting scope $pattern", e)
            throw e
        }
    }

    suspend fun allPendingRequests(): Set<String> {
        return try {
            DatabaseManager.transaction {
                InstallRequestTable.select(InstallRequestTable.requestId)
                    .where {
                        InstallRequestTable.status inList listOf(
                            RequestStatus.DENIED,
                            RequestStatus.PENDING_REVIEW
                        ) and InstallRequestTable.resolution.isNull()
                    }
                    .map { it[InstallRequestTable.requestId] }
                    .toSet()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while fetching pending requests", e)
            throw e
        }
    }
    // ---- app level lookups (used by the app info modal) ----

    // all requests for an app, newest first
    suspend fun getRequestsForApp(appId: String, limit: Int = 100): List<InstallRequestRecord> {
        return try {
            DatabaseManager.transaction {
                InstallRequestTable.selectAll()
                    .where { InstallRequestTable.appId eq appId }
                    .orderBy(InstallRequestTable.requestedAt, SortOrder.DESC)
                    .limit(limit)
                    .toList()
                    .toRecords()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while finding requests of app $appId", e)
            throw e
        }
    }

    suspend fun countRequestsForApp(appId: String): Long {
        return try {
            DatabaseManager.transaction {
                InstallRequestTable.selectAll()
                    .where { InstallRequestTable.appId eq appId }
                    .count()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while counting requests of app $appId", e)
            throw e
        }
    }

    suspend fun getAppRestriction(appId: String): AppRestrictionInfo? {
        return try {
            DatabaseManager.transaction {
                AppRestrictionTable.selectAll()
                    .where { (AppRestrictionTable.appId eq appId) and (AppRestrictionTable.deleted eq false) }
                    .singleOrNull()
                    ?.let {
                        AppRestrictionInfo(
                            appId = it[AppRestrictionTable.appId],
                            appName = it[AppRestrictionTable.appName],
                            restrictedBy = it[AppRestrictionTable.restrictedBy],
                            restrictedAt = it[AppRestrictionTable.restrictedAt],
                            reason = it[AppRestrictionTable.reason],
                            type = it[AppRestrictionTable.restrictionType],
                        )
                    }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while loading the restriction of app $appId", e)
            throw e
        }
    }

    // all commands we know of for this app (from the command index, see AppCommandManager)
    suspend fun getIndexedCommands(appId: String): Map<String, Boolean> {
        return try {
            DatabaseManager.transaction {
                AppCommandsTable.select(AppCommandsTable.command, AppCommandsTable.active)
                    .where { AppCommandsTable.app eq appId }
                    .toList()
                    .associate { it[AppCommandsTable.command] to it[AppCommandsTable.active] }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while loading the commands of app $appId", e)
            throw e
        }
    }

    // the name of the newest request of an app, null if it was never requested
    suspend fun getLatestAppName(appId: String): String? = DatabaseManager.transaction {
        InstallRequestTable.select(InstallRequestTable.appName)
            .where { InstallRequestTable.appId eq appId }
            .orderBy(InstallRequestTable.requestedAt, SortOrder.DESC)
            .limit(1)
            .toList()
            .firstOrNull()
            ?.get(InstallRequestTable.appName)
    }

    // the apps which were requested through the given manager app (e.g. ChatGPT), as (appId, appName), newest first
    suspend fun findAppsRequestedVia(managerAppId: String, limit: Int = 200): List<Pair<String, String>> {
        return try {
            DatabaseManager.transaction {
                InstallRequestTable.select(InstallRequestTable.appId, InstallRequestTable.appName)
                    .where { InstallRequestTable.managerAppId eq managerAppId }
                    .orderBy(InstallRequestTable.requestedAt, SortOrder.DESC)
                    .limit(limit * 3)
                    .toList()
                    .map { it[InstallRequestTable.appId] to it[InstallRequestTable.appName] }
                    .distinctBy { it.first }
                    .take(limit)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while finding the apps managed by $managerAppId", e)
            throw e
        }
    }

    // finds the app id of an app by (part of) its name, only apps we have seen a request for can be found
    suspend fun findAppIdsByName(name: String, limit: Int = 5): List<Pair<String, String>> {
        return try {
            DatabaseManager.transaction {
                InstallRequestTable.select(InstallRequestTable.appId, InstallRequestTable.appName)
                    .where { InstallRequestTable.appName.lowerCase() like "%${escapeLike(name.lowercase())}%" }
                    .orderBy(InstallRequestTable.requestedAt, SortOrder.DESC)
                    .limit(50)
                    .toList()
                    .map { it[InstallRequestTable.appId] to it[InstallRequestTable.appName] }
                    .distinctBy { it.first }
                    .take(limit)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while searching apps by name", e)
            throw e
        }
    }

    // the newest entries of the history of a request, returned oldest first
    suspend fun getRequestHistory(requestId: String, limit: Int = 50): List<RequestHistoryEntry> {
        return try {
            DatabaseManager.transaction {
                InstallRequestHistoryTable.selectAll()
                    .where { InstallRequestHistoryTable.requestId eq requestId }
                    .orderBy(InstallRequestHistoryTable.id, SortOrder.DESC)
                    .limit(limit)
                    .toList()
                    .map {
                        RequestHistoryEntry(
                            status = it[InstallRequestHistoryTable.status],
                            actorId = it[InstallRequestHistoryTable.actorId],
                            actorType = it[InstallRequestHistoryTable.actorType],
                            action = it[InstallRequestHistoryTable.action],
                            reason = it[InstallRequestHistoryTable.reason],
                            message = it[InstallRequestHistoryTable.message],
                            createdAt = it[InstallRequestHistoryTable.createdAt],
                        )
                    }
                    .reversed()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while loading the history of request $requestId", e)
            throw e
        }
    }

    // other apps which registered one of the given commands, command -> owners
    suspend fun findOtherCommandOwners(commands: Collection<String>, excludeAppId: String): Map<String, List<CommandOwner>> {
        if (commands.isEmpty()) return emptyMap()
        return try {
            DatabaseManager.transaction {
                AppCommandsTable.select(AppCommandsTable.command, AppCommandsTable.app, AppCommandsTable.active)
                    .where { (AppCommandsTable.command inList commands.take(200)) and (AppCommandsTable.app neq excludeAppId) }
                    .limit(500)
                    .toList()
                    .groupBy({ it[AppCommandsTable.command] }) {
                        CommandOwner(it[AppCommandsTable.app], it[AppCommandsTable.active])
                    }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while loading the other owners of the commands of app $excludeAppId", e)
            throw e
        }
    }

    // the state of the configuration monitoring (only approved apps are monitored), null if it is not monitored
    suspend fun getConfigMonitorState(appId: String): AppConfigMonitorState? {
        return try {
            DatabaseManager.transaction {
                AppConfigSnapshotTable.select(
                    AppConfigSnapshotTable.requestId,
                    AppConfigSnapshotTable.checkedAt,
                    AppConfigSnapshotTable.updatedAt,
                    AppConfigSnapshotTable.pendingSnapshot
                )
                    .where { AppConfigSnapshotTable.appId eq appId }
                    .singleOrNull()
                    ?.let {
                        AppConfigMonitorState(
                            requestId = it[AppConfigSnapshotTable.requestId],
                            checkedAt = it[AppConfigSnapshotTable.checkedAt],
                            updatedAt = it[AppConfigSnapshotTable.updatedAt],
                            hasPendingChange = it[AppConfigSnapshotTable.pendingSnapshot] != null,
                        )
                    }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while loading the config monitor state of app $appId", e)
            throw e
        }
    }

    private fun escapeLike(value: String): String =
        value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    // ---- protected apps ----

    private fun ResultRow.toProtectedApp() = ProtectedApp(
        appId = this[ProtectedAppTable.appId],
        appName = this[ProtectedAppTable.appName],
        protectedBy = this[ProtectedAppTable.protectedBy],
        protectedAt = this[ProtectedAppTable.protectedAt],
        reason = this[ProtectedAppTable.reason],
    )

    suspend fun isAppProtected(appId: String): Boolean = getProtectedApp(appId) != null

    suspend fun getProtectedApp(appId: String): ProtectedApp? {
        return try {
            DatabaseManager.transaction {
                ProtectedAppTable.selectAll()
                    .where { ProtectedAppTable.appId eq appId }
                    .singleOrNull()
                    ?.toProtectedApp()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while checking if app $appId is protected", e)
            throw e
        }
    }

    suspend fun getProtectedApps(): List<ProtectedApp> {
        return try {
            DatabaseManager.transaction {
                ProtectedAppTable.selectAll()
                    .orderBy(ProtectedAppTable.protectedAt to SortOrder.ASC)
                    .map { it.toProtectedApp() }
                    .toList()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while loading protected apps", e)
            throw e
        }
    }

    // returns false if the app was already protected
    suspend fun protectApp(appId: String, appName: String?, protectedBy: String, reason: String?): Boolean {
        return try {
            DatabaseManager.transaction {
                val exists = ProtectedAppTable.select(ProtectedAppTable.appId)
                    .where { ProtectedAppTable.appId eq appId }
                    .singleOrNull() != null
                if (exists) return@transaction false
                ProtectedAppTable.insert {
                    it[ProtectedAppTable.appId] = appId
                    it[ProtectedAppTable.appName] = appName?.take(100)
                    it[ProtectedAppTable.protectedBy] = protectedBy
                    it[ProtectedAppTable.protectedAt] = Clock.System.now()
                    it[ProtectedAppTable.reason] = reason?.take(2000)
                }
                true
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while protecting app $appId", e)
            throw e
        }
    }

    suspend fun unprotectApp(appId: String): Boolean {
        return try {
            DatabaseManager.transaction {
                ProtectedAppTable.deleteWhere { ProtectedAppTable.appId eq appId } > 0
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            logger.error("Error occurred while unprotecting app $appId", e)
            throw e
        }
    }
}
