package com.rikkaminis.app.ui.chat

// [refactor/split-vm] Batch 4: retryLast moved VERBATIM from ChatViewModel.kt
// (was lines 3199-3347), converted to an internal extension function — the
// same pattern as ChatViewModelSlashExt / ChatQueueInterruption. Every VM
// member it touches (_messages/_isStreaming/streamJob/traceObserver/
// agentHistory/...) is already internal, so no visibility changes needed.

import android.util.Log
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import androidx.lifecycle.viewModelScope
import com.rikkaminis.app.tools.AgentTraceRecorder
import com.rikkaminis.app.logging.AppLogger
import com.rikkaminis.app.service.SessionActivityTracker
import com.rikkaminis.app.service.SessionConcurrencyManager
import com.rikkaminis.app.provider.LLMProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException

internal fun ChatViewModel.retryLast() {
        if (refuseImportedChildRecovery()) return
        if (_isStreaming.value) return
        if (_contextPause.value != null) { resume(); return }
        // A deliberate retry owns this failure now; clear the explicit
        // continuation affordance synchronously before rollback/launch so a
        // second tap cannot enqueue another run or leave a stale Resume row.
        _canResume.value = false
        _fallbackContinue.value = _fallbackContinue.value.clear()
        // T-streaming-side-channel: belt-and-suspenders flush in case any
        // delta survived an earlier abnormal exit; retryLast is gated on
        // !isStreaming so this is normally a no-op.
        flushAllStreamingDeltas()
        // T7-A: 观察 —— 用户请求重试上一轮（开启新 run）
        traceObserver.t7Retry(
            operationType = "user_retry",
            operationName = null,
            safetyLevel = null,
            outcome = AgentTraceRecorder.OUTCOME_SAFE_TO_RETRY,
            reason = "retryLast",
            attempt = null,
            maxAttempts = null,
            willRetry = true,
        )
        // Snapshot the exact entry before rollback pops it. A null id is a
        // failed insert, never permission to delete a previous answer.
        val rows = _messages.value
        val retryRowId = rows.getOrNull(rows.currentAssistantIndex())
            ?.persistedAssistantId(liveRowIdsSnapshot())
            ?.takeIf { it == agentHistory.lastOrNull()?.dbMessageId }
        val poppedAssistant = rollbackIncompleteTurn()
        if (poppedAssistant == null) return

        val initialProvider = currentProvider ?: return
        var provider: LLMProvider = initialProvider
        _error.value = null

        // T145: claim _isStreaming synchronously — see retryFromMessage for rationale.
        AppLogger.info(ChatViewModel.TAG_STREAM, "retryLast _isStreaming=true (sync, sid=$activeSessionId)")
        // [T-claim-token-vs-stale-finally] Mint the claim token BEFORE the flag
        // flips — see streamingClaimToken KDoc.
        streamingClaimToken = Any()
        _isStreaming.value = true
        streamEpoch++
        // [T-stale-finally-vs-new-claim] Publish the claim so an older job's
        // finally can't flip _isStreaming off during the setup window.
        streamingClaimEpoch = streamEpoch
        val sendEpoch = streamingClaimEpoch
        val claimToken = streamingClaimToken

        // [dv29-B01] Hold the setup shell in sendShellJob — same shape/rationale
        // as sendMessage / resume. Before this, a Stop during the DB cleanup
        // below cancelled nothing (cancelStream() reached only `streamJob`,
        // which is still the PREVIOUS turn's job here) and the shell went on to
        // start a stream for a turn the user had just stopped.
        sendShellJob = viewModelScope.launch(Dispatchers.IO) {
            var streamLaunched = false
            try {
            val sid = realSessionId.takeIf { it.isNotEmpty() } ?: sessionId

            // T258: only sync the DB when step 2 popped a trailing assistant
            // entry from agentHistory. In that case the persisted partial-
            // assistant row would resurrect the failed turn on next session
            // load — drop it (and only it) by its primary key.
            // Completed assistant + tool_result rows for earlier turns are
            // unchanged and stay persisted, so retry preserves their cards.
            // toolLoopDetector keeps its accumulated state — completed tools
            // shouldn't be unlearned just because the next turn errored.
            // (poppedAssistant is non-null Boolean here — the null case was
            // returned above.)
            if (poppedAssistant) {
                // [R5-C C-C-04②] The rewind deleted the transcript's tail (the
                // popped assistant row is gone from memory AND from the DB).
                // Same rewind rules as rerunFromToolBlock / retryFromMessage
                // ([FIX-R4-P F-05/F-02]): a marker anchored in the deleted
                // range must not survive — its summary describes turns the user
                // just rewound past, and the stale reading would be re-injected
                // into the retry request (the createdAt heal can re-anchor it
                // onto the retry rows) — and the context-pressure reading
                // belongs to the PRE-rewind transcript.
                dropCompactMarkerIfRewound(sid)
                resetContextPressureState()
                if (retryRowId != null) {
                    chatRepository.deleteMessageRows(listOf(retryRowId))
                }
            } else {
                AppLogger.info(
                    ChatViewModel.TAG_STREAM,
                    "retryLast: agentHistory tail was user(tool_result) — no DB cleanup needed",
                )
            }

            val baseSystemPrompt = systemPromptForSession()
            val systemPrompt = baseSystemPrompt

            // _isStreaming was already set synchronously at the top.
            // [dv29-B01] Claim-revocation guard before the stream launch: Stop
            // (cancelStream) revokes the claim (epoch → stale, token → fresh)
            // while this shell was doing DB work; never start a stream for a
            // stopped turn (same guard shape as resume()'s shell).
            if (!isActive ||
                !_isStreaming.value ||
                sendEpoch != streamingClaimEpoch ||
                claimToken !== streamingClaimToken
            ) {
                AppLogger.info(ChatViewModel.TAG_STREAM, "retryLast shell aborted before stream (claim revoked; sid=$activeSessionId)")
                return@launch
            }
            streamLaunched = true
            streamJob = launch(Dispatchers.IO) {
                AppLogger.info(ChatViewModel.TAG_STREAM, "retryLast streamJob ENTER sid=$activeSessionId")
                try {
                    val slotRunId = SessionConcurrencyManager.acquireSlot(activeSessionId)
                    AppLogger.debug(ChatViewModel.TAG_STREAM, "retryLast streamJob slot acquired")

                    try {
                        // [audit-0920] Guarded region widened — same fix as the
                        // send/resume paths and the [audit-0917] template in
                        // ChatTurnPersistence: setActive / strategy /
                        // fallback-build belong INSIDE the try that owns the
                        // releaseSlot finally. Outside it, a non-CE throw from
                        // any of them leaks the session's concurrency slot
                        // (maxConcurrent default 2 ⇒ the session queues forever
                        // behind a phantom holder) and escapes the coroutine
                        // instead of surfacing the error banner.
                        activateClaimedStream(sendEpoch, claimToken)
                        val activeFallbackStrategy = run {
                            val groupId = _selectedGroupId.value
                            groupId?.let { providerRepository.config.value.modelGroups.find { g -> g.id == it }?.fallbackStrategy }
                                ?: com.rikkaminis.app.data.model.FallbackStrategy.default
                        }
                        val fallbackProviders = buildFallbackProviders(provider)
                        AppLogger.info(ChatViewModel.TAG_STREAM, "retryLast runAgentLoop CALL")
                        val loopResult = runAgentLoop(
                            provider = provider,
                            systemPrompt = systemPrompt,
                            fallbackProviders = fallbackProviders,
                            fallbackStrategy = activeFallbackStrategy,
                        )
                        AppLogger.info(ChatViewModel.TAG_STREAM, "retryLast runAgentLoop RETURN $loopResult")
                        if (loopResult is AgentLoopRunResult.Completed) {
                            drainQueuedPrompts(provider, systemPrompt, activeFallbackStrategy)
                        }
                        AppLogger.info(ChatViewModel.TAG_STREAM, "retryLast drainQueuedPrompts RETURN")
                    } catch (e: CancellationException) {
                        AppLogger.info(ChatViewModel.TAG_STREAM, "retryLast runAgentLoop CANCELLED")
                        Log.d(ChatViewModel.TAG, "Agent loop cancelled")
                    } catch (e: Exception) {
                        AppLogger.error(ChatViewModel.TAG_STREAM, "retryLast runAgentLoop EXCEPTION ${e.javaClass.simpleName}: ${e.message}")
                        Log.e(ChatViewModel.TAG, "Agent loop error (retryLast)", e)
                        reportAgentLoopError(e)
                        // T298: completion notifier should show the ❌ variant.
                        SessionActivityTracker.markStreamError(activeSessionId)
                    } finally {
                        AppLogger.info(ChatViewModel.TAG_STREAM, "retryLast streamJob FINALLY enter")
                        synchronized(_isStreaming) {
                            if (claimToken === streamingClaimToken) {
                                // [audit-0907 B2] Reset queue-position state — same
                                // rationale as the send path's finally: whatever the
                                // worker reported while queued must not leak into the
                                // next run's typing indicator.
                                resetQueueWaitingAhead()
                                // [fix/zero-chunk-cancel] Same rationale for the network-wait clock.
                                resetAwaitingResponseSince()
                                // [T-android-overlay-reply-status-34599] Surface
                                // the assistant's most recent reply text to the
                                // overlay BEFORE setInactive so the post-completion
                                // overlay state (no-running, has-outcome) carries a
                                // non-null excerpt. Reading _messages here is safe:
                                // we're in the finally block of the agent loop and
                                // the stream has already flushed its last delta.
                                publishOverlayReplyExcerpt(activeSessionId)
                                SessionActivityTracker.setInactive(activeSessionId, _canResume.value)
                            }
                        }
                        SessionConcurrencyManager.releaseSlot(activeSessionId, slotRunId)
                        AppLogger.info(ChatViewModel.TAG_STREAM, "retryLast streamJob FINALLY exit")
                    }
                } catch (e: CancellationException) {
                    AppLogger.info(ChatViewModel.TAG_STREAM, "retryLast streamJob CANCELLED waiting for slot")
                    Log.d(ChatViewModel.TAG, "Cancelled while waiting for concurrency slot")
                }
                // [T-android-stale-streamjob-clears-isstreaming] guard +
                // epoch gate (see runRerunStreamTail).
                synchronized(_isStreaming) {
                    if (streamJob === coroutineContext[Job] && sendEpoch == streamingClaimEpoch && claimToken === streamingClaimToken) {
                        AppLogger.info(ChatViewModel.TAG_STREAM, "retryLast _isStreaming=false (about to set)")
                        _isStreaming.value = false
                    } else {
                        AppLogger.info(ChatViewModel.TAG_STREAM, "retryLast _isStreaming SKIPPED (stale job; sendEpoch=$sendEpoch claimEpoch=$streamingClaimEpoch)")
                    }
                }
                AppLogger.info(ChatViewModel.TAG_STREAM, "retryLast streamJob EXIT")
            }
            } finally {
                if (!streamLaunched) {
                    // [T-stale-finally-vs-new-claim] Only clear under our own claim.
                    synchronized(_isStreaming) {
                        if (sendEpoch == streamingClaimEpoch && claimToken === streamingClaimToken) {
                            AppLogger.info(ChatViewModel.TAG_STREAM, "retryLast _isStreaming=false (setup aborted)")
                            _isStreaming.value = false
                        } else {
                            AppLogger.info(ChatViewModel.TAG_STREAM, "retryLast _isStreaming=false SKIPPED (superseded; sendEpoch=$sendEpoch claimEpoch=$streamingClaimEpoch)")
                        }
                    }
                }
            }
        }
    }
