package io.localcodex.agent.core

/** A displayed approval can authorize only the matching still-pending capability. */
internal fun matchesConfirmationIdentity(clickedId: String, displayedId: String?, agentId: String?, githubId: String?): Boolean =
    clickedId.isNotBlank() && clickedId == displayedId && (clickedId == agentId || clickedId == githubId)
