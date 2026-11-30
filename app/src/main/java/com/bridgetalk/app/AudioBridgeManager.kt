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
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

data class TranscriptLine(
    val id: String,
    val channel: String,
    val original: String,
    val translated: String
)

class AudioBridgeManager(
    private val context: Context,
    private val onStatus: (String, String) -> Unit,
    private val onTranscript: (TranscriptLine) -> Unit,
    private val onError: (String) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient()
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var partnerToRuJob: Job? = null
    private var ruToPartnerJob: Job? = null
    private var wsPartnerToRu: WebSocket? = null
    private var wsRuToPartner: WebSocket? = null
    private var running = false

    fun start(partnerLanguageCode: String) {
        if (running) return
        running = true

        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        @Suppress("DEPRECATION")
        audioManager.startBluetoothSco()
        @Suppress("DEPRECATION")
        audioManager.isBluetoothScoOn = true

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
            )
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

            val inMinBuf = AudioRecord.getMinBufferSize(
                16000,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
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

            val request = Request.Builder().url(BuildConfig.WS_TRANSLATE_URL).build()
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
                        "ready" -> onStatus(channel, "Listening")
                        "audio" -> {
                            onStatus(channel, "Translating")
                            val pcm = Base64.decode(msg.optString("data"), Base64.DEFAULT)
                            audioTrack.write(pcm, 0, pcm.size)
                        }
                        "inputTranscript" -> {
                            currentSrc += msg.optString("text")
                        }
                        "outputTranscript" -> {
                            currentOut += msg.optString("text")
                            onTranscript(TranscriptLine(turnId, channel, currentSrc, currentOut))
                        }
                        "turnComplete" -> {
                            if (currentOut.isNotBlank() || currentSrc.isNotBlank()) {
                                onTranscript(TranscriptLine(turnId, channel, currentSrc, currentOut))
                            }
                            currentSrc = ""
                            currentOut = ""
                            turnId = "${channel}_${System.currentTimeMillis()}"
                            onStatus(channel, "Listening")
                        }
                        "error" -> onError(msg.optString("message", "Translation error"))
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    onError(t.message ?: "WebSocket connection failed")
                }
            })
            assignSocket(ws)

            audioRecord.startRecording()
            val readBuf = ByteArray(2048)
            try {
                while (isActive && running) {
                    val read = audioRecord.read(readBuf, 0, readBuf.size)
                    if (read > 0) {
                        val b64 = Base64.encodeToString(readBuf, 0, read, Base64.NO_WRAP)
                        val payload = JSONObject().put("type", "audio").put("data", b64)
                        ws.send(payload.toString())
                    }
                }
            } finally {
                audioRecord.stop()
                audioRecord.release()
                audioTrack.stop()
                audioTrack.release()
                ws.close(1000, "stopped")
            }
        }
    }

    fun stop() {
        running = false
        partnerToRuJob?.cancel()
        ruToPartnerJob?.cancel()
        wsPartnerToRu?.close(1000, "stop")
        wsRuToPartner?.close(1000, "stop")
        @Suppress("DEPRECATION")
        audioManager.stopBluetoothSco()
        @Suppress("DEPRECATION")
        audioManager.isBluetoothScoOn = false
        audioManager.mode = AudioManager.MODE_NORMAL
        onStatus("partner_to_ru", "Standby")
        onStatus("ru_to_partner", "Standby")
    }

    fun release() {
        stop()
        scope.cancel()
    }
}
