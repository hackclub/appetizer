package com.fantamomo.slack.approver.manager

import com.fantamomo.slack.approver.App
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

// Called by the InstallRequestRepository after a request was created or its status changed. The status of a request
// is changed in many places (review buttons, user buttons, the app info modal, polling, verification, ...), so instead
// of adding calls to all of them, everything that has to follow the status of a request listens here.
object RequestEvents {
    private val logger = LoggerFactory.getLogger(RequestEvents::class.java)

    fun changed(requestId: String) {
        // the caller (normally a slack interaction) must not wait for reactions, the anchor, ...
        App.scope.launch {
            run("approvals channel") { ApprovalsChannelManager.onRequestChanged(requestId) }
            run("review anchor") { ReviewAnchorManager.requestsChanged() }
        }
    }

    private suspend fun run(what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Failed to update the $what after a request changed", e)
        }
    }
}
