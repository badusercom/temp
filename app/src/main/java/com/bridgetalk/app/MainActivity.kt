package com.bridgetalk.app

import android.Manifest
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
import androidx.compose.foundation.shape.RoundedCornerShape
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

data class LanguageChoice(val code: String, val name: String, val nativeName: String)

val PARTNER_LANGUAGES = listOf(
    LanguageChoice("de", "German", "Deutsch"),
    LanguageChoice("sl", "Slovenian", "Slovenščina"),
    LanguageChoice("hu", "Hungarian", "Magyar"),
    LanguageChoice("cs", "Czech", "Čeština"),
    LanguageChoice("sk", "Slovak", "Slovenčina"),
    LanguageChoice("en", "English", "English")
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            BridgeTalkScreen()
        }
    }
}

@Composable
fun BridgeTalkScreen() {
    val context = LocalContext.current
    var selectedLang by remember { mutableStateOf(PARTNER_LANGUAGES.first()) }
    var showSettings by remember { mutableStateOf(false) }
    var isRunning by remember { mutableStateOf(false) }
    var statusToRu by remember { mutableStateOf("Standby") }
    var statusToPartner by remember { mutableStateOf("Standby") }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    val transcript = remember { mutableStateListOf<TranscriptLine>() }

    val bridge = remember {
        AudioBridgeManager(
            context = context,
            onStatus = { ch, st ->
                if (ch == "partner_to_ru") statusToRu = st else statusToPartner = st
            },
            onTranscript = { line ->
                val idx = transcript.indexOfFirst { it.id == line.id }
                if (idx >= 0) transcript[idx] = line else transcript.add(line)
            },
            onError = { err -> errorMsg = err }
        )
    }

    DisposableEffect(Unit) {
        onDispose { bridge.release() }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (granted[Manifest.permission.RECORD_AUDIO] == true) {
            bridge.start(selectedLang.code)
            isRunning = true
        } else {
            errorMsg = "Microphone permission is required."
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
            bridge.start(selectedLang.code)
            isRunning = true
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    val bg = Color(0xFF0B0F17)
    val cardBg = Color(0xFF141922)
    val border = Color(0x14FFFFFF)

    Scaffold(
        containerColor = bg,
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("BridgeTalk", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                OutlinedButton(onClick = { showSettings = true }) {
                    Text("Settings", color = Color.White)
                }
            }
        },
        bottomBar = {
            Box(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                Button(
                    onClick = {
                        if (isRunning) {
                            bridge.stop()
                            isRunning = false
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
                        if (isRunning) "Stop Live Interpreter" else "Start Live Interpreter",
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
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (errorMsg != null) {
                Text(errorMsg!!, color = Color(0xFFFCA5A5), fontSize = 13.sp)
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(cardBg, RoundedCornerShape(16.dp))
                    .border(1.dp, border, RoundedCornerShape(16.dp))
                    .padding(16.dp)
            ) {
                Text("To Headphones · Russian", color = Color.White, fontWeight = FontWeight.SemiBold)
                Text("Phone Mic (${selectedLang.nativeName}) -> Headphones · $statusToRu", color = Color(0xFF94A3B8), fontSize = 12.sp)
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(cardBg, RoundedCornerShape(16.dp))
                    .border(1.dp, border, RoundedCornerShape(16.dp))
                    .padding(16.dp)
            ) {
                Text("To Phone Speaker · ${selectedLang.name}", color = Color.White, fontWeight = FontWeight.SemiBold)
                Text("Headset Mic (Русский) -> Phone Speaker · $statusToPartner", color = Color(0xFF94A3B8), fontSize = 12.sp)
            }

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(cardBg, RoundedCornerShape(16.dp))
                    .border(1.dp, border, RoundedCornerShape(16.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(transcript, key = { it.id }) { item ->
                    Column {
                        Text(
                            if (item.channel == "partner_to_ru") "To Headphones (Russian)" else "To Speaker (${selectedLang.name})",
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

    if (showSettings) {
        AlertDialog(
            onDismissRequest = { showSettings = false },
            containerColor = cardBg,
            title = { Text("Settings", color = Color.White) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Conversation Language (paired with Russian)", color = Color(0xFF94A3B8), fontSize = 12.sp)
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
                                    bridge.switchPartnerLanguage(lang.code)
                                    showSettings = false
                                }
                                .padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("${lang.name} (${lang.nativeName})", color = Color.White)
                            if (active) Text("Selected", color = Color(0xFF60A5FA), fontSize = 12.sp)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showSettings = false }) {
                    Text("Close", color = Color(0xFF94A3B8))
                }
            }
        )
    }
}
