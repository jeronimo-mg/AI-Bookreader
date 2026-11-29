package com.example.epubstoryteller.network

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class WeightedMusicPrompt(
    val text: String,
    val weight: Double = 1.0
)

class LyriaMusicClient(
    private val onStatusChanged: (String) -> Unit,
    private val onNonFatalError: (String) -> Unit
) {
    companion object {
        private const val MODEL_NAME = "models/lyria-realtime-exp"
        private const val SAMPLE_RATE_HZ = 48_000
        private const val MAX_RECONNECT_ATTEMPTS = 2
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private var webSocket: WebSocket? = null
    private var audioTrack: AudioTrack? = null
    private var audioConsumerJob: Job? = null
    private var reconnectJob: Job? = null

    private val isSetupComplete = AtomicBoolean(false)
    private val shouldBePlaying = AtomicBoolean(false)
    private val reconnectAttempts = AtomicInteger(0)

    @Volatile
    private var currentApiKey: String = ""

    @Volatile
    private var currentVolume: Float = 0.22f

    @Volatile
    private var pendingPrompts: List<WeightedMusicPrompt> = emptyList()

    @Volatile
    private var pendingDensity: Float = 0.5f

    @Volatile
    private var pendingBrightness: Float = 0.5f

    private var audioChannel = Channel<ByteArray>(
        capacity = 96,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    init {
        startAudioConsumerLoop()
    }

    private fun startAudioConsumerLoop() {
        audioConsumerJob?.cancel()
        val channelRef = audioChannel
        audioConsumerJob = scope.launch {
            for (pcmChunk in channelRef) {
                if (!shouldBePlaying.get()) continue
                runCatching {
                    val track = ensureAudioTrack()
                    if (track.playState != AudioTrack.PLAYSTATE_PLAYING && shouldBePlaying.get()) {
                        track.play()
                    }
                    var offset = 0
                    while (offset < pcmChunk.size && shouldBePlaying.get()) {
                        val written = track.write(
                            pcmChunk,
                            offset,
                            pcmChunk.size - offset,
                            AudioTrack.WRITE_BLOCKING
                        )
                        if (written <= 0) break
                        offset += written
                    }
                }
            }
        }
    }

    private fun resetAudioQueue() {
        val old = audioChannel
        audioChannel = Channel(
            capacity = 96,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )
        old.cancel()
        startAudioConsumerLoop()
    }

    private fun ensureAudioTrack(): AudioTrack {
        val existing = audioTrack
        if (existing != null && existing.state == AudioTrack.STATE_INITIALIZED) {
            return existing
        }

        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(SAMPLE_RATE_HZ * 4)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE_HZ)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        track.setVolume(currentVolume)
        if (shouldBePlaying.get()) {
            track.play()
        }
        audioTrack = track
        return track
    }

    fun setVolume(volume: Float) {
        currentVolume = volume.coerceIn(0f, 1f)
        runCatching {
            audioTrack?.setVolume(currentVolume)
        }
    }

    fun startOrSteer(
        apiKey: String,
        prompts: List<WeightedMusicPrompt>,
        density: Float = 0.5f,
        brightness: Float = 0.5f
    ) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isBlank()) {
            onNonFatalError("Chave Gemini ausente para trilha sonora.")
            return
        }
        if (prompts.isEmpty()) return

        reconnectJob?.cancel()
        shouldBePlaying.set(true)
        pendingPrompts = prompts
        pendingDensity = density.coerceIn(0f, 1f)
        pendingBrightness = brightness.coerceIn(0f, 1f)

        runCatching {
            val track = ensureAudioTrack()
            track.setVolume(currentVolume)
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                track.play()
            }
        }

        val keyChanged = cleanKey != currentApiKey
        if (webSocket == null || !isSetupComplete.get() || keyChanged) {
            currentApiKey = cleanKey
            openNewWebSocketSession()
        } else {
            sendSteeringAndPlay()
        }
    }

    fun pause() {
        shouldBePlaying.set(false)
        reconnectJob?.cancel()
        if (isSetupComplete.get()) {
            sendPlaybackControl("PAUSE")
        }
        resetAudioQueue()
        runCatching {
            audioTrack?.let { track ->
                if (track.state == AudioTrack.STATE_INITIALIZED) {
                    track.pause()
                    track.flush()
                }
            }
        }
    }

    fun release() {
        shouldBePlaying.set(false)
        reconnectJob?.cancel()
        if (isSetupComplete.get()) {
            sendPlaybackControl("STOP")
        }
        val oldSocket = webSocket
        webSocket = null
        oldSocket?.close(1000, "Release")
        oldSocket?.cancel()

        resetAudioQueue()
        runCatching {
            audioTrack?.let { track ->
                if (track.state == AudioTrack.STATE_INITIALIZED) {
                    track.pause()
                    track.flush()
                }
                track.release()
            }
        }
        audioTrack = null
        scope.cancel()
    }

    private fun openNewWebSocketSession() {
        val oldSocket = webSocket
        webSocket = null
        oldSocket?.cancel()

        isSetupComplete.set(false)
        onStatusChanged("Conectando ao Lyria RealTime...")

        val wsUrl =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateMusic?key=$currentApiKey"
        val request = Request.Builder().url(wsUrl).build()

        val newSocket = okHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (ws !== webSocket) return
                onStatusChanged("Configurando trilha Lyria...")
                val setupMsg = JSONObject().apply {
                    put("setup", JSONObject().apply {
                        put("model", MODEL_NAME)
                    })
                }
                ws.send(setupMsg.toString())
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (ws !== webSocket) return
                handleServerMessage(text)
            }

            override fun onMessage(ws: WebSocket, bytes: okio.ByteString) {
                if (ws !== webSocket) return
                handleServerMessage(bytes.utf8())
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (ws !== webSocket) return
                isSetupComplete.set(false)
                val codeInfo = response?.code?.let { " (HTTP $it)" } ?: ""
                handleUnexpectedDisconnect((t.localizedMessage ?: "Falha na conexão") + codeInfo)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (ws !== webSocket) return
                isSetupComplete.set(false)
                if (shouldBePlaying.get() && code != 1000) {
                    handleUnexpectedDisconnect("Sessão encerrada ($code)")
                }
            }
        })
        webSocket = newSocket
    }

    private fun handleUnexpectedDisconnect(reason: String) {
        if (!shouldBePlaying.get()) {
            onStatusChanged("Trilha pausada")
            return
        }

        val attempt = reconnectAttempts.incrementAndGet()
        if (attempt <= MAX_RECONNECT_ATTEMPTS) {
            onStatusChanged("Reconectando trilha ($attempt/$MAX_RECONNECT_ATTEMPTS)...")
            reconnectJob?.cancel()
            reconnectJob = scope.launch {
                delay(1500L * attempt)
                if (shouldBePlaying.get() && currentApiKey.isNotBlank()) {
                    openNewWebSocketSession()
                }
            }
        } else {
            reconnectAttempts.set(0)
            shouldBePlaying.set(false)
            onNonFatalError("Lyria indisponível agora: $reason")
        }
    }

    private fun handleServerMessage(rawJson: String) {
        runCatching {
            val root = JSONObject(rawJson)

            if (root.has("setupComplete")) {
                isSetupComplete.set(true)
                reconnectAttempts.set(0)
                if (shouldBePlaying.get()) {
                    sendSteeringAndPlay()
                }
                return
            }

            val serverContent = root.optJSONObject("serverContent") ?: return
            val audioChunks = serverContent.optJSONArray("audioChunks") ?: return

            if (!shouldBePlaying.get()) return

            for (i in 0 until audioChunks.length()) {
                val chunkObj = audioChunks.optJSONObject(i) ?: continue
                val base64Data = chunkObj.optString("data")
                if (base64Data.isNotEmpty()) {
                    val pcmBytes = Base64.decode(base64Data, Base64.DEFAULT)
                    if (pcmBytes.isNotEmpty()) {
                        audioChannel.trySend(pcmBytes)
                    }
                }
            }
        }
    }

    private fun sendSteeringAndPlay() {
        val ws = webSocket ?: return
        if (!isSetupComplete.get()) return

        val prompts = pendingPrompts
        if (prompts.isNotEmpty()) {
            val promptsArray = JSONArray()
            prompts.forEach { p ->
                promptsArray.put(JSONObject().apply {
                    put("text", p.text)
                    put("weight", p.weight)
                })
            }
            val clientContentMsg = JSONObject().apply {
                put("clientContent", JSONObject().apply {
                    put("weightedPrompts", promptsArray)
                })
            }
            ws.send(clientContentMsg.toString())
        }

        // Não definimos bpm/scale para permitir transições suaves sem reset_context
        val configMsg = JSONObject().apply {
            put("musicGenerationConfig", JSONObject().apply {
                put("guidance", 4.0)
                put("density", pendingDensity.toDouble())
                put("brightness", pendingBrightness.toDouble())
                put("temperature", 1.1)
                put("topK", 40)
            })
        }
        ws.send(configMsg.toString())

        if (shouldBePlaying.get()) {
            sendPlaybackControl("PLAY")
            onStatusChanged("🎵 Tocando trilha via Lyria RealTime")
        }
    }

    private fun sendPlaybackControl(control: String) {
        val ws = webSocket ?: return
        val msg = JSONObject().put("playbackControl", control).toString()
        ws.send(msg)
    }
}
