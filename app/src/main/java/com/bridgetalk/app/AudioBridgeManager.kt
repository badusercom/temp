package com.bridgetalk.app

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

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

private sealed interface PlaybackEvent {
    data class AudioChunk(
        val channel: String,
        val outputChoice: String,
        val pcm: ByteArray
    ) : PlaybackEvent
    data class TurnComplete(val channel: String) : PlaybackEvent
    data class Interrupted(val channel: String) : PlaybackEvent
}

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

private class TurnDraftState(val channel: String) {
    @Volatile var currentSrc: String = ""
    @Volatile var currentOut: String = ""
    @Volatile var turnId: String = "${channel}_${System.currentTimeMillis()}"

    fun reset() {
        currentSrc = ""
        currentOut = ""
        turnId = "${channel}_${System.currentTimeMillis()}"
    }
}

class AudioBridgeManager(
    context: Context,
    private val onStatus: (String, String) -> Unit,
    private val onTranscript: (TranscriptLine) -> Unit,
    private val onError: (String) -> Unit,
    private val onRunningChange: (Boolean) -> Unit,
    private val onActiveInputChange: (String) -> Unit = {},
    private val onMicLevel: (String, Float) -> Unit = { _, _ -> }
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val hardwareMutex = Mutex()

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
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var preflightJob: Job? = null
    private var captureJob: Job? = null
    private var outputActorJob: Job? = null
    private var playbackEvents: Channel<PlaybackEvent>? = null

    private var wsPartnerToRu: WebSocket? = null
    private var wsRuToPartner: WebSocket? = null
    private val draftPartnerToRu = TurnDraftState("partner_to_ru")
    private val draftRuToPartner = TurnDraftState("ru_to_partner")

    @Volatile
    private var wsPartnerReady = false
    @Volatile
    private var wsRuReady = false
    @Volatile
    private var currentWsUrl: String = BuildConfig.WS_TRANSLATE_URL
    @Volatile
    private var currentPartnerLang: String = "de"
    @Volatile
    private var currentRouting: AudioRoutingPrefs = AudioRoutingPrefs()
    @Volatile
    private var running = false
    @Volatile
    private var isPlayingOutput = false
    @Volatile
    private var activeInputChannel: String = "ru_to_partner"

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

    private fun postActiveInput(channel: String) {
        mainHandler.post { onActiveInputChange(channel) }
    }

    private fun postMicLevel(channel: String, level: Float) {
        mainHandler.post { onMicLevel(channel, level) }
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
        isPlayingOutput = false
        wsPartnerReady = false
        wsRuReady = false
        draftPartnerToRu.reset()
        draftRuToPartner.reset()
        currentPartnerLang = partnerLanguageCode
        currentWsUrl = normalizeWsUrl(serverUrl)
        currentRouting = routingPrefs
        activeInputChannel = computeInitialInputChannel(routingPrefs)

        postRunning(true)
        postActiveInput(activeInputChannel)
        postMicLevel("partner_to_ru", 0f)
        postMicLevel("ru_to_partner", 0f)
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
            startSessionPipeline(partnerLanguageCode, routingPrefs)
        }
    }

    fun restart(
        partnerLanguageCode: String,
        serverUrl: String,
        routingPrefs: AudioRoutingPrefs
    ) {
        stop()
        scope.launch {
            delay(200)
            start(partnerLanguageCode, serverUrl, routingPrefs)
        }
    }

    fun switchPartnerLanguage(partnerLanguageCode: String) {
        currentPartnerLang = partnerLanguageCode
        if (!running) return
        restart(partnerLanguageCode, currentWsUrl, currentRouting)
    }

    fun setActiveInputChannel(channel: String) {
        val prefs = currentRouting
        val valid = when (channel) {
            "partner_to_ru" -> prefs.partnerMic != "none"
            "ru_to_partner" -> prefs.ruMic != "none"
            else -> false
        }
        if (!valid) return
        if (prefs.partnerMic == prefs.ruMic) return
        if (activeInputChannel == channel) return

        activeInputChannel = channel
        postActiveInput(channel)
        refreshIdleStatuses()
        if (running && !isPlayingOutput) {
            scope.launch {
                ensureActiveCapture()
            }
        }
    }

    private fun computeInitialInputChannel(prefs: AudioRoutingPrefs): String {
        val partnerActive = prefs.partnerMic != "none"
        val ruActive = prefs.ruMic != "none"
        return when {
            partnerActive && ruActive && prefs.partnerMic == prefs.ruMic -> "both"
            ruActive -> "ru_to_partner"
            partnerActive -> "partner_to_ru"
            else -> "none"
        }
    }

    private fun hasDualDistinctMics(prefs: AudioRoutingPrefs): Boolean {
        return prefs.partnerMic != "none" &&
            prefs.ruMic != "none" &&
            prefs.partnerMic != prefs.ruMic
    }

    private fun refreshIdleStatuses() {
        val prefs = currentRouting
        if (!running) {
            postStatus("partner_to_ru", if (prefs.partnerMic == "none") "Отключён" else "Ожидание")
            postStatus("ru_to_partner", if (prefs.ruMic == "none") "Отключён" else "Ожидание")
            return
        }
        if (prefs.partnerMic == "none") {
            postStatus("partner_to_ru", "Отключён")
        } else if (!wsPartnerReady) {
            postStatus("partner_to_ru", "Подключение")
        } else if (activeInputChannel == "partner_to_ru" || activeInputChannel == "both") {
            postStatus("partner_to_ru", "Слушает")
        } else {
            postStatus("partner_to_ru", "Ожидает очереди")
        }

        if (prefs.ruMic == "none") {
            postStatus("ru_to_partner", "Отключён")
        } else if (!wsRuReady) {
            postStatus("ru_to_partner", "Подключение")
        } else if (activeInputChannel == "ru_to_partner" || activeInputChannel == "both") {
            postStatus("ru_to_partner", "Слушает")
        } else {
            postStatus("ru_to_partner", "Ожидает очереди")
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
                        "Сервер требует авторизацию Google (код ${resp.code}). Опубликуйте приложение в AI Studio (Share / Deploy) и укажите публичный URL в Настройках."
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

    private fun findHeadsetA2dpOrWiredOut(): AudioDeviceInfo? {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
            ?: outputs.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
    }

    private fun findHeadsetCommOut(): AudioDeviceInfo? {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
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
    }

    private suspend fun routeToBuiltInSpeakerForPlayback(): AudioDeviceInfo? {
        val speakerOut = findPhoneSpeakerOut()
        try {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            var routed = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val commSpeaker = audioManager.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                } ?: speakerOut
                if (commSpeaker != null) {
                    routed = audioManager.setCommunicationDevice(commSpeaker)
                }
            }
            if (!routed) {
                @Suppress("DEPRECATION")
                audioManager.stopBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = false
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = true
            }
            delay(90)
        } catch (_: Exception) {
        }
        return speakerOut
    }

    private suspend fun routeToHeadsetForPlayback(): Pair<AudioDeviceInfo?, Boolean> {
        val a2dpOrWired = findHeadsetA2dpOrWiredOut()
        if (a2dpOrWired != null) {
            clearCommunicationRouting()
            delay(180)
            return a2dpOrWired to false
        }

        val commHeadset = findHeadsetCommOut()
        try {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            var routed = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val btComm = audioManager.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                } ?: commHeadset
                if (btComm != null) {
                    routed = audioManager.setCommunicationDevice(btComm)
                }
            }
            if (!routed) {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = false
                @Suppress("DEPRECATION")
                audioManager.startBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = true
            }
            delay(110)
        } catch (_: Exception) {
        }
        return (findHeadsetCommOut() ?: commHeadset) to true
    }

    private suspend fun awaitBluetoothScoConnected(timeoutMs: Long): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val state = intent?.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1) ?: -1
                if (state == AudioManager.SCO_AUDIO_STATE_CONNECTED) {
                    deferred.complete(true)
                } else if (state == AudioManager.SCO_AUDIO_STATE_ERROR) {
                    deferred.complete(false)
                }
            }
        }
        return try {
            val filter = IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
            val sticky = if (Build.VERSION.SDK_INT >= 33) {
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                appContext.registerReceiver(receiver, filter)
            }
            val initialState = sticky?.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1) ?: -1
            if (initialState == AudioManager.SCO_AUDIO_STATE_CONNECTED) {
                true
            } else {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = false
                @Suppress("DEPRECATION")
                audioManager.startBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = true
                withTimeoutOrNull(timeoutMs) { deferred.await() } == true ||
                    @Suppress("DEPRECATION") audioManager.isBluetoothScoOn
            }
        } catch (_: Exception) {
            false
        } finally {
            try {
                appContext.unregisterReceiver(receiver)
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun routeToHeadsetMicCapture(forceLegacySco: Boolean = false): AudioDeviceInfo? {
        val initialMic = findHeadsetMic() ?: return null
        if (initialMic.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            initialMic.type == AudioDeviceInfo.TYPE_USB_HEADSET
        ) {
            clearCommunicationRouting()
            delay(80)
            return findHeadsetMic() ?: initialMic
        }

        try {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            var usedLegacySco = forceLegacySco
            if (!forceLegacySco && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val commDevices = audioManager.availableCommunicationDevices
                val btComm = commDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                } ?: commDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET
                }
                if (btComm != null) {
                    val requested = audioManager.setCommunicationDevice(btComm)
                    if (requested) {
                        var confirmed = false
                        for (attempt in 0 until 20) {
                            if (!running || isPlayingOutput) return findHeadsetMic()
                            val activeComm = audioManager.communicationDevice
                            if (activeComm != null && activeComm.type == btComm.type) {
                                confirmed = true
                                break
                            }
                            delay(60)
                        }
                        if (!confirmed && btComm.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                            usedLegacySco = true
                        }
                    } else {
                        usedLegacySco = true
                    }
                } else {
                    usedLegacySco = true
                }
            } else {
                usedLegacySco = true
            }

            if (usedLegacySco) {
                awaitBluetoothScoConnected(2000L)
            }
            // Give Bluetooth HFP SCO uplink a brief moment to stabilize before opening AudioRecord
            delay(220)
        } catch (_: Exception) {
        }
        return findHeadsetMic() ?: initialMic
    }

    private suspend fun routeToPhoneMicCapture(): AudioDeviceInfo? {
        val hadSco = @Suppress("DEPRECATION") audioManager.isBluetoothScoOn ||
            audioManager.mode != AudioManager.MODE_NORMAL
        clearCommunicationRouting()
        if (hadSco) {
            for (i in 0 until 8) {
                if (!running || isPlayingOutput) break
                val commCleared = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val c = audioManager.communicationDevice
                    c == null || (c.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO && c.type != AudioDeviceInfo.TYPE_BLE_HEADSET)
                } else {
                    !@Suppress("DEPRECATION") audioManager.isBluetoothScoOn
                }
                if (commCleared && audioManager.mode == AudioManager.MODE_NORMAL) {
                    break
                }
                delay(50)
            }
            delay(140)
        }
        return findPhoneMic()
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
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = false
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) {
        }
    }

    private fun buildOutputTrack(
        outputChoice: String,
        preferredOutput: AudioDeviceInfo?,
        useCommUsage: Boolean
    ): AudioTrack {
        val outMinBuf = AudioTrack.getMinBufferSize(
            24000,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val usage = if (outputChoice == "phone" || useCommUsage) {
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
        preferredInput: AudioDeviceInfo?,
        forceMicSource: Boolean = false
    ): AudioRecord {
        val inMinBuf = AudioRecord.getMinBufferSize(
            16000,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val isBtCommMic = !forceMicSource && micChoice == "headset" && (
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
            .setBufferSizeInBytes(inMinBuf * 4)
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

        return record
    }

    private fun computeNormalizedRms(buf: ByteArray, length: Int): Pair<Float, Int> {
        if (length < 2) return 0f to 0
        var sumSq = 0.0
        var maxAbs = 0
        var count = 0
        var i = 0
        while (i + 1 < length) {
            val lo = buf[i].toInt() and 0xFF
            val hi = buf[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val absVal = if (sample < 0) -sample else sample
            if (absVal > maxAbs) maxAbs = absVal
            val norm = sample / 32768.0
            sumSq += norm * norm
            count++
            i += 2
        }
        val rms = if (count > 0) (sqrt(sumSq / count) * 4.0).toFloat().coerceIn(0f, 1f) else 0f
        return rms to maxAbs
    }

    private suspend fun stopCaptureLocked() {
        val prev = captureJob
        captureJob = null
        if (prev != null) {
            try {
                prev.cancelAndJoin()
            } catch (_: Exception) {
            }
        }
        postMicLevel("partner_to_ru", 0f)
        postMicLevel("ru_to_partner", 0f)
    }

    private suspend fun ensureActiveCapture() {
        hardwareMutex.withLock {
            if (!running || isPlayingOutput) return
            stopCaptureLocked()

            val prefs = currentRouting
            val targetChannel = activeInputChannel
            if (targetChannel == "none") return

            val micChoice = when (targetChannel) {
                "ru_to_partner" -> prefs.ruMic
                "partner_to_ru" -> prefs.partnerMic
                "both" -> prefs.partnerMic
                else -> "none"
            }
            if (micChoice == "none") return

            val preferredInput = if (micChoice == "headset") {
                val dev = routeToHeadsetMicCapture(forceLegacySco = false)
                if (dev == null) {
                    stop()
                    postError("Микрофон гарнитуры не обнаружен. Подключите Bluetooth-гарнитуру или выберите «Смартфон» в Настройках.")
                    return
                }
                dev
            } else {
                routeToPhoneMicCapture()
            }

            if (!running || isPlayingOutput) return

            captureJob = scope.launch {
                var audioRecord: AudioRecord? = null
                var forceMicSource = false
                var retriedZeroAudio = false
                var warnedDeadZero = false
                var consecutiveZeros = 0
                var consecutiveErrors = 0

                try {
                    audioRecord = buildInputRecord(micChoice, preferredInput, forceMicSource)
                    audioRecord.startRecording()
                    refreshIdleStatuses()

                    val readBuf = ByteArray(2048)
                    while (isActive && running && !isPlayingOutput) {
                        val read = audioRecord?.read(readBuf, 0, readBuf.size) ?: -1
                        if (read <= 0) {
                            consecutiveErrors++
                            if (consecutiveErrors >= 8) {
                                consecutiveErrors = 0
                                try {
                                    audioRecord?.stop()
                                } catch (_: Exception) {}
                                try {
                                    audioRecord?.release()
                                } catch (_: Exception) {}
                                audioRecord = null
                                val reDev = if (micChoice == "headset") {
                                    routeToHeadsetMicCapture(forceLegacySco = true)
                                } else {
                                    routeToPhoneMicCapture()
                                }
                                audioRecord = buildInputRecord(micChoice, reDev ?: preferredInput, !forceMicSource)
                                audioRecord.startRecording()
                            } else {
                                delay(40)
                            }
                            continue
                        }
                        consecutiveErrors = 0

                        val (rms, maxAbs) = computeNormalizedRms(readBuf, read)
                        when (targetChannel) {
                            "partner_to_ru" -> postMicLevel("partner_to_ru", rms)
                            "ru_to_partner" -> postMicLevel("ru_to_partner", rms)
                            "both" -> {
                                postMicLevel("partner_to_ru", rms)
                                postMicLevel("ru_to_partner", rms)
                            }
                        }

                        if (maxAbs == 0) {
                            consecutiveZeros++
                            if (micChoice == "headset" && !retriedZeroAudio && consecutiveZeros >= 28) {
                                retriedZeroAudio = true
                                consecutiveZeros = 0
                                forceMicSource = true
                                try {
                                    audioRecord?.stop()
                                } catch (_: Exception) {}
                                try {
                                    audioRecord?.release()
                                } catch (_: Exception) {}
                                audioRecord = null
                                val reDev = routeToHeadsetMicCapture(forceLegacySco = true)
                                audioRecord = buildInputRecord(micChoice, reDev ?: preferredInput, forceMicSource)
                                audioRecord.startRecording()
                                continue
                            } else if (retriedZeroAudio && !warnedDeadZero && consecutiveZeros >= 40) {
                                warnedDeadZero = true
                                postError("Микрофон гарнитуры не передаёт звук. Проверьте Bluetooth (режим вызовов HFP) или выберите «Смартфон» в Настройках.")
                            }
                        } else {
                            consecutiveZeros = 0
                        }

                        val b64 = Base64.encodeToString(readBuf, 0, read, Base64.NO_WRAP)
                        val payload = JSONObject().put("type", "audio").put("data", b64).toString()
                        when (targetChannel) {
                            "partner_to_ru" -> if (wsPartnerReady) wsPartnerToRu?.send(payload)
                            "ru_to_partner" -> if (wsRuReady) wsRuToPartner?.send(payload)
                            "both" -> {
                                if (wsPartnerReady) wsPartnerToRu?.send(payload)
                                if (wsRuReady) wsRuToPartner?.send(payload)
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (running && !isPlayingOutput && isActive) {
                        postError("Ошибка записи звука: ${e.localizedMessage ?: "проверьте микрофон"}")
                    }
                } finally {
                    try {
                        if (audioRecord?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                            audioRecord.stop()
                        }
                    } catch (_: Exception) {}
                    try { audioRecord?.release() } catch (_: Exception) {}
                }
            }
        }
    }

    private suspend fun startSessionPipeline(
        partnerLanguageCode: String,
        prefs: AudioRoutingPrefs
    ) {
        val partnerActive = prefs.partnerMic != "none"
        val ruActive = prefs.ruMic != "none"

        if ((prefs.ruMic == "headset" || prefs.partnerMic == "headset") && findHeadsetMic() == null) {
            stop()
            postError("Микрофон гарнитуры не обнаружен. Подключите Bluetooth-гарнитуру или выберите «Смартфон» в Настройках.")
            return
        }
        if ((partnerActive && prefs.partnerOutput == "headset" && findHeadsetCommOut() == null && findHeadsetA2dpOrWiredOut() == null) ||
            (ruActive && prefs.ruOutput == "headset" && findHeadsetCommOut() == null && findHeadsetA2dpOrWiredOut() == null)
        ) {
            stop()
            postError("Динамик гарнитуры не обнаружен. Подключите наушники или выберите динамик смартфона в Настройках.")
            return
        }

        val queue = Channel<PlaybackEvent>(Channel.UNLIMITED)
        playbackEvents = queue
        outputActorJob = launchOutputActor(queue)

        if (partnerActive) {
            wsPartnerToRu = openWebSocket(
                channel = "partner_to_ru",
                targetLang = "ru",
                outputChoice = prefs.partnerOutput,
                draft = draftPartnerToRu,
                events = queue
            )
        }
        if (ruActive) {
            wsRuToPartner = openWebSocket(
                channel = "ru_to_partner",
                targetLang = partnerLanguageCode,
                outputChoice = prefs.ruOutput,
                draft = draftRuToPartner,
                events = queue
            )
        }

        ensureActiveCapture()
    }

    private fun launchOutputActor(events: Channel<PlaybackEvent>): Job {
        return scope.launch {
            var currentChannel: String? = null
            var currentTrack: AudioTrack? = null
            var playedEndMs = 0L

            suspend fun finishTurn(interrupted: Boolean, completedChannel: String?) {
                val track = currentTrack
                if (track != null) {
                    if (!interrupted) {
                        val waitMs = (playedEndMs - System.currentTimeMillis() + 240L).coerceIn(140L, 1100L)
                        delay(waitMs)
                    } else {
                        try {
                            track.pause()
                            track.flush()
                        } catch (_: Exception) {
                        }
                    }
                    try { track.stop() } catch (_: Exception) {}
                    try { track.release() } catch (_: Exception) {}
                }
                currentTrack = null
                val finishedChannel = completedChannel ?: currentChannel
                currentChannel = null
                isPlayingOutput = false

                if (finishedChannel == "partner_to_ru") {
                    draftPartnerToRu.reset()
                } else if (finishedChannel == "ru_to_partner") {
                    draftRuToPartner.reset()
                }

                if (running && !interrupted && finishedChannel != null && hasDualDistinctMics(currentRouting)) {
                    val nextInput = if (finishedChannel == "ru_to_partner") {
                        "partner_to_ru"
                    } else {
                        "ru_to_partner"
                    }
                    activeInputChannel = nextInput
                    postActiveInput(nextInput)
                }

                if (running) {
                    refreshIdleStatuses()
                    ensureActiveCapture()
                }
            }

            try {
                while (isActive && running) {
                    val evt = if (currentChannel != null) {
                        withTimeoutOrNull(1800L) { events.receive() }
                    } else {
                        events.receive()
                    }

                    if (evt == null) {
                        finishTurn(interrupted = false, completedChannel = currentChannel)
                        continue
                    }

                    when (evt) {
                        is PlaybackEvent.AudioChunk -> {
                            if (currentChannel != null && currentChannel != evt.channel) {
                                continue
                            }
                            if (currentTrack == null) {
                                isPlayingOutput = true
                                hardwareMutex.withLock {
                                    stopCaptureLocked()
                                    val (outDev, useComm) = if (evt.outputChoice == "phone") {
                                        routeToBuiltInSpeakerForPlayback() to true
                                    } else {
                                        routeToHeadsetForPlayback()
                                    }
                                    currentTrack = buildOutputTrack(evt.outputChoice, outDev, useComm)
                                }
                                currentChannel = evt.channel
                                playedEndMs = System.currentTimeMillis()
                                postStatus(evt.channel, "Перевод")
                            }

                            val chunkMs = ((evt.pcm.size.toLong() / 2L) * 1000L / 24000L).coerceAtLeast(20L)
                            playedEndMs = maxOf(playedEndMs, System.currentTimeMillis()) + chunkMs
                            try {
                                currentTrack?.write(evt.pcm, 0, evt.pcm.size)
                            } catch (_: Exception) {
                                finishTurn(interrupted = true, completedChannel = evt.channel)
                            }
                        }

                        is PlaybackEvent.TurnComplete -> {
                            if (currentChannel == evt.channel) {
                                var drainedInterrupted = false
                                while (true) {
                                    val next = events.tryReceive().getOrNull() ?: break
                                    when (next) {
                                        is PlaybackEvent.AudioChunk -> {
                                            if (next.channel == evt.channel) {
                                                val chunkMs = ((next.pcm.size.toLong() / 2L) * 1000L / 24000L).coerceAtLeast(20L)
                                                playedEndMs = maxOf(playedEndMs, System.currentTimeMillis()) + chunkMs
                                                currentTrack?.write(next.pcm, 0, next.pcm.size)
                                            }
                                        }
                                        is PlaybackEvent.Interrupted -> {
                                            if (next.channel == evt.channel) drainedInterrupted = true
                                        }
                                        is PlaybackEvent.TurnComplete -> Unit
                                    }
                                }
                                finishTurn(interrupted = drainedInterrupted, completedChannel = evt.channel)
                            }
                        }

                        is PlaybackEvent.Interrupted -> {
                            if (currentChannel == evt.channel) {
                                finishTurn(interrupted = true, completedChannel = evt.channel)
                            }
                        }
                    }
                }
            } finally {
                try { currentTrack?.stop() } catch (_: Exception) {}
                try { currentTrack?.release() } catch (_: Exception) {}
                isPlayingOutput = false
            }
        }
    }

    private fun openWebSocket(
        channel: String,
        targetLang: String,
        outputChoice: String,
        draft: TurnDraftState,
        events: Channel<PlaybackEvent>
    ): WebSocket {
        val request = Request.Builder().url(currentWsUrl).build()
        return client.newWebSocket(request, object : WebSocketListener() {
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
                    "ready" -> {
                        if (channel == "partner_to_ru") {
                            wsPartnerReady = true
                        } else {
                            wsRuReady = true
                        }
                        refreshIdleStatuses()
                    }
                    "audio" -> {
                        val data = msg.optString("data")
                        if (data.isNotEmpty()) {
                            val pcm = Base64.decode(data, Base64.DEFAULT)
                            events.trySend(PlaybackEvent.AudioChunk(channel, outputChoice, pcm))
                        }
                    }
                    "inputTranscript" -> {
                        val chunkText = msg.optString("text")
                        val langCode = msg.optString("languageCode")
                        if (chunkText.isEmpty()) return
                        // In shared-mic mode, ignore input spoken in the target language
                        if (activeInputChannel == "both" && langCode.isNotEmpty() && langCode.startsWith(targetLang, ignoreCase = true)) {
                            return
                        }
                        draft.currentSrc += chunkText
                        if (draft.currentOut.isNotBlank() || draft.currentSrc.isNotBlank()) {
                            postTranscript(TranscriptLine(draft.turnId, channel, draft.currentSrc, draft.currentOut))
                        }
                    }
                    "outputTranscript" -> {
                        val chunkText = msg.optString("text")
                        if (chunkText.isEmpty()) return
                        draft.currentOut += chunkText
                        postTranscript(TranscriptLine(draft.turnId, channel, draft.currentSrc, draft.currentOut))
                    }
                    "interrupted" -> {
                        events.trySend(PlaybackEvent.Interrupted(channel))
                    }
                    "turnComplete" -> {
                        if (draft.currentOut.isNotBlank() || draft.currentSrc.isNotBlank()) {
                            postTranscript(TranscriptLine(draft.turnId, channel, draft.currentSrc, draft.currentOut))
                        }
                        draft.reset()
                        events.trySend(PlaybackEvent.TurnComplete(channel))
                    }
                    "error" -> {
                        val errMsg = msg.optString("message", "Ошибка перевода")
                        stop()
                        postError(errMsg)
                    }
                    "closed" -> {
                        if (channel == "partner_to_ru") wsPartnerReady = false else wsRuReady = false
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
                if (channel == "partner_to_ru") wsPartnerReady = false else wsRuReady = false
                if (!running) return
                val code = response?.code
                val raw = t.message.orEmpty()
                val friendly = if (code == 302 || code == 401 || code == 403 || raw.contains("Sec-WebSocket-Accept")) {
                    "Сервер отклонил WebSocket-подключение (требуется публичный URL без входа Google). Укажите публичный адрес в Настройках."
                } else {
                    "Ошибка соединения: ${t.localizedMessage ?: "повторите попытку"}"
                }
                stop()
                postError(friendly)
            }
        })
    }

    fun stop() {
        running = false
        isPlayingOutput = false
        wsPartnerReady = false
        wsRuReady = false
        preflightJob?.cancel()
        captureJob?.cancel()
        outputActorJob?.cancel()
        playbackEvents?.close()
        playbackEvents = null

        wsPartnerToRu?.close(1000, "stop")
        wsRuToPartner?.close(1000, "stop")
        wsPartnerToRu = null
        wsRuToPartner = null
        clearCommunicationRouting()

        postMicLevel("partner_to_ru", 0f)
        postMicLevel("ru_to_partner", 0f)
        postRunning(false)
        postStatus("partner_to_ru", if (currentRouting.partnerMic == "none") "Отключён" else "Ожидание")
        postStatus("ru_to_partner", if (currentRouting.ruMic == "none") "Отключён" else "Ожидание")
    }

    fun release() {
        stop()
        scope.cancel()
    }
}
