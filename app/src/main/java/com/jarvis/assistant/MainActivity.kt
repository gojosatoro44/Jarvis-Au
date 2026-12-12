package com.jarvis.assistant

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jarvis.assistant.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.ai.JarvisPlanResult
import com.jarvis.assistant.voice.JarvisVoiceService
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {

    private var voiceService by mutableStateOf<JarvisVoiceService?>(null)
    private var serviceBound = false

    private val emptyLogs = MutableStateFlow(listOf("Starting JARVIS..."))
    private val emptyBool = MutableStateFlow(false)
    private val emptyText = MutableStateFlow("")
    private val emptyStatus = MutableStateFlow("Starting...")
    private val emptyPending = MutableStateFlow<JarvisPlanResult?>(null)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            voiceService = (service as JarvisVoiceService.LocalBinder).getService()
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            voiceService = null
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results[Manifest.permission.RECORD_AUDIO] != true) {
            Toast.makeText(this, "JARVIS needs the microphone permission to listen", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }
        startJarvisService()
    }

    private fun startJarvisService() {
        try {
            startForegroundService(Intent(this, JarvisVoiceService::class.java))
            if (!serviceBound) {
                serviceBound = bindService(
                    Intent(this, JarvisVoiceService::class.java), connection, Context.BIND_AUTO_CREATE
                )
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Could not start JARVIS: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val requiredPermissions = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.SEND_SMS,
            Manifest.permission.READ_CONTACTS
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requiredPermissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(requiredPermissions.toTypedArray())

        setContent {
            JarvisHudScreen()
        }
    }

    override fun onDestroy() {
        if (serviceBound) {
            runCatching { unbindService(connection) }
            serviceBound = false
        }
        super.onDestroy()
    }

    @Composable
    private fun JarvisHudScreen() {
        val svc = voiceService
        val logs by (svc?.logsFlow ?: emptyLogs).collectAsState()
        val online by (svc?.onlineFlow ?: emptyBool).collectAsState()
        val hindi by (svc?.hindiFlow ?: emptyBool).collectAsState()
        val heard by (svc?.transcriptFlow ?: emptyText).collectAsState()
        val status by (svc?.statusFlow ?: emptyStatus).collectAsState()
        val pending by (svc?.pendingFlow ?: emptyPending).collectAsState()

        var commandInput by remember { mutableStateOf("") }
        var wakeRequired by remember { mutableStateOf(false) }
        var crashText by remember {
            mutableStateOf(
                getSharedPreferences("jarvis_crash", MODE_PRIVATE).getString("last", null)
            )
        }
        val accessibilityReady = JarvisAccessibilityService.instance != null

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF070B12))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("JARVIS", color = Color(0xFF38BDF8), fontSize = 24.sp, fontWeight = FontWeight.Bold)
                TextButton(onClick = { svc?.setHindi(!hindi) }) {
                    Text(if (hindi) "Language: Hindi" else "Language: English", color = Color(0xFFE2E8F0))
                }
            }

            crashText?.let { report ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF3B1218)),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("JARVIS closed unexpectedly last time. Details:", color = Color(0xFFFCA5A5), fontSize = 12.sp)
                        Text(report.take(500), color = Color(0xFFFECACA), fontSize = 10.sp)
                        TextButton(onClick = {
                            getSharedPreferences("jarvis_crash", MODE_PRIVATE).edit().clear().apply()
                            crashText = null
                        }) { Text("Dismiss") }
                    }
                }
            }

            if (!accessibilityReady) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF162032)),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Enable Universal App Control", color = Color(0xFFFBBF24), fontSize = 13.sp)
                        Button(onClick = {
                            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        }) {
                            Text("Enable")
                        }
                    }
                }
            }

            Box(
                modifier = Modifier.fillMaxWidth().height(90.dp),
                contentAlignment = Alignment.Center
            ) {
                ArcReactorCore()
            }

            // One tap: go online and keep listening in the background
            Button(
                onClick = {
                    val s = voiceService
                    if (s == null) {
                        Toast.makeText(this@MainActivity, "JARVIS is still starting...", Toast.LENGTH_SHORT).show()
                    } else {
                        s.setOnlineMode(!online)
                    }
                },
                modifier = Modifier.fillMaxWidth().height(56.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (online) Color(0xFF16A34A) else Color(0xFF6D4FA8)
                )
            ) {
                Text(
                    if (online) "ONLINE LISTENING: ON  (tap to stop)" else "TAP TO START ONLINE LISTENING",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            Text(status, color = Color(0xFF94A3B8), fontSize = 12.sp, maxLines = 2)
            if (heard.isNotBlank()) {
                Text("Heard: $heard", color = Color(0xFF64748B), fontSize = 12.sp, maxLines = 1)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        val info = voiceService?.cycleVoice(hindi) ?: "Voice not ready"
                        Toast.makeText(this@MainActivity, info, Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.weight(1f)
                ) { Text("Change voice", fontSize = 12.sp) }

                OutlinedButton(
                    onClick = {
                        wakeRequired = !wakeRequired
                        voiceService?.wakeWordRequired = wakeRequired
                    },
                    modifier = Modifier.weight(1f)
                ) { Text(if (wakeRequired) "Wake: say Jarvis" else "Wake: always on", fontSize = 12.sp) }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) },
                    modifier = Modifier.weight(1f)
                ) { Text("Notifications", fontSize = 12.sp) }

                OutlinedButton(
                    onClick = {
                        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = Uri.parse("package:$packageName")
                        }
                        startActivity(intent)
                    },
                    modifier = Modifier.weight(1f)
                ) { Text("Keep Awake", fontSize = 12.sp) }

                OutlinedButton(
                    onClick = {
                        startActivity(
                            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                        )
                    },
                    modifier = Modifier.weight(1f)
                ) { Text("Over apps", fontSize = 12.sp) }
            }

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .border(1.dp, Color(0x2238BDF8), RoundedCornerShape(14.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(logs) { line ->
                    Text(line, color = Color(0xFFCBD5E1), fontSize = 13.sp)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = commandInput,
                    onValueChange = { commandInput = it },
                    placeholder = { Text("Ask JARVIS in English or Hindi...") },
                    modifier = Modifier.weight(1f),
                    singleLine = true
                )
                Button(onClick = {
                    val cmd = commandInput.trim()
                    if (cmd.isNotEmpty()) {
                        commandInput = ""
                        voiceService?.handleCommand(cmd)
                    }
                }) {
                    Text("Send")
                }
            }
        }

        pending?.let { plan ->
            AlertDialog(
                onDismissRequest = { voiceService?.confirmPending(false) },
                title = { Text("Confirm Action") },
                text = { Text(plan.confirmationPrompt.ifBlank { plan.spokenReply }) },
                confirmButton = {
                    Button(onClick = { voiceService?.confirmPending(true) }) { Text("Confirm") }
                },
                dismissButton = {
                    TextButton(onClick = { voiceService?.confirmPending(false) }) { Text("Cancel") }
                }
            )
        }
    }

    @Composable
    private fun ArcReactorCore() {
        val infiniteTransition = rememberInfiniteTransition(label = "reactor")
        val angle by infiniteTransition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(9000, easing = LinearEasing)),
            label = "angle"
        )
        Canvas(modifier = Modifier.size(84.dp)) {
            val center = Offset(size.width / 2f, size.height / 2f)
            drawCircle(
                color = Color(0xFF0EA5E9),
                radius = size.minDimension * 0.45f,
                center = center,
                style = Stroke(width = 3f)
            )
            drawArc(
                color = Color(0xFF38BDF8),
                startAngle = angle,
                sweepAngle = 110f,
                useCenter = false,
                style = Stroke(width = 7f, cap = StrokeCap.Round)
            )
            drawArc(
                color = Color(0xFF7DD3FC),
                startAngle = -angle * 1.4f,
                sweepAngle = 75f,
                useCenter = false,
                style = Stroke(width = 4f, cap = StrokeCap.Round)
            )
            drawCircle(
                color = Color(0x3338BDF8),
                radius = size.minDimension * 0.22f,
                center = center
            )
        }
    }
}
