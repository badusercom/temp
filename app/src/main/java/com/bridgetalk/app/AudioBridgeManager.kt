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
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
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
import kotlinx.coroutines.delay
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

data class AudioRoutingPrefs(
    val ruMic: String = "headset",
    val ruOutput: String = "phone",
    val partnerMic: String = "phone",
    val partnerOutput: String = "headset"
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
    private var sharedMicJob: Job? = null
    private var wsPartnerToRu: WebSocket? = null
    private var wsRuToPartner: WebSocket? = null

    @Volatile
    private var currentWsUrl: String = BuildConfig.WS_TRANSLATE_URL
    @Volatile
    private var currentPartnerLang: String = "de"
    @Volatile
    private var currentRouting: AudioRoutingPrefs = AudioRoutingPrefs()
    @Volatile
    private var running = false
    @Volatile
    private var scoActive = false

    // Echo-gating timestamps per physical speaker target
    @Volatile
    private var phoneOutputBusyUntilMs: Long = 0L
    @Volatile
    private var headsetOutputBusyUntilMs: Long = 0L

    // Same-speaker turn lock when both channels share one physical output
    @Volatile
    private var samePhysicalOutput: Boolean = false
    @Volatile
    private var activeOutputOwner: String? = null
    @Volatile
    private var activeOutputOwnerUntilMs: Long = 0L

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

    fun start(
        partnerLanguageCode: String,
        serverUrl: String,
        routingPrefs: AudioRoutingPrefs = AudioRoutingPrefs()
    ) {
        if (running) return
        if (routingPrefs.ruMic == "none" && routingPrefs.partnerMic == "none") {
            postError("Оба микрофона отключены. Выберите хотя бы один микрофон в Настройках.")
            return
        }

        running = true
        currentPartnerLang = partnerLanguageCode
        currentWsUrl = normalizeWsUrl(serverUrl)
        currentRouting = routingPrefs
        phoneOutputBusyUntilMs = 0L
        headsetOutputBusyUntilMs = 0L
        activeOutputOwner = null
        activeOutputOwnerUntilMs = 0L

        postRunning(true)
        postStatus("partner_to_ru", if (routingPrefs.partnerMic == "none") "Отключён" else "Подключение")
        postStatus("ru_to_partner", if (routingPrefs.ruMic == "none") "Отключён" else "Подключение")

        preflightJob?.cancel()
        preflightJob = scope.launch {
            val healthError = checkServerHealth(currentWsUrl)
            if (healthError != null) {
                stop()
                postError(healthError)
                return@launch
            }
            if (!running) return@launch
            startAudioChannels(partnerLanguageCode, routingPrefs)
        }
    }

    fun restart(
        partnerLanguageCode: String,
        serverUrl: String,
        routingPrefs: AudioRoutingPrefs
    ) {
        stop()
        scope.launch {
            delay(180)
            start(partnerLanguageCode, serverUrl, routingPrefs)
        }
    }

    fun switchPartnerLanguage(partnerLanguageCode: String) {
        currentPartnerLang = partnerLanguageCode
        if (!running) return
        restart(partnerLanguageCode, currentWsUrl, currentRouting)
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

    private fun findPhoneMic(): AudioDeviceInfo? {
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        return inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
    }

    private fun findHeadsetMic(): AudioDeviceInfo? {
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        return inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            ?: (if (Build.VERSION.SDK_INT >= 31) {
                inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
            } else {
                null
            })
            ?: inputs.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
    }

    private fun findPhoneSpeakerOut(): AudioDeviceInfo? {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
    }

    private fun findHeadsetOut(preferComm: Boolean): AudioDeviceInfo? {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return if (preferComm) {
            outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                ?: (if (Build.VERSION.SDK_INT >= 31) {
                    outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
                } else {
                    null
                })
                ?: outputs.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET
                }
                ?: outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        } else {
            outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
                ?: (if (Build.VERSION.SDK_INT >= 31) {
                    outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
                } else {
                    null
                })
                ?: outputs.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET
                }
                ?: outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        }
    }

    private suspend fun prepareScoIfNeeded(needsHeadsetMic: Boolean) {
        if (!needsHeadsetMic) {
            scoActive = false
            clearCommunicationRouting()
            return
        }

        try {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            var usedCommApi = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val commDevices = audioManager.availableCommunicationDevices
                val btComm = commDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                } ?: commDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET
                }
                if (btComm != null) {
                    usedCommApi = audioManager.setCommunicationDevice(btComm)
                }
            }
            if (!usedCommApi) {
                @Suppress("DEPRECATION")
                audioManager.startBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = true
            }
            scoActive = true

            // Wait up to 2 seconds for Bluetooth SCO/BLE input device to appear
            for (attempt in 0 until 20) {
                if (!running) return
                if (findHeadsetMic() != null) break
                delay(100)
            }
        } catch (_: Exception) {
            scoActive = false
        }
    }

    private fun clearCommunicationRouting() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            }
        } catch (_: Exception) {
        }
        try {
            @Suppress("DEPRECATION")
            audioManager.stopBluetoothSco()
            @Suppress("DEPRECATION")
            audioManager.isBluetoothScoOn = false
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) {
        }
        scoActive = false
    }

    private suspend fun startAudioChannels(
        partnerLanguageCode: String,
        prefs: AudioRoutingPrefs
    ) {
        val partnerActive = prefs.partnerMic != "none"
        val ruActive = prefs.ruMic != "none"
        val needsHeadsetMic =
            (partnerActive && prefs.partnerMic == "headset") ||
                (ruActive && prefs.ruMic == "headset")

        prepareScoIfNeeded(needsHeadsetMic)
        if (!running) return

        val phoneMic = findPhoneMic()
        val headsetMic = findHeadsetMic()
        val phoneSpeakerOut = findPhoneSpeakerOut()
        val headsetOut = findHeadsetOut(preferComm = needsHeadsetMic)

        fun resolveInput(choice: String): AudioDeviceInfo? = when (choice) {
            "headset" -> headsetMic
            "phone" -> phoneMic
            else -> null
        }

        fun resolveOutput(choice: String): AudioDeviceInfo? = when (choice) {
            "headset" -> headsetOut
            else -> phoneSpeakerOut
        }

        val partnerIn = if (partnerActive) resolveInput(prefs.partnerMic) else null
        val ruIn = if (ruActive) resolveInput(prefs.ruMic) else null
        val partnerOut = if (partnerActive) resolveOutput(prefs.partnerOutput) else null
        val ruOut = if (ruActive) resolveOutput(prefs.ruOutput) else null

        if ((partnerActive && prefs.partnerMic == "headset" && partnerIn == null) ||
            (ruActive && prefs.ruMic == "headset" && ruIn == null)
        ) {
            stop()
            postError("Микрофон гарнитуры не обнаружен. Подключите Bluetooth-гарнитуру (с профилем звонков HFP) или выберите микрофон смартфона в Настройках.")
            return
        }

        if ((partnerActive && prefs.partnerOutput == "headset" && partnerOut == null) ||
            (ruActive && prefs.ruOutput == "headset" && ruOut == null)
        ) {
            stop()
            postError("Динамик гарнитуры не обнаружен. Подключите наушники или выберите динамик смартфона в Настройках.")
            return
        }

        samePhysicalOutput = partnerActive && ruActive && (
            (prefs.partnerOutput == prefs.ruOutput) ||
                (partnerOut != null && ruOut != null && partnerOut.id == ruOut.id)
            )

        val shareSameMic = partnerActive && ruActive && (
            prefs.partnerMic == prefs.ruMic ||
                (partnerIn != null && ruIn != null && partnerIn.id == ruIn.id)
            )

        if (shareSameMic) {
            partnerToRuJob = startChannel(
                channel = "partner_to_ru",
                targetLang = "ru",
                micChoice = prefs.partnerMic,
                outputChoice = prefs.partnerOutput,
                preferredInput = partnerIn,
                preferredOutput = partnerOut,
                captureLocalMic = false,
                assignSocket = { wsPartnerToRu = it }
            )
            ruToPartnerJob = startChannel(
                channel = "ru_to_partner",
                targetLang = partnerLanguageCode,
                micChoice = prefs.ruMic,
                outputChoice = prefs.ruOutput,
                preferredInput = ruIn,
                preferredOutput = ruOut,
                captureLocalMic = false,
                assignSocket = { wsRuToPartner = it }
            )
            sharedMicJob = startSharedMicCapture(
                micChoice = prefs.partnerMic,
                preferredInput = partnerIn ?: ruIn
            )
        } else {
            if (partnerActive) {
                partnerToRuJob = startChannel(
                    channel = "partner_to_ru",
                    targetLang = "ru",
                    micChoice = prefs.partnerMic,
                    outputChoice = prefs.partnerOutput,
                    preferredInput = partnerIn,
                    preferredOutput = partnerOut,
                    captureLocalMic = true,
                    assignSocket = { wsPartnerToRu = it }
                )
            }
            if (ruActive) {
                ruToPartnerJob = startChannel(
                    channel = "ru_to_partner",
                    targetLang = partnerLanguageCode,
                    micChoice = prefs.ruMic,
                    outputChoice = prefs.ruOutput,
                    preferredInput = ruIn,
                    preferredOutput = ruOut,
                    captureLocalMic = true,
                    assignSocket = { wsRuToPartner = it }
                )
            }
        }
    }

    private fun markOutputBusy(outputChoice: String, pcmBytes: Int) {
        val durationMs = ((pcmBytes.toLong() / 2L) * 1000L / 24000L).coerceAtLeast(25L)
        val until = System.currentTimeMillis() + durationMs + 480L
        if (outputChoice == "phone") {
            phoneOutputBusyUntilMs = maxOf(phoneOutputBusyUntilMs, until)
        } else {
            headsetOutputBusyUntilMs = maxOf(headsetOutputBusyUntilMs, until)
        }
        activeOutputOwnerUntilMs = maxOf(activeOutputOwnerUntilMs, until)
    }

    private fun isMicEchoBlocked(micChoice: String): Boolean {
        if (micChoice == "none") return true
        val now = System.currentTimeMillis()
        if (samePhysicalOutput) {
            return now < maxOf(phoneOutputBusyUntilMs, headsetOutputBusyUntilMs)
        }
        return when (micChoice) {
            "phone" -> now < phoneOutputBusyUntilMs
            "headset" -> now < headsetOutputBusyUntilMs
            else -> false
        }
    }

    private fun claimOutputLockIfNeeded(channel: String): Boolean {
        if (!samePhysicalOutput) return true
        val now = System.currentTimeMillis()
        val owner = activeOutputOwner
        if (owner == null || owner == channel || now > activeOutputOwnerUntilMs) {
            activeOutputOwner = channel
            return true
        }
        return false
    }

    private fun buildOutputTrack(
        outputChoice: String,
        preferredOutput: AudioDeviceInfo?
    ): AudioTrack {
        val outMinBuf = AudioTrack.getMinBufferSize(
            24000,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        // Crucial: Smartphone speaker MUST use USAGE_MEDIA so Android AudioPolicyManager
        // never mirrors it onto Bluetooth SCO when MODE_IN_COMMUNICATION is active.
        val usage = if (outputChoice == "headset" && scoActive &&
            (preferredOutput?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                (Build.VERSION.SDK_INT >= 31 && preferredOutput?.type == AudioDeviceInfo.TYPE_BLE_HEADSET))
        ) {
            AudioAttributes.USAGE_VOICE_COMMUNICATION
        } else {
            AudioAttributes.USAGE_MEDIA
        }

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(usage)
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
            track.setPreferredDevice(preferredOutput)
        }
        track.play()
        return track
    }

    @SuppressLint("MissingPermission")
    private fun buildInputRecord(
        micChoice: String,
        preferredInput: AudioDeviceInfo?
    ): Triple<AudioRecord, AcousticEchoCanceler?, NoiseSuppressor?> {
        val inMinBuf = AudioRecord.getMinBufferSize(
            16000,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        // Crucial: Phone mic MUST use MediaRecorder.AudioSource.MIC (not VOICE_COMMUNICATION),
        // otherwise Android AudioFlinger binds it to Bluetooth SCO while SCO is active.
        val isBtCommMic = micChoice == "headset" && (
            preferredInput?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                (Build.VERSION.SDK_INT >= 31 && preferredInput?.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            )
        val audioSource = if (isBtCommMic) {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        } else {
            MediaRecorder.AudioSource.MIC
        }

        val record = AudioRecord.Builder()
            .setAudioSource(audioSource)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(16000)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()
            )
            .setBufferSizeInBytes(inMinBuf * 2)
            .build()

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            try {
                record.release()
            } catch (_: Exception) {
            }
            throw IllegalStateException("Не удалось инициализировать микрофон ($micChoice).")
        }

        if (preferredInput != null) {
            record.setPreferredDevice(preferredInput)
        }

        val aec = try {
            if (AcousticEchoCanceler.isAvailable()) {
                AcousticEchoCanceler.create(record.audioSessionId)?.apply { enabled = true }
            } else null
        } catch (_: Exception) {
            null
        }

        val ns = try {
            if (NoiseSuppressor.isAvailable()) {
                NoiseSuppressor.create(record.audioSessionId)?.apply { enabled = true }
            } else null
        } catch (_: Exception) {
            null
        }

        return Triple(record, aec, ns)
    }

    private fun startSharedMicCapture(
        micChoice: String,
        preferredInput: AudioDeviceInfo?
    ): Job {
        return scope.launch {
            var audioRecord: AudioRecord? = null
            var aec: AcousticEchoCanceler? = null
            var ns: NoiseSuppressor? = null
            try {
                val built = buildInputRecord(micChoice, preferredInput)
                audioRecord = built.first
                aec = built.second
                ns = built.third

                audioRecord.startRecording()
                val readBuf = ByteArray(2048)
                while (isActive && running) {
                    val read = audioRecord.read(readBuf, 0, readBuf.size)
                    if (read > 0 && !isMicEchoBlocked(micChoice)) {
                        val b64 = Base64.encodeToString(readBuf, 0, read, Base64.NO_WRAP)
                        val payload = JSONObject().put("type", "audio").put("data", b64).toString()
                        wsPartnerToRu?.send(payload)
                        wsRuToPartner?.send(payload)
                    }
                }
            } catch (e: Exception) {
                if (running) {
                    postError("Ошибка записи звука: ${e.localizedMessage ?: "проверьте микрофон"}")
                }
            } finally {
                try { aec?.release() } catch (_: Exception) {}
                try { ns?.release() } catch (_: Exception) {}
                try {
                    if (audioRecord?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        audioRecord.stop()
                    }
                } catch (_: Exception) {}
                try { audioRecord?.release() } catch (_: Exception) {}
            }
        }
    }

    private fun startChannel(
        channel: String,
        targetLang: String,
        micChoice: String,
        outputChoice: String,
        preferredInput: AudioDeviceInfo?,
        preferredOutput: AudioDeviceInfo?,
        captureLocalMic: Boolean,
        assignSocket: (WebSocket) -> Unit
    ): Job {
        return scope.launch {
            val audioTrack = buildOutputTrack(outputChoice, preferredOutput)
            val playbackQueue = Channel<ByteArray>(Channel.UNLIMITED)
            val playbackJob = launch {
                for (pcm in playbackQueue) {
                    if (!isActive || !running) break
                    try {
                        markOutputBusy(outputChoice, pcm.size)
                        audioTrack.write(pcm, 0, pcm.size)
                    } catch (_: Exception) {
                        break
                    }
                }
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
                            if (!claimOutputLockIfNeeded(channel)) return
                            val data = msg.optString("data")
                            if (data.isNotEmpty()) {
                                val pcm = Base64.decode(data, Base64.DEFAULT)
                                markOutputBusy(outputChoice, pcm.size)
                                postStatus(channel, "Перевод")
                                playbackQueue.trySend(pcm)
                            }
                        }
                        "inputTranscript" -> {
                            currentSrc += msg.optString("text")
                        }
                        "outputTranscript" -> {
                            if (!claimOutputLockIfNeeded(channel)) return
                            currentOut += msg.optString("text")
                            postTranscript(TranscriptLine(turnId, channel, currentSrc, currentOut))
                        }
                        "interrupted" -> {
                            while (playbackQueue.tryReceive().isSuccess) {
                                // drain queued audio
                            }
                            if (outputChoice == "phone") {
                                phoneOutputBusyUntilMs = 0L
                            } else {
                                headsetOutputBusyUntilMs = 0L
                            }
                            if (activeOutputOwner == channel) {
                                activeOutputOwner = null
                                activeOutputOwnerUntilMs = 0L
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
                        "closed" -> {
                            if (running) {
                                postStatus(channel, "Подключение")
                                scope.launch {
                                    delay(900)
                                    if (running) {
                                        val restartMsg = JSONObject()
                                            .put("type", "start")
                                            .put("channel", channel)
                                            .put("targetLanguageCode", targetLang)
                                        webSocket.send(restartMsg.toString())
                                    }
                                }
                            }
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

            var audioRecord: AudioRecord? = null
            var aec: AcousticEchoCanceler? = null
            var ns: NoiseSuppressor? = null

            try {
                if (captureLocalMic) {
                    val built = buildInputRecord(micChoice, preferredInput)
                    audioRecord = built.first
                    aec = built.second
                    ns = built.third

                    audioRecord.startRecording()
                    val readBuf = ByteArray(2048)
                    while (isActive && running) {
                        val read = audioRecord.read(readBuf, 0, readBuf.size)
                        if (read > 0 && !isMicEchoBlocked(micChoice)) {
                            val b64 = Base64.encodeToString(readBuf, 0, read, Base64.NO_WRAP)
                            val payload = JSONObject().put("type", "audio").put("data", b64)
                            ws.send(payload.toString())
                        }
                    }
                } else {
                    while (isActive && running) {
                        delay(200)
                    }
                }
            } catch (e: Exception) {
                if (running) {
                    postError("Ошибка записи звука: ${e.localizedMessage ?: "проверьте микрофон"}")
                }
            } finally {
                playbackQueue.close()
                playbackJob.cancel()
                try { aec?.release() } catch (_: Exception) {}
                try { ns?.release() } catch (_: Exception) {}
                try {
                    if (audioRecord?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        audioRecord.stop()
                    }
                } catch (_: Exception) {}
                try { audioRecord?.release() } catch (_: Exception) {}
                try { audioTrack.stop() } catch (_: Exception) {}
                try { audioTrack.release() } catch (_: Exception) {}
                try { ws.close(1000, "stopped") } catch (_: Exception) {}
            }
        }
    }

    fun stop() {
        running = false
        phoneOutputBusyUntilMs = 0L
        headsetOutputBusyUntilMs = 0L
        activeOutputOwner = null
        activeOutputOwnerUntilMs = 0L

        preflightJob?.cancel()
        sharedMicJob?.cancel()
        partnerToRuJob?.cancel()
        ruToPartnerJob?.cancel()
        wsPartnerToRu?.close(1000, "stop")
        wsRuToPartner?.close(1000, "stop")
        wsPartnerToRu = null
        wsRuToPartner = null
        clearCommunicationRouting()

        postRunning(false)
        postStatus("partner_to_ru", if (currentRouting.partnerMic == "none") "Отключён" else "Ожидание")
        postStatus("ru_to_partner", if (currentRouting.ruMic == "none") "Отключён" else "Ожидание")
    }

    fun release() {
        stop()
        scope.cancel()
    }
}
