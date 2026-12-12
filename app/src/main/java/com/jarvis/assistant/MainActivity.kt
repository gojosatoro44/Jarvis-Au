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
import com.jarvis.assistant.actions.PhoneActionExecutor
import com.jarvis.assistant.ai.JarvisBrain
import com.jarvis.assistant.ai.JarvisPlanResult
import com.jarvis.assistant.voice.JarvisVoiceService
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private var voiceService by mutableStateOf<JarvisVoiceService?>(null)
    private lateinit var executor: PhoneActionExecutor
    private lateinit var brain: JarvisBrain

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
        if (results[Manifest.permission.RECORD_AUDIO] != true) return@registerForActivityResult
        startForegroundService(Intent(this, JarvisVoiceService::class.java))
        bindService(Intent(this, JarvisVoiceService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        executor = PhoneActionExecutor(this)
        brain = JarvisBrain(this, executor)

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

    @Composable
    private fun JarvisHudScreen() {
        val scope = rememberCoroutineScope()
        var commandInput by remember { mutableStateOf("") }
        var hindiMode by remember { mutableStateOf(false) }
        var logs by remember { mutableStateOf(listOf("JARVIS Core initialized. Say 'Jarvis' or type a command.")) }
        var pendingPlan by remember { mutableStateOf<JarvisPlanResult?>(null) }
        val accessibilityReady = JarvisAccessibilityService.instance != null

        LaunchedEffect(voiceService) {
            voiceService?.onCommandRecognized = { spoken ->
                scope.launch {
                    logs = listOf("You: $spoken") + logs
                    val plan = brain.processCommand(spoken)
                    logs = listOf("JARVIS: ${plan.spokenReply}") + logs
                    voiceService?.speak(plan.spokenReply, hindiMode)
                    if (plan.requiresConfirmation) {
                        pendingPlan = plan
                    } else if (plan.steps.isNotEmpty()) {
                        brain.executeSteps(plan.steps)
                    }
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF070B12))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("JARVIS", color = Color(0xFF38BDF8), fontSize = 24.sp, fontWeight = FontWeight.Bold)
                TextButton(onClick = {
                    hindiMode = !hindiMode
                    voiceService?.switchLanguageModel(hindiMode)
                }) {
                    Text(if (hindiMode) "Voice: Hindi" else "Voice: English", color = Color(0xFFE2E8F0))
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
                modifier = Modifier.fillMaxWidth().height(180.dp),
                contentAlignment = Alignment.Center
            ) {
                ArcReactorCore()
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
                        scope.launch {
                            logs = listOf("You: $cmd") + logs
                            val plan = brain.processCommand(cmd)
                            logs = listOf("JARVIS: ${plan.spokenReply}") + logs
                            voiceService?.speak(plan.spokenReply, hindiMode)
                            if (plan.requiresConfirmation) {
                                pendingPlan = plan
                            } else if (plan.steps.isNotEmpty()) {
                                brain.executeSteps(plan.steps)
                            }
                        }
                    }
                }) {
                    Text("Send")
                }
            }
        }

        pendingPlan?.let { plan ->
            AlertDialog(
                onDismissRequest = { pendingPlan = null },
                title = { Text("Confirm Action") },
                text = { Text(plan.confirmationPrompt.ifBlank { plan.spokenReply }) },
                confirmButton = {
                    Button(onClick = {
                        val approved = plan
                        pendingPlan = null
                        scope.launch { brain.executeSteps(approved.steps) }
                    }) { Text("Confirm") }
                },
                dismissButton = {
                    TextButton(onClick = { pendingPlan = null }) { Text("Cancel") }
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
        Canvas(modifier = Modifier.size(156.dp)) {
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
