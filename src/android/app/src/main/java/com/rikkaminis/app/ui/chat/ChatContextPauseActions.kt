package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.conversation.resolveCompactionPinProvider
import com.rikkaminis.app.data.AgentRuntimeLimitsPrefs

/** Availability of the same candidate routes used by manual compaction. */
internal fun ChatViewModel.canManuallyCompactContext(): Boolean {
    val provider = currentProvider ?: return false
    if ((liveEffectiveModel() ?: provider.model).isTextOutput) return true
    val pinId = AgentRuntimeLimitsPrefs.compactModelEntryId()
    if (pinId.isNotBlank() && resolveCompactionPinProvider(pinId)?.model?.isTextOutput == true) return true
    return buildFallbackProviders(provider).any { it.provider.model.isTextOutput }
}
