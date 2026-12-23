package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.model.ThinkingLevel

/** Whether reasoning blocks may be shown inline at the selected level. */
internal fun canShowThinkingInline(level: ThinkingLevel?): Boolean =
    (level ?: ThinkingLevel.MEDIUM).isEnabled
