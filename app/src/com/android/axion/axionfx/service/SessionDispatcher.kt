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

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.audiofx.AudioEffect
import android.util.Log

/**
 * Forwards music/movie session open/close to [AxionFxService].
 * Accepts MUSIC + MOVIE + UNKNOWN content types used by YouTube / YTM / Amazon / Spotify.
 * PlaybackCallback in [SessionTracker] covers apps that never broadcast these intents (Muzza).
 */
class SessionDispatcher : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val packageName = intent.getStringExtra(AudioEffect.EXTRA_PACKAGE_NAME) ?: return
        val sessionId = intent.getIntExtra(
            AudioEffect.EXTRA_AUDIO_SESSION,
            AudioEffect.ERROR_BAD_VALUE,
        )
        val contentType = intent.getIntExtra(
            AudioEffect.EXTRA_CONTENT_TYPE,
            AudioEffect.CONTENT_TYPE_MUSIC,
        )

        if (sessionId <= 0) return
        if (!isStreamContentType(contentType)) return

        val service = Intent(context, AxionFxService::class.java).apply {
            this.action = action
            putExtra(AudioEffect.EXTRA_PACKAGE_NAME, packageName)
            putExtra(AudioEffect.EXTRA_AUDIO_SESSION, sessionId)
            putExtra(AudioEffect.EXTRA_CONTENT_TYPE, contentType)
        }
        context.startForegroundService(service)
        Log.d(TAG, "Forwarded $action session=$sessionId pkg=$packageName content=$contentType")
    }

    companion object {
        private const val TAG = "AxionFxSession"

        private fun isStreamContentType(contentType: Int): Boolean {
            // AudioEffect only defines MUSIC/MOVIE/GAME/VOICE (no UNKNOWN).
            return when (contentType) {
                AudioEffect.CONTENT_TYPE_MUSIC,
                AudioEffect.CONTENT_TYPE_MOVIE,
                AudioEffect.CONTENT_TYPE_GAME,
                AudioEffect.ERROR_BAD_VALUE -> true // omitted / misuse — still forward
                AudioEffect.CONTENT_TYPE_VOICE -> false
                else -> true
            }
        }
    }
}
