package com.bridgetalk.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject

data class LanguageChoice(
    val code: String,
    val name: String,
    val genitiveName: String,
    val nativeName: String
)

val PARTNER_LANGUAGES = listOf(
    LanguageChoice("de", "Немецкий", "немецкого", "Deutsch"),
    LanguageChoice("sl", "Словенский", "словенского", "Slovenščina"),
    LanguageChoice("hu", "Венгерский", "венгерского", "Magyar"),
    LanguageChoice("cs", "Чешский", "чешского", "Čeština"),
    LanguageChoice("sk", "Словацкий", "словацкого", "Slovenčina"),
    LanguageChoice("en", "Английский", "английского", "English")
)

private const val PREFS_NAME = "bridgetalk_prefs"
private const val KEY_LANG = "partner_lang"
private const val KEY_SAVE_HISTORY = "save_history"
private const val KEY_HISTORY_JSON = "transcript_history"
private const val KEY_SERVER_URL = "server_url"
private const val KEY_RU_MIC = "ru_mic"
private const val KEY_RU_OUTPUT = "ru_output"
private const val KEY_PARTNER_MIC = "partner_mic"
private const val KEY_PARTNER_OUTPUT = "partner_output"

private fun micLabel(choice: String): String = when (choice) {
    "none" -> "Отключён"
    "headset" -> "Гарнитура"
    else -> "Смартфон"
}

private fun speakerLabel(choice: String): String = when (choice) {
    "headset" -> "Динамик гарнитуры"
    else -> "Динамик смартфона"
}

private fun saveHistoryToPrefs(context: Context, list: List<TranscriptLine>) {
    val arr = JSONArray()
    list.takeLast(100).forEach { line ->
        arr.put(
            JSONObject()
                .put("id", line.id)
                .put("channel", line.channel)
                .put("original", line.original)
                .put("translated", line.translated)
        )
    }
    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .edit()
        .putString(KEY_HISTORY_JSON, arr.toString())
        .apply()
}

private fun loadHistoryFromPrefs(context: Context): List<TranscriptLine> {
    val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .getString(KEY_HISTORY_JSON, null) ?: return emptyList()
    return try {
        val arr = JSONArray(raw)
        buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                add(
                    TranscriptLine(
                        id = obj.optString("id", "item_$i"),
                        channel = obj.optString("channel", "partner_to_ru"),
                        original = obj.optString("original", ""),
                        translated = obj.optString("translated", "")
                    )
                )
            }
        }
    } catch (_: Exception) {
        emptyList()
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            BridgeTalkScreen()
        }
    }
}

@Composable
private fun RoutingOptionRow(
    title: String,
    options: List<Pair<String, String>>,
    selectedKey: String,
    onSelect: (String) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, color = Color(0xFFCBD5E1), fontSize = 12.sp, fontWeight = FontWeight.Medium)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            options.forEach { (key, label) ->
                val active = key == selectedKey
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            if (active) Color(0x332563EB) else Color(0xFF1B222E),
                            RoundedCornerShape(10.dp)
                        )
                        .border(
                            1.dp,
                            if (active) Color(0x883B82F6) else Color(0x14FFFFFF),
                            RoundedCornerShape(10.dp)
                        )
                        .clickable { onSelect(key) }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(label, color = Color.White, fontSize = 13.sp)
                    if (active) Text("Выбрано", color = Color(0xFF60A5FA), fontSize = 11.sp)
                }
            }
        }
    }
}

@Composable
fun BridgeTalkScreen() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    var selectedLang by remember {
        val savedCode = prefs.getString(KEY_LANG, "de")
        mutableStateOf(PARTNER_LANGUAGES.firstOrNull { it.code == savedCode } ?: PARTNER_LANGUAGES.first())
    }
    var routingPrefs by remember {
        mutableStateOf(
            AudioRoutingPrefs(
                ruMic = prefs.getString(KEY_RU_MIC, "headset") ?: "headset",
                ruOutput = prefs.getString(KEY_RU_OUTPUT, "phone") ?: "phone",
                partnerMic = prefs.getString(KEY_PARTNER_MIC, "phone") ?: "phone",
                partnerOutput = prefs.getString(KEY_PARTNER_OUTPUT, "headset") ?: "headset"
            )
        )
    }
    var saveHistory by remember {
        mutableStateOf(prefs.getBoolean(KEY_SAVE_HISTORY, true))
    }
    var serverUrl by remember {
        mutableStateOf(prefs.getString(KEY_SERVER_URL, BuildConfig.WS_TRANSLATE_URL) ?: BuildConfig.WS_TRANSLATE_URL)
    }
    var showSettings by remember { mutableStateOf(false) }
    var isRunning by remember { mutableStateOf(false) }
    var activeInputChannel by remember { mutableStateOf("ru_to_partner") }
    var statusToRu by remember {
        mutableStateOf(if (routingPrefs.partnerMic == "none") "Отключён" else "Ожидание")
    }
    var statusToPartner by remember {
        mutableStateOf(if (routingPrefs.ruMic == "none") "Отключён" else "Ожидание")
    }
    var levelToRu by remember { mutableStateOf(0f) }
    var levelToPartner by remember { mutableStateOf(0f) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var clearedFeedback by remember { mutableStateOf(false) }

    val transcript = remember {
        mutableStateListOf<TranscriptLine>().apply {
            addAll(loadHistoryFromPrefs(context))
        }
    }

    val saveHistoryState by rememberUpdatedState(saveHistory)

    val bridge = remember {
        AudioBridgeManager(
            context = context,
            onStatus = { ch, st ->
                if (ch == "partner_to_ru") statusToRu = st else statusToPartner = st
            },
            onTranscript = { line ->
                if (!saveHistoryState) return@AudioBridgeManager
                val idx = transcript.indexOfFirst { it.id == line.id }
                if (idx >= 0) transcript[idx] = line else transcript.add(line)
                saveHistoryToPrefs(context, transcript)
            },
            onError = { err -> errorMsg = err },
            onRunningChange = { running -> isRunning = running },
            onActiveInputChange = { activeCh -> activeInputChannel = activeCh },
            onMicLevel = { ch, rms ->
                if (ch == "partner_to_ru") levelToRu = rms else levelToPartner = rms
            }
        )
    }

    DisposableEffect(Unit) {
        onDispose { bridge.release() }
    }

    fun updateRoutingPrefs(next: AudioRoutingPrefs) {
        routingPrefs = next
        prefs.edit()
            .putString(KEY_RU_MIC, next.ruMic)
            .putString(KEY_RU_OUTPUT, next.ruOutput)
            .putString(KEY_PARTNER_MIC, next.partnerMic)
            .putString(KEY_PARTNER_OUTPUT, next.partnerOutput)
            .apply()
        if (isRunning) {
            bridge.restart(selectedLang.code, serverUrl, next)
        } else {
            statusToRu = if (next.partnerMic == "none") "Отключён" else "Ожидание"
            statusToPartner = if (next.ruMic == "none") "Отключён" else "Ожидание"
        }
    }

    fun toggleSaveHistory(enabled: Boolean) {
        saveHistory = enabled
        prefs.edit().putBoolean(KEY_SAVE_HISTORY, enabled).apply()
    }

    fun clearHistory() {
        transcript.clear()
        prefs.edit().remove(KEY_HISTORY_JSON).apply()
        clearedFeedback = true
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        val hasAudio = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val hasBt = Build.VERSION.SDK_INT < 31 || ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED
        if (hasAudio && hasBt) {
            bridge.start(selectedLang.code, serverUrl, routingPrefs)
        } else if (!hasAudio) {
            errorMsg = "Для работы переводчика требуется разрешение на микрофон."
        } else {
            errorMsg = "Для работы Bluetooth-гарнитуры разрешите доступ к устройствам поблизости."
        }
    }

    fun startWithPermissions() {
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 31) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            bridge.start(selectedLang.code, serverUrl, routingPrefs)
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    val hasTwoDistinctMics = routingPrefs.ruMic != "none" &&
        routingPrefs.partnerMic != "none" &&
        routingPrefs.ruMic != routingPrefs.partnerMic

    val bg = Color(0xFF0B0F17)
    val cardBg = Color(0xFF141922)
    val border = Color(0x14FFFFFF)

    Scaffold(
        containerColor = bg,
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("BridgeTalk", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                OutlinedButton(onClick = {
                    clearedFeedback = false
                    showSettings = true
                }) {
                    Text("Настройки", color = Color.White)
                }
            }
        },
        bottomBar = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(16.dp)
            ) {
                Button(
                    onClick = {
                        if (isRunning) {
                            bridge.stop()
                        } else {
                            errorMsg = null
                            startWithPermissions()
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isRunning) Color(0xFF7F1D1D) else Color(0xFF2563EB)
                    ),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text(
                        if (isRunning) "Остановить переводчик" else "Запустить переводчик",
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .padding(horizontal = 16.dp)
                .fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (errorMsg != null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0x26EF4444), RoundedCornerShape(12.dp))
                        .border(1.dp, Color(0x55EF4444), RoundedCornerShape(12.dp))
                        .padding(12.dp)
                ) {
                    Text(errorMsg!!, color = Color(0xFFFCA5A5), fontSize = 13.sp)
                }
            }

            val partnerCardActive = isRunning &&
                (activeInputChannel == "partner_to_ru" || activeInputChannel == "both")
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(cardBg, RoundedCornerShape(16.dp))
                    .border(
                        1.dp,
                        if (partnerCardActive) Color(0xAA10B981) else border,
                        RoundedCornerShape(16.dp)
                    )
                    .clickable(enabled = isRunning && hasTwoDistinctMics) {
                        bridge.setActiveInputChannel("partner_to_ru")
                    }
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "На русский · ${speakerLabel(routingPrefs.partnerOutput)}",
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    if (routingPrefs.partnerMic == "none") {
                        "Микрофон отключён · $statusToRu"
                    } else {
                        "Микрофон: ${micLabel(routingPrefs.partnerMic)} (${selectedLang.nativeName}) · $statusToRu"
                    },
                    color = if (partnerCardActive) Color(0xFF6EE7B7) else Color(0xFF94A3B8),
                    fontSize = 12.sp
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .background(Color(0xFF1E293B), RoundedCornerShape(2.dp))
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(levelToRu.coerceIn(0f, 1f))
                            .height(4.dp)
                            .background(Color(0xFF10B981), RoundedCornerShape(2.dp))
                    )
                }
            }

            val ruCardActive = isRunning &&
                (activeInputChannel == "ru_to_partner" || activeInputChannel == "both")
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(cardBg, RoundedCornerShape(16.dp))
                    .border(
                        1.dp,
                        if (ruCardActive) Color(0xAA3B82F6) else border,
                        RoundedCornerShape(16.dp)
                    )
                    .clickable(enabled = isRunning && hasTwoDistinctMics) {
                        bridge.setActiveInputChannel("ru_to_partner")
                    }
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "На ${selectedLang.name.lowercase()} · ${speakerLabel(routingPrefs.ruOutput)}",
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    if (routingPrefs.ruMic == "none") {
                        "Микрофон отключён · $statusToPartner"
                    } else {
                        "Микрофон: ${micLabel(routingPrefs.ruMic)} (Русский) · $statusToPartner"
                    },
                    color = if (ruCardActive) Color(0xFF93C5FD) else Color(0xFF94A3B8),
                    fontSize = 12.sp
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .background(Color(0xFF1E293B), RoundedCornerShape(2.dp))
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(levelToPartner.coerceIn(0f, 1f))
                            .height(4.dp)
                            .background(Color(0xFF3B82F6), RoundedCornerShape(2.dp))
                    )
                }
            }

            if (isRunning && hasTwoDistinctMics) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val ruActive = activeInputChannel == "ru_to_partner"
                    val partnerActive = activeInputChannel == "partner_to_ru"
                    Button(
                        onClick = { bridge.setActiveInputChannel("ru_to_partner") },
                        modifier = Modifier.weight(1f).height(44.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (ruActive) Color(0xFF2563EB) else Color(0xFF1B222E)
                        ),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp)
                    ) {
                        Text(
                            "Русский (${micLabel(routingPrefs.ruMic)})",
                            color = Color.White,
                            fontSize = 12.sp,
                            maxLines = 1
                        )
                    }
                    Button(
                        onClick = { bridge.setActiveInputChannel("partner_to_ru") },
                        modifier = Modifier.weight(1f).height(44.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (partnerActive) Color(0xFF059669) else Color(0xFF1B222E)
                        ),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp)
                    ) {
                        Text(
                            "${selectedLang.name} (${micLabel(routingPrefs.partnerMic)})",
                            color = Color.White,
                            fontSize = 12.sp,
                            maxLines = 1
                        )
                    }
                }
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(cardBg, RoundedCornerShape(16.dp))
                    .border(1.dp, border, RoundedCornerShape(16.dp))
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("История разговора", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            onClick = { toggleSaveHistory(!saveHistory) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text(
                                if (saveHistory) "Сохранять: вкл." else "Сохранять: выкл.",
                                color = if (saveHistory) Color(0xFF60A5FA) else Color(0xFF94A3B8),
                                fontSize = 12.sp
                            )
                        }
                        TextButton(
                            onClick = { clearHistory() },
                            enabled = transcript.isNotEmpty(),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text(
                                "Очистить",
                                color = if (transcript.isNotEmpty()) Color(0xFFFCA5A5) else Color(0xFF475569),
                                fontSize = 12.sp
                            )
                        }
                    }
                }

                HorizontalDivider(color = border)

                if (transcript.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxSize().padding(20.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            if (saveHistory) {
                                "Нажмите «Запустить переводчик», чтобы начать диалог"
                            } else {
                                "Сохранение истории отключено в настройках"
                            },
                            color = Color(0xFF94A3B8),
                            fontSize = 13.sp
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize().padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(transcript, key = { it.id }) { item ->
                            Column {
                                Text(
                                    if (item.channel == "partner_to_ru") {
                                        "На русский (${speakerLabel(routingPrefs.partnerOutput)})"
                                    } else {
                                        "На ${selectedLang.name.lowercase()} (${speakerLabel(routingPrefs.ruOutput)})"
                                    },
                                    color = Color(0xFF94A3B8),
                                    fontSize = 11.sp
                                )
                                if (item.translated.isNotBlank()) {
                                    Text(item.translated, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                                }
                                if (item.original.isNotBlank()) {
                                    Text(item.original, color = Color(0xFF64748B), fontSize = 13.sp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showSettings) {
        var urlDraft by remember(showSettings) { mutableStateOf(serverUrl) }
        AlertDialog(
            onDismissRequest = { showSettings = false },
            containerColor = cardBg,
            title = { Text("Настройки", color = Color.White) },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 520.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text("Язык собеседника (в паре с русским)", color = Color(0xFF94A3B8), fontSize = 12.sp)
                    PARTNER_LANGUAGES.forEach { lang ->
                        val active = lang.code == selectedLang.code
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    if (active) Color(0x332563EB) else Color(0xFF1B222E),
                                    RoundedCornerShape(10.dp)
                                )
                                .clickable {
                                    selectedLang = lang
                                    prefs.edit().putString(KEY_LANG, lang.code).apply()
                                    bridge.switchPartnerLanguage(lang.code)
                                }
                                .padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("${lang.name} (${lang.nativeName})", color = Color.White)
                            if (active) Text("Выбран", color = Color(0xFF60A5FA), fontSize = 12.sp)
                        }
                    }

                    HorizontalDivider(color = border)

                    RoutingOptionRow(
                        title = "1. Выбор микрофона для русского языка",
                        options = listOf(
                            "none" to "Нет",
                            "headset" to "Гарнитура",
                            "phone" to "Смартфон"
                        ),
                        selectedKey = routingPrefs.ruMic,
                        onSelect = { updateRoutingPrefs(routingPrefs.copy(ruMic = it)) }
                    )

                    RoutingOptionRow(
                        title = "2. Выбор динамика для озвучивания перевода с русского языка",
                        options = listOf(
                            "headset" to "Динамик гарнитуры",
                            "phone" to "Динамик смартфона"
                        ),
                        selectedKey = routingPrefs.ruOutput,
                        onSelect = { updateRoutingPrefs(routingPrefs.copy(ruOutput = it)) }
                    )

                    RoutingOptionRow(
                        title = "3. Выбор микрофона для ${selectedLang.genitiveName} языка",
                        options = listOf(
                            "none" to "Нет",
                            "headset" to "Микрофон гарнитуры",
                            "phone" to "Микрофон смартфона"
                        ),
                        selectedKey = routingPrefs.partnerMic,
                        onSelect = { updateRoutingPrefs(routingPrefs.copy(partnerMic = it)) }
                    )

                    RoutingOptionRow(
                        title = "4. Выбор динамика для озвучивания перевода с ${selectedLang.genitiveName} на русский",
                        options = listOf(
                            "headset" to "Динамик гарнитуры",
                            "phone" to "Динамик смартфона"
                        ),
                        selectedKey = routingPrefs.partnerOutput,
                        onSelect = { updateRoutingPrefs(routingPrefs.copy(partnerOutput = it)) }
                    )

                    HorizontalDivider(color = border)

                    Text("История разговора", color = Color(0xFF94A3B8), fontSize = 12.sp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFF1B222E), RoundedCornerShape(10.dp))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Сохранять историю", color = Color.White, fontSize = 14.sp)
                        Switch(
                            checked = saveHistory,
                            onCheckedChange = { toggleSaveHistory(it) }
                        )
                    }

                    OutlinedButton(
                        onClick = { clearHistory() },
                        enabled = transcript.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            if (clearedFeedback) "История очищена" else "Очистить историю (${transcript.size})",
                            color = if (clearedFeedback) Color(0xFF34D399) else if (transcript.isNotEmpty()) Color(0xFFFCA5A5) else Color(0xFF64748B)
                        )
                    }

                    HorizontalDivider(color = border)

                    Text("Адрес сервера (публичный URL)", color = Color(0xFF94A3B8), fontSize = 12.sp)
                    OutlinedTextField(
                        value = urlDraft,
                        onValueChange = { urlDraft = it },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedBorderColor = Color(0xFF3B82F6),
                            unfocusedBorderColor = Color(0xFF334155)
                        )
                    )
                    Button(
                        onClick = {
                            val normalized = normalizeWsUrl(urlDraft)
                            serverUrl = normalized
                            urlDraft = normalized
                            prefs.edit().putString(KEY_SERVER_URL, normalized).apply()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Сохранить адрес сервера")
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSettings = false }) {
                    Text("Готово", color = Color(0xFF60A5FA), fontWeight = FontWeight.SemiBold)
                }
            }
        )
    }
}
