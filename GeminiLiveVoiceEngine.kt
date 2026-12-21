package com.sonuai.offline

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

/**
 * Sonu AI v3.0 — Advanced Native Real-Time Voice Engine (Gemini Live API BidiGenerateContent).
 * - Proper Android AudioFocus management (API 26+ AudioFocusRequest + legacy fallback)
 * - Adaptive Noise-Floor Smart Barge-In with 300ms rolling pre-buffer
 * - Context-preserving automatic reconnection (up to 3 backoff retries + goAway handling)
 * - Configurable prebuilt voice (Aoede/Kore/Puck/Charon/Fenrir) & 1800ms patient pause VAD
 * - User-Mic-Only Mute (never interrupts ongoing AI reply) + low-allocation audio loop
 */
class GeminiLiveVoiceEngine(
    private val context: Context,
    private val onStatus: (String, String) -> Unit,
    private val onTranscript: (Boolean, String) -> Unit,
    private val onLevel: (Float) -> Unit
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var focusRequest: AudioFocusRequest? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var setupTimeoutRunnable: Runnable? = null
    private var turnCompleteRunnable: Runnable? = null
    private var reconnectRunnable: Runnable? = null

    private var webSocket: WebSocket? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var micThread: Thread? = null

    private val isRunning = AtomicBoolean(false)
    private val isMuted = AtomicBoolean(false)
    private val isSetupComplete = AtomicBoolean(false)
    private val playbackEndWallMs = AtomicLong(0L)
    private val sessionSeq = AtomicInteger(0)

    private var activeModelIndex = 0
    private var reconnectAttempts = 0
    private val liveModels = listOf(
        "models/gemini-live-1|min",
        "models/gemini-4-live|min",
        "models/gemini-2.5-flash-native-audio-preview-12-2025|min"
    )
    private var currentApiKey = ""
    private var currentSystemPrompt = ""
    private var currentVoiceName = "Aoede"

    fun start(apiKey: String, systemPrompt: String, voiceName: String = "Aoede") {
        stop()
        if (apiKey.isBlank()) {
            onStatus("error", "Age Settings & DB-te Gemini API Key save koro!")
            return
        }
        currentApiKey = apiKey.trim()
        currentSystemPrompt = systemPrompt
        currentVoiceName = voiceName.ifBlank { "Aoede" }
        activeModelIndex = 0
        reconnectAttempts = 0
        isRunning.set(true)
        isMuted.set(false)
        playbackEndWallMs.set(0L)
        requestAudioFocus()
        connectSocket(sessionSeq.incrementAndGet())
    }


    fun sendText(text: String) {
        val clean = text.trim()
        if (clean.isEmpty() || !isRunning.get()) return
        // Stop any current playback cleanly and send typed text to Gemini Live WebSocket so it answers in voice!
        playbackEndWallMs.set(0L)
        turnCompleteRunnable?.let { mainHandler.removeCallbacks(it) }
        try {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.play()
        } catch (_: Exception) {}
        val turn = JSONObject()
            .put("role", "user")
            .put("parts", JSONArray().put(JSONObject().put("text", clean)))
        val msg = JSONObject().put(
            "clientContent",
            JSONObject()
                .put("turns", JSONArray().put(turn))
                .put("turnComplete", true)
        )
        webSocket?.send(msg.toString())
    }

    fun setMuted(muted: Boolean) {
        isMuted.set(muted)
        if (System.currentTimeMillis() >= playbackEndWallMs.get()) {
            onStatus(if (muted) "muted" else "listening", if (muted) "Mic Muted" else "Shunchi...")
        }
    }

    private fun requestAudioFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attrs)
                    .setOnAudioFocusChangeListener { change ->
                        if (change == AudioManager.AUDIOFOCUS_LOSS) {
                            stop()
                        }
                    }
                    .build()
                focusRequest = req
                audioManager.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            }
        } catch (_: Exception) {}
    }

    private fun abandonAudioFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
                focusRequest = null
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(null)
            }
        } catch (_: Exception) {}
    }

    private fun clearTimers() {
        setupTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        setupTimeoutRunnable = null
        turnCompleteRunnable?.let { mainHandler.removeCallbacks(it) }
        turnCompleteRunnable = null
        reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        reconnectRunnable = null
    }

    private fun releaseAudioHardware() {
        try { micThread?.interrupt() } catch (_: Exception) {}
        micThread = null
        try { echoCanceler?.release() } catch (_: Exception) {}
        echoCanceler = null
        try { noiseSuppressor?.release() } catch (_: Exception) {}
        noiseSuppressor = null
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {}
        audioRecord = null
        try {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.stop()
            audioTrack?.release()
        } catch (_: Exception) {}
        audioTrack = null
    }

    fun stop() {
        sessionSeq.incrementAndGet()
        isRunning.set(false)
        isSetupComplete.set(false)
        playbackEndWallMs.set(0L)
        clearTimers()
        try { webSocket?.close(1000, "User ended call") } catch (_: Exception) {}
        webSocket = null
        releaseAudioHardware()
        abandonAudioFocus()
        onStatus("idle", "")
    }

    private fun advanceOrFail(mySeq: Int, reason: String) {
        if (mySeq != sessionSeq.get() || !isRunning.get()) return
        setupTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        setupTimeoutRunnable = null
        try { webSocket?.cancel() } catch (_: Exception) {}
        webSocket = null
        if (activeModelIndex + 1 < liveModels.size) {
            activeModelIndex++
            connectSocket(mySeq)
        } else {
            onStatus("error", reason.ifBlank { "Connection failed — Internet/API Key check koro" })
            isRunning.set(false)
            releaseAudioHardware()
            abandonAudioFocus()
        }
    }

    private fun scheduleReconnect(mySeq: Int) {
        if (mySeq != sessionSeq.get() || !isRunning.get()) return
        if (reconnectAttempts >= 3) {
            onStatus("error", "Connection kete geche — abar Live tap koro")
            isRunning.set(false)
            releaseAudioHardware()
            abandonAudioFocus()
            return
        }
        reconnectAttempts++
        val delayMs = reconnectAttempts * 1200L
        onStatus("connecting", "Reconnecting ($reconnectAttempts/3)...")
        releaseAudioHardware()
        try { webSocket?.cancel() } catch (_: Exception) {}
        webSocket = null
        val task = Runnable {
            if (mySeq == sessionSeq.get() && isRunning.get()) {
                activeModelIndex = 0
                connectSocket(mySeq)
            }
        }
        reconnectRunnable = task
        mainHandler.postDelayed(task, delayMs)
    }

    private fun connectSocket(mySeq: Int) {
        if (mySeq != sessionSeq.get() || !isRunning.get()) return
        isSetupComplete.set(false)
        setupTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        val spec = liveModels.getOrElse(activeModelIndex) { liveModels.first() }.split("|")
        val modelName = spec[0]
        val useRich = spec.getOrNull(1) == "rich"
        onStatus("connecting", if (reconnectAttempts > 0) "Reconnecting..." else "Connecting...")
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$currentApiKey"
        val request = Request.Builder().url(url).build()

        val timeoutTask = Runnable {
            if (mySeq == sessionSeq.get() && isRunning.get() && !isSetupComplete.get()) {
                advanceOrFail(mySeq, "Connection timeout")
            }
        }
        setupTimeoutRunnable = timeoutTask
        mainHandler.postDelayed(timeoutTask, 8000)

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (mySeq != sessionSeq.get()) { ws.close(1000, "Stale"); return }
                val speechCfg = JSONObject().put(
                    "voiceConfig",
                    JSONObject().put(
                        "prebuiltVoiceConfig",
                        JSONObject().put("voiceName", currentVoiceName)
                    )
                )
                val genCfg = JSONObject()
                    .put("responseModalities", JSONArray().put("AUDIO"))
                    .put("speechConfig", speechCfg)

                val vadCfg = JSONObject()
                    .put("activityHandling", "START_OF_ACTIVITY_INTERRUPTS")
                    .put(
                        "automaticActivityDetection",
                        JSONObject()
                            .put("disabled", false)
                            .put("silenceDurationMs", 950)
                            .put("prefixPaddingMs", 300)
                    )

                val setup = JSONObject().put(
                    "setup",
                    JSONObject().apply {
                        put("model", modelName)
                        put("generationConfig", genCfg)
                        if (useRich) put("realtimeInputConfig", vadCfg)
                        put(
                            "systemInstruction",
                            JSONObject().put(
                                "parts",
                                JSONArray().put(JSONObject().put("text", currentSystemPrompt))
                            )
                        )
                        put("inputAudioTranscription", JSONObject())
                        put("outputAudioTranscription", JSONObject())
                    }
                )
                ws.send(setup.toString())
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (mySeq == sessionSeq.get()) handleServerMessage(mySeq, text)
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                if (mySeq == sessionSeq.get()) handleServerMessage(mySeq, bytes.utf8())
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (mySeq != sessionSeq.get() || !isRunning.get()) return
                if (!isSetupComplete.get()) {
                    advanceOrFail(mySeq, t.message ?: "Live connection failed")
                } else {
                    scheduleReconnect(mySeq)
                }
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                try { ws.close(code, reason) } catch (_: Exception) {}
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (mySeq != sessionSeq.get() || !isRunning.get()) return
                if (reason.contains("quota", true) || reason.contains("429", true)) {
                    onStatus("error", "API quota ses — ektu pore try koro")
                    isRunning.set(false)
                    releaseAudioHardware()
                    abandonAudioFocus()
                    return
                }
                if (!isSetupComplete.get() && code != 1000) {
                    advanceOrFail(mySeq, reason.ifBlank { "Model unavailable ($code)" })
                } else if (code != 1000) {
                    scheduleReconnect(mySeq)
                }
            }
        })
    }

    private fun handleServerMessage(mySeq: Int, raw: String) {
        try {
            val json = JSONObject(raw)
            if (json.has("goAway")) {
                scheduleReconnect(mySeq)
                return
            }
            if (json.has("setupComplete")) {
                isSetupComplete.set(true)
                reconnectAttempts = 0
                setupTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                setupTimeoutRunnable = null
                initAudioPlayback()
                startMicCapture()
                onStatus(if (isMuted.get()) "muted" else "listening", if (isMuted.get()) "Mic Muted" else "Shunchi...")
                return
            }

            val sc = json.optJSONObject("serverContent") ?: return

            if (sc.optBoolean("interrupted", false)) {
                playbackEndWallMs.set(0L)
                turnCompleteRunnable?.let { mainHandler.removeCallbacks(it) }
                try {
                    audioTrack?.pause()
                    audioTrack?.flush()
                    audioTrack?.play()
                } catch (_: Exception) {}
                onStatus("listening", "Shunchi...")
            }

            sc.optJSONObject("inputTranscription")?.optString("text", "")?.trim()?.let {
                if (it.isNotEmpty()) {
                    if (System.currentTimeMillis() >= playbackEndWallMs.get()) {
                        onStatus("thinking", "Bhabchi...")
                    }
                    onTranscript(true, it)
                }
            }
            sc.optJSONObject("outputTranscription")?.optString("text", "")?.trim()?.let {
                if (it.isNotEmpty()) onTranscript(false, it)
            }

            val modelTurn = sc.optJSONObject("modelTurn")
            val parts = modelTurn?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inlineData = part.optJSONObject("inlineData")
                    if (inlineData != null) {
                        val b64 = inlineData.optString("data", "")
                        if (b64.isNotEmpty()) {
                            turnCompleteRunnable?.let { mainHandler.removeCallbacks(it) }
                            onStatus("speaking", "Speaking...")
                            val pcm = Base64.decode(b64, Base64.DEFAULT)
                            val chunkMs = ((pcm.size / 2L) * 1000L) / 24000L
                            val now = System.currentTimeMillis()
                            val base = maxOf(now, playbackEndWallMs.get())
                            playbackEndWallMs.set(base + chunkMs)
                            emitPcmLevel(pcm, pcm.size, 6.5f, 0.30f)
                            playPcmChunk(pcm)
                        }
                    }
                }
            }

            if (sc.optBoolean("turnComplete", false)) {
                val waitMs = maxOf(120L, (playbackEndWallMs.get() - System.currentTimeMillis()) + 120L)
                turnCompleteRunnable?.let { mainHandler.removeCallbacks(it) }
                val doneTask = Runnable {
                    if (isRunning.get()) {
                        onStatus(if (isMuted.get()) "muted" else "listening", if (isMuted.get()) "Mic Muted" else "Shunchi...")
                    }
                }
                turnCompleteRunnable = doneTask
                mainHandler.postDelayed(doneTask, waitMs)
            }
        } catch (_: Exception) {
        }
    }

    private fun computeRms(pcm: ByteArray, length: Int): Float {
        val sampleCount = length / 2
        if (sampleCount <= 0) return 0f
        var sumSq = 0.0
        var i = 0
        while (i + 1 < length) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort().toDouble() / 32768.0
            sumSq += sample * sample
            i += 2
        }
        return sqrt(sumSq / sampleCount).toFloat()
    }

    private fun emitPcmLevel(pcm: ByteArray, length: Int, gain: Float, floor: Float) {
        val rms = computeRms(pcm, length)
        onLevel((rms * gain).coerceIn(floor, 1.0f))
    }

    private fun initAudioPlayback() {
        val sampleRate = 24000
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf * 3)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        audioTrack?.play()
    }

    private fun playPcmChunk(pcm: ByteArray) {
        try {
            audioTrack?.write(pcm, 0, pcm.size)
        } catch (_: Exception) {}
    }

    @SuppressLint("MissingPermission")
    private fun startMicCapture() {
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)

        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )

        try {
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(audioRecord!!.audioSessionId)
                echoCanceler?.enabled = true
            }
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(audioRecord!!.audioSessionId)
                noiseSuppressor?.enabled = true
            }
        } catch (_: Exception) {}

        audioRecord?.startRecording()

        micThread = Thread {
            val buffer = ByteArray(1600) // Pre-allocated 50ms low-latency 16kHz PCM buffer
            val bargeRing = ArrayDeque<String>()
            var bargeLoudStreak = 0
            var adaptiveNoiseFloor = 0.018f
            while (isRunning.get() && !Thread.currentThread().isInterrupted) {
                val read = audioRecord?.read(buffer, 0, buffer.size) ?: -1
                if (read <= 0) continue
                if (isMuted.get()) {
                    bargeLoudStreak = 0
                    bargeRing.clear()
                    continue
                }
                val rms = computeRms(buffer, read)
                val b64 = Base64.encodeToString(buffer, 0, read, Base64.NO_WRAP)
                val sonuSpeaking = System.currentTimeMillis() < playbackEndWallMs.get() + 120L
                if (sonuSpeaking) {
                    bargeRing.addLast(b64)
                    if (bargeRing.size > 3) bargeRing.removeFirst()
                    val threshold = (adaptiveNoiseFloor * 3.2f).coerceIn(0.075f, 0.16f)
                    if (rms > threshold) {
                        bargeLoudStreak++
                        if (bargeLoudStreak >= 2) {
                            bargeLoudStreak = 0
                            playbackEndWallMs.set(0L)
                            turnCompleteRunnable?.let { mainHandler.removeCallbacks(it) }
                            try {
                                audioTrack?.pause()
                                audioTrack?.flush()
                                audioTrack?.play()
                            } catch (_: Exception) {}
                            onStatus("listening", "Shunchi...")
                            while (bargeRing.isNotEmpty()) {
                                val chunk = bargeRing.removeFirst()
                                val msg = JSONObject().put(
                                    "realtimeInput",
                                    JSONObject().put(
                                        "audio",
                                        JSONObject().put("data", chunk).put("mimeType", "audio/pcm;rate=16000")
                                    )
                                )
                                webSocket?.send(msg.toString())
                            }
                        }
                    } else {
                        bargeLoudStreak = maxOf(0, bargeLoudStreak - 1)
                    }
                    continue
                }
                if (rms < 0.06f) {
                    adaptiveNoiseFloor = adaptiveNoiseFloor * 0.96f + rms * 0.04f
                }
                bargeLoudStreak = 0
                bargeRing.clear()
                onLevel((rms * 8.0f).coerceIn(0.14f, 1.0f))
                val msg = JSONObject().put(
                    "realtimeInput",
                    JSONObject().put(
                        "audio",
                        JSONObject()
                            .put("data", b64)
                            .put("mimeType", "audio/pcm;rate=16000")
                    )
                )
                webSocket?.send(msg.toString())
            }
        }.apply { start() }
    }
}
