/*
 * ShizuCallRecorder: FOSS Call recording powered through ADB/Shizuku!
 *  Copyright (C) 2026-present kitsumed (Med)
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.kitsumed.shizucallrecorder.services.shell

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import com.kitsumed.shizucallrecorder.integrations.scrcpy.ScrcpyAudioCodec
import com.kitsumed.shizucallrecorder.integrations.scrcpy.ScrcpyConfig
import com.kitsumed.shizucallrecorder.utils.AppLogger
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Native UID-2000 (shell) dual-stream VoIP audio capture & AAC encoder.
 *
 * Why this exists:
 *  - Third-party VoIP apps (Google Meet, WhatsApp, Discord, Telegram, Zoom, Messenger, Signal, etc.)
 *    do not route through the cellular modem VOICE_CALL path.
 *  - Single mic sources (VOICE_PERFORMANCE / VOICE_COMMUNICATION) only capture the local mic and
 *    miss remote callers completely when using Bluetooth or earpiece.
 *  - scrcpy-server's AudioPlaybackCapture only registers USAGE_MEDIA (omitting USAGE_VOICE_COMMUNICATION)
 *    and doesn't mix local mic audio.
 *
 * Running inside [ShellService] (UID 2000 with CAPTURE_VOICE_COMMUNICATION_OUTPUT, CAPTURE_AUDIO_OUTPUT,
 * MODIFY_AUDIO_ROUTING, and RECORD_AUDIO), this pipeline:
 *  1. Registers a non-disruptive ROUTE_FLAG_LOOP_BACK_RENDER AudioPolicy matching USAGE_VOICE_COMMUNICATION
 *     (plus SIGNALLING, MEDIA, GAME, UNKNOWN) with voiceCommunicationCaptureAllowed(true), so the user
 *     hears the call normally on Bluetooth/earpiece/speaker while we tap the digital remote audio.
 *  2. Opens a concurrent non-privacy-sensitive mic AudioRecord (VOICE_COMMUNICATION -> VOICE_RECOGNITION -> MIC)
 *     so the VoIP app's own mic stays unaffected while we capture the local speaker.
 *  3. Mixes remote + local PCM into stereo 48kHz AAC-LC via MediaCodec and emits the exact scrcpy v4.0
 *     wire format (4-byte FourCC + 12-byte packet headers) over the existing ParcelFileDescriptor pipe.
 */
class ShellVoipDualAudioPipeline(private val baseContext: Context?) {

    companion object {
        const val SOURCE_KEY_VOIP_DUAL = "voip-dual"

        private const val SAMPLE_RATE = ScrcpyConfig.AUDIO_SAMPLE_RATE // 48000
        private const val OUT_CHANNELS = ScrcpyConfig.AUDIO_CHANNELS   // 2 (stereo)
        private const val FRAME_SAMPLES = 960                          // 20ms @ 48kHz
        private const val FRAME_DURATION_US = 20_000L
        private const val FRAME_DURATION_NS = 20_000_000L
        private const val RING_FRAMES = 12                             // 240ms jitter buffer
        private const val MIN_VOIP_AAC_BITRATE = 48_000

        // Matches ScrcpyClient packet flag layout (scrcpy v4.0 Streamer.java)
        private const val PACKET_FLAG_CONFIG = 1L shl 62
        private const val PTS_MASK = (1L shl 61) - 1L

        private val IGNORED_VOIP_PACKAGES = setOf(
            "com.android.shell",
            "com.kitsumed.shizucallrecorder",
            "com.android.phone",
            "com.android.server.telecom",
            "com.google.android.dialer",
            "com.android.dialer",
            "com.google.android.as",
            "com.google.android.googlequicksearchbox",
            "com.google.android.tts",
            "android",
            "com.android.systemui"
        )

        /**
         * Creates a Context whose package/opPackage/AttributionSource all identify as
         * `com.android.shell` (matching UID 2000), required by Android 12+ AudioFlinger
         * attribution validation.
         */
        fun resolveShellContext(provided: Context?): Context {
            val sysCtx = provided ?: run {
                val atClass = Class.forName("android.app.ActivityThread")
                val currentAt = runCatching { atClass.getMethod("currentActivityThread").invoke(null) }.getOrNull()
                    ?: atClass.getMethod("systemMain").invoke(null)
                atClass.getMethod("getSystemContext").invoke(currentAt) as Context
            }
            return ShellAttributionContext(sysCtx)
        }

        /**
         * Inspects active Android AudioService playback & recording configurations from UID 2000
         * to identify which third-party app currently owns an active VoIP/communication session.
         */
        fun detectActiveVoipPackage(providedContext: Context?): String? {
            return try {
                val ctx = resolveShellContext(providedContext)
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
                val pm = ctx.packageManager

                // 1. Check active VOICE_COMMUNICATION / SIGNALLING playbacks (highest confidence)
                val playbacks = am.activePlaybackConfigurations
                for (cfg in playbacks) {
                    val usage = cfg.audioAttributes.usage
                    val isCommPlayback = usage == AudioAttributes.USAGE_VOICE_COMMUNICATION ||
                        usage == AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING
                    if (!isCommPlayback) continue
                    if (!isPlaybackActive(cfg)) continue

                    val pkg = resolvePlaybackPackage(cfg, pm)
                    if (pkg != null && pkg !in IGNORED_VOIP_PACKAGES) {
                        return pkg
                    }
                }

                // 2. Check active VOICE_COMMUNICATION / MIC recordings (captures apps that hold mic while listening)
                val recordings = am.activeRecordingConfigurations
                for (cfg in recordings) {
                    val src = cfg.clientAudioSource
                    if (src != MediaRecorder.AudioSource.VOICE_COMMUNICATION &&
                        src != MediaRecorder.AudioSource.MIC &&
                        src != MediaRecorder.AudioSource.VOICE_PERFORMANCE &&
                        src != MediaRecorder.AudioSource.VOICE_RECOGNITION
                    ) {
                        continue
                    }
                    val pkg = resolveRecordingPackage(cfg, pm)
                    if (pkg != null && pkg !in IGNORED_VOIP_PACKAGES) {
                        return pkg
                    }
                }

                // 3. If in MODE_IN_COMMUNICATION, also check active MEDIA playback (e.g. browser/web meetings)
                val mode = am.mode
                if (mode == AudioManager.MODE_IN_COMMUNICATION || mode == 5 /* MODE_COMMUNICATION_REDIRECT */) {
                    for (cfg in playbacks) {
                        if (cfg.audioAttributes.usage == AudioAttributes.USAGE_MEDIA && isPlaybackActive(cfg)) {
                            val pkg = resolvePlaybackPackage(cfg, pm)
                            if (pkg != null && pkg !in IGNORED_VOIP_PACKAGES) {
                                return pkg
                            }
                        }
                    }
                }

                null
            } catch (e: Exception) {
                AppLogger.w("detectActiveVoipPackage failed: ${e.message}")
                null
            }
        }

        private fun isPlaybackActive(cfg: AudioPlaybackConfiguration): Boolean {
            // Prefer getPlayerState() == PLAYER_STATE_STARTED (2), then isActive().
            // Never default to true on unknown state so stopped/idle players cannot trigger false positives.
            try {
                val state = AudioPlaybackConfiguration::class.java.getMethod("getPlayerState").invoke(cfg) as? Int
                if (state != null) return state == 2 // PLAYER_STATE_STARTED
            } catch (_: Throwable) {
            }
            return try {
                (AudioPlaybackConfiguration::class.java.getMethod("isActive").invoke(cfg) as? Boolean) ?: false
            } catch (_: Throwable) {
                false
            }
        }

        private fun resolvePlaybackPackage(cfg: AudioPlaybackConfiguration, pm: android.content.pm.PackageManager): String? {
            val uid = try {
                AudioPlaybackConfiguration::class.java.getMethod("getClientUid").invoke(cfg) as? Int ?: -1
            } catch (_: Throwable) {
                -1
            }
            if (uid <= 1000) return null
            return runCatching { pm.getPackagesForUid(uid)?.firstOrNull() }.getOrNull()
        }

        private fun resolveRecordingPackage(cfg: AudioRecordingConfiguration, pm: android.content.pm.PackageManager): String? {
            val directPkg = try {
                AudioRecordingConfiguration::class.java.getMethod("getClientPackageName").invoke(cfg) as? String
            } catch (_: Throwable) {
                null
            }
            if (!directPkg.isNullOrBlank()) return directPkg
            val uid = try {
                AudioRecordingConfiguration::class.java.getMethod("getClientUid").invoke(cfg) as? Int ?: -1
            } catch (_: Throwable) {
                -1
            }
            if (uid <= 1000) return null
            return runCatching { pm.getPackagesForUid(uid)?.firstOrNull() }.getOrNull()
        }
    }

    private class ShellAttributionContext(base: Context) : ContextWrapper(base) {
        private val attrSource: AttributionSource? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            AttributionSource.Builder(Process.myUid())
                .setPackageName("com.android.shell")
                .build()
        } else {
            null
        }

        override fun getPackageName(): String = "com.android.shell"
        override fun getOpPackageName(): String = "com.android.shell"

        override fun getAttributionSource(): AttributionSource {
            return attrSource ?: super.getAttributionSource()
        }
    }

    /**
     * Thread-safe circular short buffer. If producer outpaces consumer (clock drift),
     * oldest samples are dropped so audio stays tightly synchronized.
     */
    private class PcmShortRingBuffer(private val capacity: Int) {
        private val data = ShortArray(capacity)
        private var readPos = 0
        private var writePos = 0
        private var available = 0

        @Synchronized
        fun write(src: ShortArray, count: Int) {
            var offset = 0
            var remaining = count
            if (remaining >= capacity) {
                offset = remaining - capacity
                remaining = capacity
                readPos = 0
                writePos = 0
                available = 0
            } else if (available + remaining > capacity) {
                val drop = available + remaining - capacity
                readPos = (readPos + drop) % capacity
                available -= drop
            }
            while (remaining > 0) {
                val chunk = minOf(remaining, capacity - writePos)
                System.arraycopy(src, offset, data, writePos, chunk)
                writePos = (writePos + chunk) % capacity
                offset += chunk
                remaining -= chunk
                available += chunk
            }
        }

        @Synchronized
        fun readOrZero(dst: ShortArray, count: Int): Int {
            val toRead = minOf(count, available)
            var offset = 0
            var remaining = toRead
            while (remaining > 0) {
                val chunk = minOf(remaining, capacity - readPos)
                System.arraycopy(data, readPos, dst, offset, chunk)
                readPos = (readPos + chunk) % capacity
                offset += chunk
                remaining -= chunk
                available -= chunk
            }
            if (toRead < count) {
                dst.fill(0, toRead, count)
            }
            return toRead
        }
    }

    private val running = AtomicBoolean(false)
    private var audioManager: AudioManager? = null
    private var registeredPolicy: Any? = null
    private var loopbackRecord: AudioRecord? = null
    private var micRecord: AudioRecord? = null
    private var encoderThread: Thread? = null
    private var loopbackThread: Thread? = null
    private var micThread: Thread? = null
    private var pipeWriteEnd: ParcelFileDescriptor? = null

    fun isActive(): Boolean = running.get()

    @SuppressLint("MissingPermission")
    fun startCapture(audioBitRate: Int): ParcelFileDescriptor? {
        if (!running.compareAndSet(false, true)) {
            AppLogger.w("ShellVoipDualAudioPipeline.startCapture() rejected: session already active")
            return null
        }

        var pipeReadEnd: ParcelFileDescriptor? = null
        try {
            val shellCtx = resolveShellContext(baseContext)
            val am = shellCtx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                ?: throw IllegalStateException("AudioManager unavailable in ShellService")
            audioManager = am

            // 1. Register loopback+render AudioPolicy for VoIP remote downlink
            val (policy, mixReg) = registerVoipLoopbackPolicy(shellCtx, am)
            registeredPolicy = policy
            val loopback = buildLoopbackAudioRecord(shellCtx, mixReg)
            loopbackRecord = loopback
            loopback.startRecording()
            if (loopback.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("Loopback AudioRecord failed to enter RECORDSTATE_RECORDING (state=${loopback.recordingState})")
            }
            AppLogger.i("VoIP loopback AudioPolicy active (mix=$mixReg)")

            // 2. Open concurrent non-privacy-sensitive mic AudioRecord for local speaker
            val mic = openConcurrentMic(shellCtx)
            micRecord = mic
            if (mic != null) {
                AppLogger.i("VoIP concurrent mic capture active (source=${mic.audioSource})")
            } else {
                AppLogger.w("VoIP concurrent mic unavailable; continuing with remote loopback audio only")
            }

            // 3. Create kernel pipe to return read-end to app process
            val pipe = ParcelFileDescriptor.createPipe()
            pipeReadEnd = pipe[0]
            val writeEnd = pipe[1]
            pipeWriteEnd = writeEnd

            val remoteRing = PcmShortRingBuffer(FRAME_SAMPLES * OUT_CHANNELS * RING_FRAMES)
            val micRing = PcmShortRingBuffer(FRAME_SAMPLES * RING_FRAMES)

            // 4. Start reader threads
            loopbackThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                val buf = ShortArray(FRAME_SAMPLES * OUT_CHANNELS)
                while (running.get()) {
                    val read = try {
                        loopback.read(buf, 0, buf.size)
                    } catch (_: Throwable) {
                        break
                    }
                    if (read > 0) {
                        remoteRing.write(buf, read)
                    } else if (read < 0) {
                        AppLogger.w("VoIP loopback read returned error $read")
                        break
                    }
                }
            }, "VoipLoopbackReader").apply { isDaemon = true; start() }

            if (mic != null) {
                micThread = Thread({
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                    val buf = ShortArray(FRAME_SAMPLES)
                    while (running.get()) {
                        val read = try {
                            mic.read(buf, 0, buf.size)
                        } catch (_: Throwable) {
                            break
                        }
                        if (read > 0) {
                            micRing.write(buf, read)
                        } else if (read < 0) {
                            AppLogger.w("VoIP mic read returned error $read")
                            break
                        }
                    }
                }, "VoipMicReader").apply { isDaemon = true; start() }
            }

            // 5. Start steady 20ms mixer + AAC encoder -> scrcpy v4.0 wire stream
            val effectiveBitRate = audioBitRate.coerceAtLeast(MIN_VOIP_AAC_BITRATE)
            encoderThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                runMixerAndEncoder(writeEnd, remoteRing, micRing, effectiveBitRate)
            }, "VoipMixerEncoder").apply { isDaemon = true; start() }

            AppLogger.i("ShellVoipDualAudioPipeline started cleanly (aac @ ${effectiveBitRate}bps, 48kHz stereo)")
            return pipeReadEnd
        } catch (e: Exception) {
            AppLogger.e("ShellVoipDualAudioPipeline startup failed: ${e.message}", e)
            runCatching { pipeReadEnd?.close() }
            stopCapture()
            return null
        }
    }

    fun stopCapture() {
        val wasRunning = running.getAndSet(false)

        // Stop AudioRecords first to unblock any blocking read() calls in reader threads
        runCatching { loopbackRecord?.stop() }
        runCatching { micRecord?.stop() }

        // Give encoder thread a short window to flush EOS & close the pipe cleanly
        val enc = encoderThread
        if (enc != null && enc !== Thread.currentThread()) {
            runCatching { enc.join(2000L) }
        }
        val lbt = loopbackThread
        if (lbt != null && lbt !== Thread.currentThread()) {
            runCatching { lbt.join(500L) }
        }
        val mt = micThread
        if (mt != null && mt !== Thread.currentThread()) {
            runCatching { mt.join(500L) }
        }

        runCatching { loopbackRecord?.release() }
        runCatching { micRecord?.release() }
        runCatching { pipeWriteEnd?.close() }

        val policy = registeredPolicy
        val am = audioManager
        if (policy != null && am != null) {
            runCatching {
                val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
                AudioManager::class.java.getMethod("unregisterAudioPolicy", policyClass).invoke(am, policy)
                AppLogger.d("VoIP AudioPolicy unregistered cleanly")
            }.onFailure { e ->
                AppLogger.w("Failed to unregister VoIP AudioPolicy: ${e.message}")
            }
        }

        loopbackRecord = null
        micRecord = null
        registeredPolicy = null
        audioManager = null
        encoderThread = null
        loopbackThread = null
        micThread = null
        pipeWriteEnd = null

        if (wasRunning) {
            AppLogger.i("ShellVoipDualAudioPipeline stopped and released")
        }
    }

    private fun registerVoipLoopbackPolicy(shellCtx: Context, am: AudioManager): Pair<Any, String> {
        val ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule")
        val ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
        val ruleBuilder = ruleBuilderClass.getConstructor().newInstance()

        val mixRolePlayers = ruleClass.getField("MIX_ROLE_PLAYERS").getInt(null)
        ruleBuilderClass.getMethod("setTargetMixRole", Int::class.javaPrimitiveType).invoke(ruleBuilder, mixRolePlayers)

        val ruleMatchUsage = ruleClass.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null)
        val addMixRule = ruleBuilderClass.getMethod("addMixRule", Int::class.javaPrimitiveType, Any::class.java)
        val usages = intArrayOf(
            AudioAttributes.USAGE_VOICE_COMMUNICATION,
            AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING,
            AudioAttributes.USAGE_MEDIA,
            AudioAttributes.USAGE_GAME,
            AudioAttributes.USAGE_UNKNOWN
        )
        for (usage in usages) {
            val attr = AudioAttributes.Builder().setUsage(usage).build()
            addMixRule.invoke(ruleBuilder, ruleMatchUsage, attr)
        }
        // CRITICAL: Must be called BEFORE build() so AudioPolicy actually permits voice communication capture.
        runCatching {
            ruleBuilderClass.getMethod("voiceCommunicationCaptureAllowed", Boolean::class.javaPrimitiveType)
                .invoke(ruleBuilder, true)
        }
        val mixingRule = ruleBuilderClass.getMethod("build").invoke(ruleBuilder)

        val mixClass = Class.forName("android.media.audiopolicy.AudioMix")
        val mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
        val mixBuilder = mixBuilderClass.getConstructor(ruleClass).newInstance(mixingRule)

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        mixBuilderClass.getMethod("setFormat", AudioFormat::class.java).invoke(mixBuilder, format)

        // ROUTE_FLAG_LOOP_BACK_RENDER taps the stream while continuing normal playback on earpiece/BT/speaker.
        val routeFlag = mixClass.getField("ROUTE_FLAG_LOOP_BACK_RENDER").getInt(null)
        mixBuilderClass.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(mixBuilder, routeFlag)
        val audioMix = mixBuilderClass.getMethod("build").invoke(mixBuilder)

        val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
        val policyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
        val policyBuilder = policyBuilderClass.getConstructor(Context::class.java).newInstance(shellCtx)
        policyBuilderClass.getMethod("addMix", mixClass).invoke(policyBuilder, audioMix)
        val policy = policyBuilderClass.getMethod("build").invoke(policyBuilder)
            ?: throw IllegalStateException("AudioPolicy.Builder.build() returned null")

        val result = AudioManager::class.java.getMethod("registerAudioPolicy", policyClass)
            .invoke(am, policy) as Int
        if (result != 0) {
            throw IllegalStateException("registerAudioPolicy returned error code $result")
        }

        val registration = mixClass.getMethod("getRegistration").invoke(audioMix) as String
        return policy to registration
    }

    @SuppressLint("MissingPermission")
    private fun buildLoopbackAudioRecord(shellCtx: Context, mixRegistration: String): AudioRecord {
        val aaBuilder = AudioAttributes.Builder()
        AudioAttributes.Builder::class.java
            .getMethod("setInternalCapturePreset", Int::class.javaPrimitiveType)
            .invoke(aaBuilder, MediaRecorder.AudioSource.REMOTE_SUBMIX)
        AudioAttributes.Builder::class.java
            .getMethod("addTag", String::class.java)
            .invoke(aaBuilder, "addr=$mixRegistration")
        val captureAttributes = aaBuilder.build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val recBuilder = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minBuf * 4, FRAME_SAMPLES * OUT_CHANNELS * 2 * 8))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            recBuilder.setContext(shellCtx)
        }
        AudioRecord.Builder::class.java
            .getMethod("setAudioAttributes", AudioAttributes::class.java)
            .invoke(recBuilder, captureAttributes)

        return recBuilder.build()
    }

    @SuppressLint("MissingPermission")
    private fun openConcurrentMic(shellCtx: Context): AudioRecord? {
        val candidates = intArrayOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        val monoFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)

        for (src in candidates) {
            var candidate: AudioRecord? = null
            try {
                val builder = AudioRecord.Builder()
                    .setAudioSource(src)
                    .setAudioFormat(monoFormat)
                    .setBufferSizeInBytes(maxOf(minBuf * 4, FRAME_SAMPLES * 2 * 8))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    builder.setContext(shellCtx)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    // Never mark our background tap privacy-sensitive so we never silence the VoIP app's mic.
                    builder.setPrivacySensitive(false)
                }
                candidate = builder.build()
                candidate.startRecording()
                if (candidate.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    return candidate
                }
                candidate.release()
            } catch (e: Exception) {
                AppLogger.w("Concurrent mic source $src failed: ${e.message}")
                runCatching { candidate?.release() }
            }
        }
        return null
    }

    private fun runMixerAndEncoder(
        writeEnd: ParcelFileDescriptor,
        remoteRing: PcmShortRingBuffer,
        micRing: PcmShortRingBuffer,
        bitRate: Int
    ) {
        var codec: MediaCodec? = null
        var outStream: DataOutputStream? = null
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, OUT_CHANNELS).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAME_SAMPLES * OUT_CHANNELS * 2 * 4)
            }
            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec = encoder
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            val stream = DataOutputStream(BufferedOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(writeEnd), 16 * 1024))
            outStream = stream

            // 1. Write 4-byte scrcpy codec FourCC header ("aac" -> 0x00616163)
            stream.writeInt(ScrcpyAudioCodec.AAC.codecFourCC)
            stream.flush()

            val remoteFrame = ShortArray(FRAME_SAMPLES * OUT_CHANNELS)
            val micFrame = ShortArray(FRAME_SAMPLES)
            val mixedBytes = ByteArray(FRAME_SAMPLES * OUT_CHANNELS * 2)
            val mixedBuf = ByteBuffer.wrap(mixedBytes).order(ByteOrder.LITTLE_ENDIAN)
            val bufferInfo = MediaCodec.BufferInfo()

            var frameIndex = 0L
            var nextTickNs = System.nanoTime()

            while (running.get()) {
                nextTickNs += FRAME_DURATION_NS
                val waitNs = nextTickNs - System.nanoTime()
                if (waitNs > 1_000_000L) {
                    try {
                        Thread.sleep(waitNs / 1_000_000L, (waitNs % 1_000_000L).toInt())
                    } catch (_: InterruptedException) {
                        break
                    }
                } else if (waitNs < -FRAME_DURATION_NS * 4) {
                    // Resync clock if thread was stalled
                    nextTickNs = System.nanoTime()
                }

                remoteRing.readOrZero(remoteFrame, remoteFrame.size)
                micRing.readOrZero(micFrame, micFrame.size)

                mixedBuf.clear()
                for (i in 0 until FRAME_SAMPLES) {
                    val m = micFrame[i].toInt()
                    val l = softClip(remoteFrame[i * 2].toInt() + m)
                    val r = softClip(remoteFrame[i * 2 + 1].toInt() + m)
                    mixedBuf.putShort(l.toShort())
                    mixedBuf.putShort(r.toShort())
                }

                val inIdx = encoder.dequeueInputBuffer(10_000L)
                if (inIdx >= 0) {
                    val inBuf = encoder.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        inBuf.put(mixedBytes)
                        encoder.queueInputBuffer(inIdx, 0, mixedBytes.size, frameIndex * FRAME_DURATION_US, 0)
                        frameIndex++
                    }
                }

                drainEncoder(encoder, bufferInfo, stream, waitForEos = false)
            }

            // Signal EOS and flush final AAC frames before closing the pipe
            val eosIdx = encoder.dequeueInputBuffer(50_000L)
            if (eosIdx >= 0) {
                encoder.queueInputBuffer(
                    eosIdx,
                    0,
                    0,
                    frameIndex * FRAME_DURATION_US,
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                )
            }
            drainEncoder(encoder, bufferInfo, stream, waitForEos = true)
            stream.flush()
        } catch (e: Exception) {
            if (running.get()) {
                AppLogger.e("VoipMixerEncoder failed: ${e.message}", e)
            } else {
                AppLogger.d("VoipMixerEncoder ended during shutdown: ${e.message}")
            }
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { outStream?.close() }
        }
    }

    private fun drainEncoder(
        encoder: MediaCodec,
        info: MediaCodec.BufferInfo,
        stream: DataOutputStream,
        waitForEos: Boolean
    ) {
        val timeoutUs = if (waitForEos) 20_000L else 0L
        val deadlineNs = System.nanoTime() + 1_000_000_000L
        while (true) {
            val outIdx = encoder.dequeueOutputBuffer(info, timeoutUs)
            when {
                outIdx >= 0 -> {
                    val outBuf = encoder.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val payload = ByteArray(info.size)
                        outBuf.get(payload)

                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val ptsAndFlags = if (isConfig) {
                            PACKET_FLAG_CONFIG
                        } else {
                            info.presentationTimeUs and PTS_MASK
                        }
                        stream.writeLong(ptsAndFlags)
                        stream.writeInt(payload.size)
                        stream.write(payload)
                        stream.flush()
                    }
                    encoder.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        return
                    }
                }
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!waitForEos || System.nanoTime() > deadlineNs) return
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    AppLogger.d("VoipMixerEncoder output format: ${encoder.outputFormat}")
                }
            }
        }
    }

    /**
     * Soft limiter so summing full-scale remote + local speech avoids harsh digital clipping.
     */
    private fun softClip(sample: Int): Int {
        if (sample in -30000..30000) return sample
        val sign = if (sample < 0) -1 else 1
        val excess = kotlin.math.abs(sample) - 30000
        // Smooth asymptotic knee from 30000 -> 32767
        val compressed = 30000 + (2767.0 * excess / (excess + 6000.0)).toInt()
        return (sign * compressed).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
    }
}
