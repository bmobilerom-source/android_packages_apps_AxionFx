/*
 * Copyright 2025-2026 AxionOS / BMobile
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.axion.axionfx.service

import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioSystem
import android.os.Handler
import android.util.Log
import android.util.SparseLongArray
import com.android.axion.axionfx.AxionFxController

/**
 * Robust multi-session attach for streamers that skip OPEN/CLOSE intents
 * (Spotify, YouTube / YouTube Music, Amazon Music, Muzza/ExoPlayer, etc.).
 *
 * Critical ExoPlayer/Muzza rule:
 * Never bind an insert effect on OPEN or before the track is writing.
 * Attaching too early (FX already on → then press play) mutes Muzza;
 * attaching after playback is already STARTED works. So we only attach
 * after PLAYER_STATE_STARTED + a short settle delay.
 */
internal class SessionTracker(
    private val audioManager: AudioManager?,
    private val handler: Handler,
    private val isMasterEnabled: () -> Boolean,
    private val onAttached: (sessionId: Int) -> Unit,
    private val onSessionsChanged: () -> Unit,
) {
    private val intentOwned = mutableSetOf<Int>()
    private val playbackOwned = mutableSetOf<Int>()
    private val detachAtMs = SparseLongArray()
    private val retryCount = SparseLongArray()
    private val pendingAttach = mutableMapOf<Int, Runnable>()

    private val resyncRunnable = object : Runnable {
        override fun run() {
            resyncFromAudioManager("periodic")
            ensureEffectsEnabled()
            handler.postDelayed(this, RESYNC_INTERVAL_MS)
        }
    }

    private val detachSweepRunnable = Runnable { sweepDetaches() }

    fun start() {
        resyncFromAudioManager("start")
        handler.removeCallbacks(resyncRunnable)
        handler.postDelayed(resyncRunnable, RESYNC_INTERVAL_MS)
    }

    fun stop() {
        handler.removeCallbacks(resyncRunnable)
        handler.removeCallbacks(detachSweepRunnable)
        handler.removeCallbacksAndMessages(TOKEN_RETRY)
        clearAllDeferredAttaches()
        intentOwned.clear()
        playbackOwned.clear()
        detachAtMs.clear()
        retryCount.clear()
    }

    fun onOpenIntent(sessionId: Int) {
        if (sessionId <= 0) return
        cancelDetach(sessionId)
        intentOwned.add(sessionId)
        // Do NOT attach here. MusicFX OPEN fires when the session is created,
        // often before AudioTrack is writing — that mutes ExoPlayer/Muzza.
        Log.d(TAG, "open-intent session=$sessionId (defer until playing)")
        resyncFromAudioManager("open-intent")
    }

    fun onCloseIntent(sessionId: Int) {
        if (sessionId <= 0) return
        intentOwned.remove(sessionId)
        cancelDeferredAttach(sessionId)
        scheduleDetach(sessionId, CLOSE_INTENT_HOLD_MS, "close-intent")
    }

    fun onPlaybackConfigs(configs: List<AudioPlaybackConfiguration>) {
        if (!isMasterEnabled()) return
        if (isRecording()) return

        val active = LinkedHashSet<Int>()
        val hold = LinkedHashSet<Int>()

        for (cfg in configs) {
            val sid = safeSessionId(cfg)
            if (sid <= 0) continue
            if (!isStreamCandidate(cfg)) continue

            when (cfg.playerState) {
                AudioPlaybackConfiguration.PLAYER_STATE_STARTED -> {
                    active.add(sid)
                    hold.add(sid)
                }
                AudioPlaybackConfiguration.PLAYER_STATE_PAUSED,
                AudioPlaybackConfiguration.PLAYER_STATE_IDLE -> {
                    // Keep FX across seek/buffer for ExoPlayer-based apps.
                    hold.add(sid)
                }
            }
        }

        for (sid in active) {
            cancelDetach(sid)
            playbackOwned.add(sid)
            scheduleDeferredAttach(sid, "playback-started")
        }

        // Sessions still paused/idle: keep ownership, do not attach yet.
        for (sid in hold) {
            if (sid !in active) {
                playbackOwned.add(sid)
                cancelDetach(sid)
                // If never attached (user paused before settle), drop pending attach.
                if (!AxionFxController.hasSession(sid)) {
                    cancelDeferredAttach(sid)
                }
            }
        }

        // Detach playback-owned sessions that disappeared from configs entirely.
        for (sid in playbackOwned.toList()) {
            if (sid in hold || sid in intentOwned) continue
            cancelDeferredAttach(sid)
            scheduleDetach(sid, PLAYBACK_HOLD_MS, "playback-gone")
        }

        onSessionsChanged()
        Log.d(
            TAG,
            "sync active=$active hold=$hold intent=$intentOwned " +
                "fx=${AxionFxController.activeSessionIds()} pending=${pendingAttach.keys}",
        )
    }

    fun resyncFromAudioManager(reason: String) {
        val configs = audioManager?.activePlaybackConfigurations ?: return
        Log.d(TAG, "resync ($reason) configs=${configs.size}")
        onPlaybackConfigs(configs)
    }

    private fun scheduleDeferredAttach(sessionId: Int, reason: String) {
        if (!isMasterEnabled()) return
        if (isRecording()) return
        if (AxionFxController.hasSession(sessionId)) {
            AxionFxController.ensureEnabled(sessionId)
            return
        }
        // Refresh settle timer on each STARTED signal (track restart / seek).
        cancelDeferredAttach(sessionId)
        val r = Runnable {
            pendingAttach.remove(sessionId)
            if (!isMasterEnabled() || isRecording()) return@Runnable
            if (AxionFxController.hasSession(sessionId)) return@Runnable
            if (!isSessionStarted(sessionId)) {
                Log.d(TAG, "defer-skip session=$sessionId not started")
                return@Runnable
            }
            tryAttach(sessionId, "$reason-settled")
        }
        pendingAttach[sessionId] = r
        handler.postDelayed(r, POST_START_ATTACH_DELAY_MS)
        Log.d(
            TAG,
            "defer attach session=$sessionId in ${POST_START_ATTACH_DELAY_MS}ms ($reason)",
        )
    }

    private fun cancelDeferredAttach(sessionId: Int) {
        pendingAttach.remove(sessionId)?.let { handler.removeCallbacks(it) }
    }

    private fun clearAllDeferredAttaches() {
        for ((_, r) in pendingAttach) {
            handler.removeCallbacks(r)
        }
        pendingAttach.clear()
    }

    private fun isSessionStarted(sessionId: Int): Boolean {
        val configs = audioManager?.activePlaybackConfigurations ?: return false
        for (cfg in configs) {
            if (safeSessionId(cfg) != sessionId) continue
            if (!isStreamCandidate(cfg)) continue
            if (cfg.playerState == AudioPlaybackConfiguration.PLAYER_STATE_STARTED) {
                return true
            }
        }
        return false
    }

    private fun tryAttach(sessionId: Int, reason: String) {
        if (!isMasterEnabled()) return
        if (isRecording()) return
        if (AxionFxController.hasSession(sessionId)) {
            AxionFxController.ensureEnabled(sessionId)
            return
        }
        val ok = AxionFxController.attachSession(sessionId)
        if (ok) {
            retryCount.delete(sessionId)
            // Push params first, then enable — prevents mute races on attach.
            onAttached(sessionId)
            AxionFxController.ensureEnabled(sessionId)
            onSessionsChanged()
            Log.i(TAG, "attached session=$sessionId reason=$reason")
        } else {
            val n = retryCount.get(sessionId, 0) + 1
            retryCount.put(sessionId, n)
            if (n <= MAX_ATTACH_RETRIES) {
                val delay = ATTACH_RETRY_BASE_MS * n
                handler.postAtTime(
                    {
                        tryAttach(sessionId, "retry-$n")
                    },
                    TOKEN_RETRY,
                    android.os.SystemClock.uptimeMillis() + delay,
                )
                Log.w(TAG, "attach failed session=$sessionId reason=$reason; retry in ${delay}ms")
            }
        }
    }

    private fun scheduleDetach(sessionId: Int, holdMs: Long, reason: String) {
        val whenMs = android.os.SystemClock.uptimeMillis() + holdMs
        val existing = detachAtMs.get(sessionId, 0)
        if (existing != 0L && existing <= whenMs) {
            // Already scheduled sooner or equal — keep earlier detach.
            return
        }
        detachAtMs.put(sessionId, whenMs)
        handler.removeCallbacks(detachSweepRunnable)
        handler.postDelayed(detachSweepRunnable, holdMs)
        Log.d(TAG, "schedule detach session=$sessionId in ${holdMs}ms ($reason)")
    }

    private fun cancelDetach(sessionId: Int) {
        detachAtMs.delete(sessionId)
    }

    private fun sweepDetaches() {
        val now = android.os.SystemClock.uptimeMillis()
        var nextDelay = Long.MAX_VALUE
        val toRemove = ArrayList<Int>()
        for (i in 0 until detachAtMs.size()) {
            val sid = detachAtMs.keyAt(i)
            val at = detachAtMs.valueAt(i)
            if (at <= now) {
                if (sid in intentOwned) continue
                toRemove.add(sid)
            } else {
                nextDelay = minOf(nextDelay, at - now)
            }
        }
        for (sid in toRemove) {
            detachAtMs.delete(sid)
            playbackOwned.remove(sid)
            cancelDeferredAttach(sid)
            AxionFxController.detachSession(sid)
            Log.i(TAG, "detached session=$sid")
        }
        if (toRemove.isNotEmpty()) onSessionsChanged()
        if (nextDelay != Long.MAX_VALUE && detachAtMs.size() > 0) {
            handler.removeCallbacks(detachSweepRunnable)
            handler.postDelayed(detachSweepRunnable, nextDelay)
        }
    }

    private fun ensureEffectsEnabled() {
        for (sid in AxionFxController.activeSessionIds()) {
            AxionFxController.ensureEnabled(sid)
        }
    }

    companion object {
        private const val TAG = "AxionFxSessions"
        private const val RESYNC_INTERVAL_MS = 2_000L
        private const val PLAYBACK_HOLD_MS = 4_000L
        private const val CLOSE_INTENT_HOLD_MS = 1_500L
        private const val ATTACH_RETRY_BASE_MS = 250L
        private const val MAX_ATTACH_RETRIES = 8
        /** Wait until AudioTrack is writing before binding insert FX (Muzza/ExoPlayer). */
        private const val POST_START_ATTACH_DELAY_MS = 500L
        private val TOKEN_RETRY = Any()

        private fun safeSessionId(cfg: AudioPlaybackConfiguration): Int {
            return try {
                cfg.sessionId
            } catch (_: Throwable) {
                0
            }
        }

        fun isStreamCandidate(cfg: AudioPlaybackConfiguration): Boolean {
            val attrs = try {
                cfg.audioAttributes
            } catch (_: Throwable) {
                null
            } ?: return false

            val usage = attrs.usage
            val content = attrs.contentType

            // Hard deny telephony / alerts / UI beeps.
            when (usage) {
                AudioAttributes.USAGE_VOICE_COMMUNICATION,
                AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING,
                AudioAttributes.USAGE_ALARM,
                AudioAttributes.USAGE_NOTIFICATION_RINGTONE,
                AudioAttributes.USAGE_NOTIFICATION,
                AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_REQUEST,
                AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT,
                AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_DELAYED,
                AudioAttributes.USAGE_NOTIFICATION_EVENT,
                AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY,
                AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
                AudioAttributes.USAGE_ASSISTANCE_SONIFICATION -> return false
            }

            // Spotify / YTM / Amazon / Muzza / YouTube typically use these.
            when (usage) {
                AudioAttributes.USAGE_MEDIA,
                AudioAttributes.USAGE_GAME,
                AudioAttributes.USAGE_UNKNOWN,
                AudioAttributes.USAGE_ASSISTANT -> return true
            }

            // ExoPlayer / Media3 fallbacks: content type set even if usage is odd.
            return when (content) {
                AudioAttributes.CONTENT_TYPE_MUSIC,
                AudioAttributes.CONTENT_TYPE_MOVIE,
                AudioAttributes.CONTENT_TYPE_SPEECH,
                AudioAttributes.CONTENT_TYPE_UNKNOWN -> true
                else -> false
            }
        }

        fun isRecording(): Boolean {
            return try {
                AudioSystem.isSourceActive(0) || AudioSystem.isSourceActive(6)
            } catch (_: Throwable) {
                false
            }
        }
    }
}
