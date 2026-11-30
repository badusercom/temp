package com.bridgetalk.app

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class TranscriptLine(
    val id: String,
    val channel: String,
    val original: String,
    val translated: String
)

fun normalizeWsUrl(rawInput: String): String {
    val trimmed = rawInput.trim()
    if (trimmed.isEmpty()) return BuildConfig.WS_TRANSLATE_URL
    return try {
        val withScheme = if (
            trimmed.startsWith("http://") ||
            trimmed.startsWith("https://") ||
            trimmed.startsWith("ws://") ||
            trimmed.startsWith("wss://")
        ) {
            trimmed
        } else {
            "https://$trimmed"
        }
        val uri = java.net.URI(withScheme)
        val wsScheme = if (uri.scheme == "http" || uri.scheme == "ws") "ws" else "wss"
        val hostPart = uri.rawAuthority ?: return BuildConfig.WS_TRANSLATE_URL
        "$wsScheme://$hostPart/ws/translate"
    } catch (_: Exception) {
        BuildConfig.WS_TRANSLATE_URL
    }
}

private fun wsUrlToHealthHttpUrl(wsUrl: String): String {
    return try {
        val uri = java.net.URI(wsUrl)
        val httpScheme = if (uri.scheme == "ws" || uri.scheme == "http") "http" else "https"
        "$httpScheme://${uri.rawAuthority}/api/health"
    } catch (_: Exception) {
        ""
    }
}

class AudioBridgeManager(
    context: Context,
    private val onStatus: (String, String) -> Unit,
    private val onTranscript: (TranscriptLine) -> Unit,
    private val onError: (String) -> Unit,
    private val onRunningChange: (Boolean) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val healthClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var preflightJob: Job? = null
    private var partnerToRuJob: Job? = null
    private var ruToPartnerJob: Job? = null
    private var wsPartnerToRu: WebSocket? = null
    private var wsRuToPartner: WebSocket? = null
    @Volatile
    private var currentWsUrl: String = BuildConfig.WS_TRANSLATE_URL
    @Volatile
    private var running = false

    private fun postStatus(channel: String, status: String) {
        mainHandler.post { onStatus(channel, status) }
    }

    private fun postTranscript(line: TranscriptLine) {
        mainHandler.post { onTranscript(line) }
    }

    private fun postError(message: String) {
        mainHandler.post { onError(message) }
    }

    private fun postRunning(isRunning: Boolean) {
        mainHandler.post { onRunningChange(isRunning) }
    }

    fun start(partnerLanguageCode: String, serverUrl: String) {
        if (running) return
        running = true
        currentWsUrl = normalizeWsUrl(serverUrl)
        postRunning(true)
        postStatus("partner_to_ru", "Подключение")
        postStatus("ru_to_partner", "Подключение")

        preflightJob?.cancel()
        preflightJob = scope.launch {
            val healthError = checkServerHealth(currentWsUrl)
            if (healthError != null) {
                stop()
                postError(healthError)
                return@launch
            }
            if (!running) return@launch
            startAudioChannels(partnerLanguageCode)
        }
    }

    private fun checkServerHealth(wsUrl: String): String? {
        val healthUrl = wsUrlToHealthHttpUrl(wsUrl)
        if (healthUrl.isEmpty()) {
            return "Некорректный адрес сервера. Проверьте URL в разделе «Настройки»."
        }
        return try {
            val req = Request.Builder().url(healthUrl).get().build()
            healthClient.newCall(req).execute().use { resp ->
                when (resp.code) {
                    in 300..399, 401, 403 -> {
                        "Сервер требует авторизацию Google (код ${resp.code}). Опубликуйте приложение в AI Studio (Share / Deploy) и укажите публичный URL в Настройках, либо откройте веб-версию в Chrome."
                    }
                    200 -> {
                        val bodyStr = resp.body?.string().orEmpty()
                        val json = JSONObject(bodyStr)
                        if (!json.optBoolean("apiKeyConfigured", false)) {
                            "На сервере не настроен ключ GEMINI_API_KEY."
                        } else {
                            null
                        }
                    }
                    else -> "Сервер вернул ошибку HTTP ${resp.code}."
                }
            }
        } catch (e: Exception) {
            "Не удалось подключиться к серверу: ${e.localizedMessage ?: "проверьте интернет"}"
        }
    }

    private fun startAudioChannels(partnerLanguageCode: String) {
        try {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            @Suppress("DEPRECATION")
            audioManager.startBluetoothSco()
            @Suppress("DEPRECATION")
            audioManager.isBluetoothScoOn = true
        } catch (_: Exception) {
            // Continue with default routing if SCO is unavailable
        }

        val inputDevices = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        val outputDevices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)

        val phoneMic = inputDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        val headsetMic = inputDevices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                (Build.VERSION.SDK_INT >= 31 && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
        }

        val headphoneOut = outputDevices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                (Build.VERSION.SDK_INT >= 31 && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
        }
        val phoneSpeakerOut = outputDevices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        }

        // Channel 1: Smartphone Mic -> Russian -> Bluetooth Headphones
        partnerToRuJob = startChannel(
            channel = "partner_to_ru",
            targetLang = "ru",
            preferredInput = phoneMic,
            preferredOutput = headphoneOut,
            assignSocket = { wsPartnerToRu = it }
        )

        // Channel 2: Headset Mic (Russian) -> Partner Language -> Smartphone Speaker
        ruToPartnerJob = startChannel(
            channel = "ru_to_partner",
            targetLang = partnerLanguageCode,
            preferredInput = headsetMic ?: phoneMic,
            preferredOutput = phoneSpeakerOut,
            assignSocket = { wsRuToPartner = it }
        )
    }

    fun switchPartnerLanguage(partnerLanguageCode: String) {
        if (!running) return
        wsRuToPartner?.close(1000, "language_change")
        ruToPartnerJob?.cancel()

        val inputDevices = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        val outputDevices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val headsetMic = inputDevices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                (Build.VERSION.SDK_INT >= 31 && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
        }
        val phoneMic = inputDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        val phoneSpeakerOut = outputDevices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        }

        ruToPartnerJob = startChannel(
            channel = "ru_to_partner",
            targetLang = partnerLanguageCode,
            preferredInput = headsetMic ?: phoneMic,
            preferredOutput = phoneSpeakerOut,
            assignSocket = { wsRuToPartner = it }
        )
    }

    @SuppressLint("MissingPermission")
    private fun startChannel(
        channel: String,
        targetLang: String,
        preferredInput: AudioDeviceInfo?,
        preferredOutput: AudioDeviceInfo?,
        assignSocket: (WebSocket) -> Unit
    ): Job {
        return scope.launch {
            val outMinBuf = AudioTrack.getMinBufferSize(
                24000,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4096)

            val audioTrack = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(24000)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(outMinBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            if (preferredOutput != null) {
                audioTrack.setPreferredDevice(preferredOutput)
            }
            audioTrack.play()

            val playbackQueue = Channel<ByteArray>(Channel.UNLIMITED)
            val playbackJob = launch {
                for (pcm in playbackQueue) {
                    if (!isActive || !running) break
                    try {
                        audioTrack.write(pcm, 0, pcm.size)
                    } catch (_: Exception) {
                        break
                    }
                }
            }

            val inMinBuf = AudioRecord.getMinBufferSize(
                16000,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4096)

            val audioRecord = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(16000)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(inMinBuf * 2)
                .build()

            if (preferredInput != null) {
                audioRecord.setPreferredDevice(preferredInput)
            }

            var currentSrc = ""
            var currentOut = ""
            var turnId = "${channel}_${System.currentTimeMillis()}"

            val request = Request.Builder().url(currentWsUrl).build()
            val ws = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val startMsg = JSONObject()
                        .put("type", "start")
                        .put("channel", channel)
                        .put("targetLanguageCode", targetLang)
                    webSocket.send(startMsg.toString())
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val msg = JSONObject(text)
                    when (msg.optString("type")) {
                        "ready" -> postStatus(channel, "Слушает")
                        "audio" -> {
                            postStatus(channel, "Перевод")
                            val data = msg.optString("data")
                            if (data.isNotEmpty()) {
                                val pcm = Base64.decode(data, Base64.DEFAULT)
                                playbackQueue.trySend(pcm)
                            }
                        }
                        "inputTranscript" -> {
                            currentSrc += msg.optString("text")
                        }
                        "outputTranscript" -> {
                            currentOut += msg.optString("text")
                            postTranscript(TranscriptLine(turnId, channel, currentSrc, currentOut))
                        }
                        "interrupted" -> {
                            while (playbackQueue.tryReceive().isSuccess) {
                                // drain queued audio
                            }
                            try {
                                audioTrack.pause()
                                audioTrack.flush()
                                audioTrack.play()
                            } catch (_: Exception) {
                            }
                            postStatus(channel, "Слушает")
                        }
                        "turnComplete" -> {
                            if (currentOut.isNotBlank() || currentSrc.isNotBlank()) {
                                postTranscript(TranscriptLine(turnId, channel, currentSrc, currentOut))
                            }
                            currentSrc = ""
                            currentOut = ""
                            turnId = "${channel}_${System.currentTimeMillis()}"
                            postStatus(channel, "Слушает")
                        }
                        "error" -> {
                            val errMsg = msg.optString("message", "Ошибка перевода")
                            stop()
                            postError(errMsg)
                        }
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (!running) return
                    val code = response?.code
                    val raw = t.message.orEmpty()
                    val friendly = if (code == 302 || code == 401 || code == 403 || raw.contains("Sec-WebSocket-Accept")) {
                        "Сервер отклонил WebSocket-подключение (требуется публичный URL без входа Google). Укажите публичный адрес в Настройках или используйте Chrome."
                    } else {
                        "Ошибка соединения: ${t.localizedMessage ?: "повторите попытку"}"
                    }
                    stop()
                    postError(friendly)
                }
            })
            assignSocket(ws)

            try {
                audioRecord.startRecording()
                val readBuf = ByteArray(2048)
                while (isActive && running) {
                    val read = audioRecord.read(readBuf, 0, readBuf.size)
                    if (read > 0) {
                        val b64 = Base64.encodeToString(readBuf, 0, read, Base64.NO_WRAP)
                        val payload = JSONObject().put("type", "audio").put("data", b64)
                        ws.send(payload.toString())
                    }
                }
            } catch (e: Exception) {
                if (running) {
                    postError("Ошибка записи звука: ${e.localizedMessage ?: "проверьте микрофон"}")
                }
            } finally {
                playbackQueue.close()
                playbackJob.cancel()
                try {
                    if (audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        audioRecord.stop()
                    }
                } catch (_: Exception) {
                }
                try {
                    audioRecord.release()
                } catch (_: Exception) {
                }
                try {
                    audioTrack.stop()
                } catch (_: Exception) {
                }
                try {
                    audioTrack.release()
                } catch (_: Exception) {
                }
                try {
                    ws.close(1000, "stopped")
                } catch (_: Exception) {
                }
            }
        }
    }

    fun stop() {
        running = false
        preflightJob?.cancel()
        partnerToRuJob?.cancel()
        ruToPartnerJob?.cancel()
        wsPartnerToRu?.close(1000, "stop")
        wsRuToPartner?.close(1000, "stop")
        wsPartnerToRu = null
        wsRuToPartner = null
        try {
            @Suppress("DEPRECATION")
            audioManager.stopBluetoothSco()
            @Suppress("DEPRECATION")
            audioManager.isBluetoothScoOn = false
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) {
        }
        postRunning(false)
        postStatus("partner_to_ru", "Ожидание")
        postStatus("ru_to_partner", "Ожидание")
    }

    fun release() {
        stop()
        scope.cancel()
    }
}
