/*
 * ShizuCallRecorder: FOSS Call recording powered through ADB/Shizuku!
 *  Copyright (C) 2026-present kitsumed (Med)
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.kitsumed.shizucallrecorder.services.callDetection.voip

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import com.kitsumed.shizucallrecorder.data.AppPreferences
import com.kitsumed.shizucallrecorder.data.call.CallDirection
import com.kitsumed.shizucallrecorder.data.call.RawCallData
import com.kitsumed.shizucallrecorder.integrations.shizuku.ShizukuConnectionManager
import com.kitsumed.shizucallrecorder.services.RecordingDecisionEngine
import com.kitsumed.shizucallrecorder.services.callDetection.incall.InCallService
import com.kitsumed.shizucallrecorder.services.recording.RecordingForegroundService
import com.kitsumed.shizucallrecorder.utils.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors

/**
 * Monitors Android audio mode and active communication playback to automatically detect and record
 * third-party VoIP/meeting calls in apps that do NOT register with Android Telecom's InCallService
 * (e.g. Discord, Telegram, browser Meet, Zoom, Teams, Slack, WhatsApp/Messenger fallback, etc.).
 *
 * Coordinates tightly with [InCallService] and [RecordingForegroundService]:
 *  - Never interferes with carrier calls (`MODE_IN_CALL`) or calls already tracked by [InCallService].
 *  - Debounces start (1.5s) and stop (2.5s) so transient UI sounds or earpiece <-> Bluetooth SCO
 *    switches neither cause false starts nor split an ongoing call.
 */
class VoipAudioMonitor(context: Context) {

    companion object {
        private const val MODE_COMMUNICATION_REDIRECT = 5
        private const val START_DEBOUNCE_MS = 1_500L
        private const val STOP_DEBOUNCE_MS = 2_500L
        private const val ACTIVE_POLL_INTERVAL_MS = 4_000L
        private const val PACKAGE_LOOKUP_TIMEOUT_MS = 2_500L
    }

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val callbackExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var started = false
    @Volatile private var isVoipSessionOwned = false

    private var pendingStartJob: Job? = null
    private var pendingStopJob: Job? = null
    private var activeWatchJob: Job? = null

    private val modeListener: Any? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        AudioManager.OnModeChangedListener { mode ->
            AppLogger.v("VoipAudioMonitor: audio mode changed -> $mode")
            onAudioStateChanged(mode)
        }
    } else {
        null
    }

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
            val hasCommConfig = configs.any { cfg ->
                val usage = cfg.audioAttributes.usage
                usage == AudioAttributes.USAGE_VOICE_COMMUNICATION ||
                    usage == AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING
            }
            val currentMode = audioManager?.mode ?: AudioManager.MODE_NORMAL
            if (hasCommConfig || isVoipSessionOwned || isCommunicationMode(currentMode)) {
                onAudioStateChanged(currentMode)
            }
        }
    }

    fun start() {
        if (started) return
        val am = audioManager ?: return
        started = true
        try {
            val listener = modeListener
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && listener is AudioManager.OnModeChangedListener) {
                am.addOnModeChangedListener(callbackExecutor, listener)
            }
            am.registerAudioPlaybackCallback(playbackCallback, mainHandler)
            AppLogger.i("VoipAudioMonitor started (watching MODE_IN_COMMUNICATION & VoIP playback)")
            onAudioStateChanged(am.mode)
        } catch (e: Exception) {
            AppLogger.w("VoipAudioMonitor failed to register listeners: ${e.message}")
        }
    }

    fun stop() {
        if (!started) return
        started = false
        val am = audioManager
        if (am != null) {
            val listener = modeListener
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && listener is AudioManager.OnModeChangedListener) {
                runCatching { am.removeOnModeChangedListener(listener) }
            }
            runCatching { am.unregisterAudioPlaybackCallback(playbackCallback) }
        }
        pendingStartJob?.cancel()
        pendingStopJob?.cancel()
        activeWatchJob?.cancel()
        if (isVoipSessionOwned) {
            isVoipSessionOwned = false
            runCatching { RecordingDecisionEngine.getInstance(appContext).endRecordingSession() }
        }
        scope.cancel()
        callbackExecutor.shutdownNow()
        AppLogger.i("VoipAudioMonitor stopped")
    }

    private fun isCommunicationMode(mode: Int): Boolean {
        return mode == AudioManager.MODE_IN_COMMUNICATION || mode == MODE_COMMUNICATION_REDIRECT
    }

    private fun isCarrierCallMode(mode: Int): Boolean {
        return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE
    }

    private fun isUserUnlocked(): Boolean {
        return appContext.getSystemService(UserManager::class.java)?.isUserUnlocked == true
    }

    private fun shouldAutoRecordThirdParty(): Boolean {
        if (!isUserUnlocked()) return false
        val prefs = AppPreferences(appContext)
        if (!prefs.isRecordThirdPartyCallsEnabled()) return false
        return prefs.isAutoRecordOutgoingEnabled() || prefs.isAutoRecordIncomingEnabled()
    }

    private fun onAudioStateChanged(mode: Int) {
        if (!started) return

        // Never compete with cellular carrier calls or Telecom InCallService
        if (isCarrierCallMode(mode) || InCallService.hasActiveCall) {
            pendingStartJob?.cancel()
            pendingStartJob = null
            if (isVoipSessionOwned) {
                AppLogger.i("VoipAudioMonitor: carrier/Telecom call active; ending monitor-owned VoIP session")
                endOwnedSessionNow()
            }
            return
        }

        if (isVoipSessionOwned) {
            // If we own the active recording, cancel stop timer if communication mode is still on
            if (isCommunicationMode(mode)) {
                pendingStopJob?.cancel()
                pendingStopJob = null
            } else {
                scheduleStopCheck()
            }
            return
        }

        // Already recording from another trigger (e.g. manual or InCallService)
        if (RecordingForegroundService.isSessionActiveOrStarting) {
            pendingStartJob?.cancel()
            pendingStartJob = null
            return
        }

        if (!shouldAutoRecordThirdParty()) return

        if (isCommunicationMode(mode) || hasVoiceCommPlaybackCandidate()) {
            scheduleStartCheck()
        } else {
            pendingStartJob?.cancel()
            pendingStartJob = null
        }
    }

    private fun hasVoiceCommPlaybackCandidate(): Boolean {
        val am = audioManager ?: return false
        return runCatching {
            am.activePlaybackConfigurations.any { cfg ->
                cfg.audioAttributes.usage == AudioAttributes.USAGE_VOICE_COMMUNICATION
            }
        }.getOrDefault(false)
    }

    private fun scheduleStartCheck() {
        if (pendingStartJob?.isActive == true) return
        pendingStartJob = scope.launch {
            delay(START_DEBOUNCE_MS)
            if (!started || isVoipSessionOwned) return@launch
            if (InCallService.hasActiveCall || RecordingForegroundService.isSessionActiveOrStarting) return@launch
            if (!shouldAutoRecordThirdParty()) return@launch

            val mode = audioManager?.mode ?: AudioManager.MODE_NORMAL
            if (isCarrierCallMode(mode)) return@launch

            val inCommMode = isCommunicationMode(mode)
            val detectedPkg = queryActiveVoipPackageViaShell()

            // Require either active MODE_IN_COMMUNICATION or a shell-confirmed active VoIP playback/mic client.
            if (!inCommMode && detectedPkg == null) {
                AppLogger.v("VoipAudioMonitor: debounce check found no active VoIP call (mode=$mode, pkg=null)")
                return@launch
            }

            // Re-check right before firing so a simultaneous InCallService callback wins cleanly.
            if (InCallService.hasActiveCall || RecordingForegroundService.isSessionActiveOrStarting) return@launch

            val pkgName = detectedPkg ?: "unknown.voip"
            AppLogger.i("VoipAudioMonitor: detected active third-party VoIP call (mode=$mode, pkg=$pkgName); starting recording")

            val rawCallData = RawCallData(
                rawPhoneNumber = "",
                direction = CallDirection.OUTGOING,
                osProvidedCallerName = null,
                packageName = pkgName
            )
            val sent = RecordingDecisionEngine.getInstance(appContext).executeDecisionPipeline(rawCallData)
            if (sent) {
                isVoipSessionOwned = true
                startActiveSessionWatch()
            }
        }
    }

    private fun scheduleStopCheck() {
        if (pendingStopJob?.isActive == true) return
        pendingStopJob = scope.launch {
            delay(STOP_DEBOUNCE_MS)
            if (!started || !isVoipSessionOwned) return@launch
            val mode = audioManager?.mode ?: AudioManager.MODE_NORMAL
            if (isCommunicationMode(mode)) return@launch

            val activePkg = queryActiveVoipPackageViaShell()
            if (activePkg != null) {
                // App still has active VOICE_COMMUNICATION playback/mic even after mode returned to NORMAL
                return@launch
            }
            AppLogger.i("VoipAudioMonitor: VoIP session ended (mode=$mode, activePkg=null); stopping recording")
            endOwnedSessionNow()
        }
    }

    private fun startActiveSessionWatch() {
        activeWatchJob?.cancel()
        activeWatchJob = scope.launch {
            while (isActive && started && isVoipSessionOwned) {
                delay(ACTIVE_POLL_INTERVAL_MS)
                // If user manually stopped recording from notification/overlay, release ownership
                if (!RecordingForegroundService.isSessionActiveOrStarting) {
                    AppLogger.d("VoipAudioMonitor: recording service already stopped; clearing monitor ownership")
                    isVoipSessionOwned = false
                    break
                }
                val mode = audioManager?.mode ?: AudioManager.MODE_NORMAL
                if (!isCommunicationMode(mode)) {
                    val activePkg = queryActiveVoipPackageViaShell()
                    if (activePkg == null) {
                        // Use the debounced stop path so transient route changes (e.g. earpiece -> BT SCO)
                        // cannot split an active call when the periodic watchdog ticks.
                        scheduleStopCheck()
                    }
                }
            }
        }
    }

    private fun endOwnedSessionNow() {
        pendingStopJob?.cancel()
        pendingStopJob = null
        activeWatchJob?.cancel()
        activeWatchJob = null
        if (isVoipSessionOwned) {
            isVoipSessionOwned = false
            RecordingDecisionEngine.getInstance(appContext).endRecordingSession()
        }
    }

    private suspend fun queryActiveVoipPackageViaShell(): String? {
        if (!ShizukuConnectionManager.isAvailable() || !ShizukuConnectionManager.hasPermission(appContext)) {
            return null
        }
        val manager = ShizukuConnectionManager(appContext)
        return try {
            withTimeoutOrNull(PACKAGE_LOOKUP_TIMEOUT_MS) {
                val service = manager.getShellService()
                service.activeVoipPackage
            }
        } catch (e: Exception) {
            AppLogger.v("VoipAudioMonitor: shell package lookup skipped (${e.message})")
            null
        } finally {
            runCatching { manager.unbind() }
        }
    }
}
