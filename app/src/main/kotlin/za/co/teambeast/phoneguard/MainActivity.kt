package za.co.teambeast.phoneguard

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private var report by mutableStateOf<SecurityReport?>(null)
    private var isScanning by mutableStateOf(false)
    private var needsBluetoothRationale by mutableStateOf(false)
    private var pendingAutoWhatsApp by mutableStateOf(false)

    private val btPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        needsBluetoothRationale = !hasBluetoothPermission()
        runAudit()
    }

    private val panicPermLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        if (grants[Manifest.permission.ACCESS_FINE_LOCATION] == true || grants[Manifest.permission.CAMERA] == true) {
            pendingAutoWhatsApp = true
            PanicForegroundService.start(this)
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.decorView.filterTouchesWhenObscured = true

        val initialSettings = PanicContactsStore.load(this)
        applyScreenshotLock(initialSettings.blockScreenshots)
        needsBluetoothRationale = !hasBluetoothPermission()
        runAudit()

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFF00D4FF), onPrimary = Color(0xFF001018),
                    secondary = Color(0xFF00E676), tertiary = Color(0xFFFF9100),
                    error = Color(0xFFFF1744),
                    background = Color(0xFF07111C), onBackground = Color.White,
                    surface = Color(0xFF0D1B2A), onSurface = Color.White,
                    surfaceVariant = Color(0xFF13263A), onSurfaceVariant = Color(0xFFB9D6E8),
                    primaryContainer = Color(0xFF0E2920), onPrimaryContainer = Color.White,
                    secondaryContainer = Color(0xFF3A2A08), onSecondaryContainer = Color.White,
                    tertiaryContainer = Color(0xFF4A1014), onTertiaryContainer = Color.White,
                    errorContainer = Color(0xFF4A1014), onErrorContainer = Color.White
                )
            ) {
                val panicState by PanicForegroundService.state.collectAsStateWithLifecycle()
                var selectedTab by remember { mutableIntStateOf(0) }

                LaunchedEffect(panicState.liveUrl) {
                    val url = panicState.liveUrl
                    if (pendingAutoWhatsApp && url != null) {
                        pendingAutoWhatsApp = false
                        val firstWa = PanicContactsStore.load(this@MainActivity).whatsappNumbers.firstOrNull { it.isNotBlank() }
                        if (!firstWa.isNullOrBlank()) openWhatsAppAlert(firstWa, url)
                    }
                }

                Scaffold(
                    containerColor = Color(0xFF07111C),
                    topBar = {
                        TopAppBar(
                            colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFF0A1A2C), titleContentColor = Color.White),
                            title = { Text(if (selectedTab == 0) "TeamBeast Panic Shield" else "BEAST SCAN", fontWeight = FontWeight.Bold, color = Color(0xFF00D4FF)) },
                            actions = {
                                if (selectedTab == 1) {
                                    OutlinedButton(onClick = ::runAudit, enabled = !isScanning, modifier = Modifier.padding(end = 12.dp)) {
                                        Text(if (isScanning) "Scanning..." else "RE-SCAN", color = Color(0xFF00D4FF), fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        )
                    },
                    bottomBar = {
                        NavigationBar(containerColor = Color(0xFF0A1A2C)) {
                            NavigationBarItem(
                                selected = selectedTab == 0,
                                onClick = { selectedTab = 0 },
                                colors = NavigationBarItemDefaults.colors(selectedIconColor = Color.White, selectedTextColor = Color(0xFFFF5252), unselectedIconColor = Color(0xFF8FB8CC), unselectedTextColor = Color(0xFF8FB8CC), indicatorColor = Color(0xFF4A1014)),
                                icon = { Text("SOS", fontWeight = FontWeight.Bold) },
                                label = { Text("Panic Shield") }
                            )
                            NavigationBarItem(
                                selected = selectedTab == 1,
                                onClick = { selectedTab = 1 },
                                colors = NavigationBarItemDefaults.colors(selectedIconColor = Color.White, selectedTextColor = Color(0xFF00D4FF), unselectedIconColor = Color(0xFF8FB8CC), unselectedTextColor = Color(0xFF8FB8CC), indicatorColor = Color(0xFF0E3A4A)),
                                icon = { Text("SCAN", fontWeight = FontWeight.Bold) },
                                label = { Text("Security Audit") }
                            )
                        }
                    }
                ) { padding ->
                    if (selectedTab == 0) {
                        PanicScreen(
                            modifier = Modifier.padding(padding),
                            panicState = panicState,
                            initialSettings = initialSettings,
                            onSaveSettings = { s ->
                                PanicContactsStore.save(this, s)
                                applyScreenshotLock(s.blockScreenshots)
                            },
                            onTriggerPanic = ::triggerPanicWithPermissions,
                            onStopPanic = { PanicForegroundService.stop(this) },
                            onSendWhatsApp = ::openWhatsAppAlert,
                            onShareEverywhere = ::shareEverywhere
                        )
                    } else {
                        SecurityScreen(
                            modifier = Modifier.padding(padding),
                            report = report,
                            isScanning = isScanning,
                            showBluetoothCard = needsBluetoothRationale,
                            onRequestBluetoothPermission = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) btPermLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
                            },
                            onOpenAppSettings = ::openAppInfo,
                            onOpenAction = ::openSystemAction,
                            onShareSummary = ::shareDiagnosticSummary
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (report != null && !isScanning) {
            needsBluetoothRationale = !hasBluetoothPermission()
            runAudit()
        }
    }

    private fun applyScreenshotLock(block: Boolean) {
        if (block) window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    private fun runAudit() {
        isScanning = true
        lifecycleScope.launch {
            report = SecurityAuditor(applicationContext).audit()
            isScanning = false
        }
    }

    private fun hasBluetoothPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun triggerPanicWithPermissions() {
        val needed = buildList {
            add(Manifest.permission.CAMERA)
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }
        panicPermLauncher.launch(needed.toTypedArray())
    }

    private fun openWhatsAppAlert(rawNumber: String, liveUrl: String) {
        val phone = PanicContactsStore.normalizeZaPhone(rawNumber)
        val msg = Uri.encode("EMERGENCY PANIC! Watch my live camera & location now: $liveUrl")
        startActivitySafe(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$phone?text=$msg")))
    }

    private fun shareEverywhere(liveUrl: String) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "EMERGENCY PANIC! Live location & camera: $liveUrl")
        }
        startActivity(Intent.createChooser(send, "Share emergency alert"))
    }

    private fun shareDiagnosticSummary() {
        val current = report ?: return
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "TeamBeast Guard Field-Test Summary")
            putExtra(Intent.EXTRA_TEXT, DiagnosticExporter.buildForDevice(applicationContext, current))
        }
        startActivity(Intent.createChooser(send, "Send diagnostic summary"))
    }

    private fun openAppInfo(packageName: String) {
        startActivitySafe(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }

    private fun openSystemAction(action: FindingAction) {
        val intent = when (action) {
            FindingAction.OPEN_ACCESSIBILITY_SETTINGS -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            FindingAction.OPEN_SECURITY_SETTINGS -> Intent(Settings.ACTION_SECURITY_SETTINGS)
            FindingAction.OPEN_BLUETOOTH_SETTINGS -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            FindingAction.OPEN_NETWORK_SETTINGS -> Intent(Settings.ACTION_WIRELESS_SETTINGS)
            FindingAction.OPEN_DEVELOPER_SETTINGS -> Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
        }
        startActivitySafe(intent)
    }

    private fun startActivitySafe(intent: Intent) {
        runCatching { startActivity(intent) }.onFailure { runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) } }
    }
}

@Composable
private fun PanicScreen(
    modifier: Modifier = Modifier,
    panicState: PanicRuntimeState,
    initialSettings: PanicSettings,
    onSaveSettings: (PanicSettings) -> Unit,
    onTriggerPanic: () -> Unit,
    onStopPanic: () -> Unit,
    onSendWhatsApp: (String, String) -> Unit,
    onShareEverywhere: (String) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val hasCam = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    val waInputs = remember { mutableStateListOf(*Array(3) { initialSettings.whatsappNumbers.getOrElse(it) { "" } }) }
    val tgInputs = remember { mutableStateListOf(*Array(3) { initialSettings.telegramChatIds.getOrElse(it) { "" } }) }
    var blockScreenshots by remember { mutableStateOf(initialSettings.blockScreenshots) }
    var saved by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = if (panicState.isActive) Color(0xFF4A1014) else Color(0xFF0E2920)),
                border = BorderStroke(1.dp, if (panicState.isActive) Color(0xFFFF1744) else Color(0xFF00E676))
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = if (panicState.isActive) "PANIC ACTIVE • STREAMING" else "SHIELD ARMED • READY",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = panicState.statusNote + if (panicState.isActive) " (Frames: ${panicState.framesSent})" else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFD7EFE4)
                    )
                }
            }
        }

        if (hasCam && !panicState.isActive) {
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    val previewView = remember { PreviewView(context) }
                    DisposableEffect(lifecycleOwner) {
                        val future = ProcessCameraProvider.getInstance(context)
                        future.addListener({
                            runCatching {
                                val provider = future.get()
                                val preview = Preview.Builder().build().apply { surfaceProvider = previewView.surfaceProvider }
                                provider.unbindAll()
                                provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview)
                            }
                        }, ContextCompat.getMainExecutor(context))
                        onDispose { runCatching { ProcessCameraProvider.getInstance(context).get().unbindAll() } }
                    }
                    AndroidView(factory = { previewView }, modifier = Modifier.fillMaxWidth().height(200.dp))
                }
            }
        }

        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Block Screenshots", style = MaterialTheme.typography.bodyLarge)
                Switch(checked = blockScreenshots, onCheckedChange = {
                    blockScreenshots = it
                    onSaveSettings(PanicSettings(waInputs.toList(), tgInputs.toList(), it))
                })
            }
        }

        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    modifier = Modifier.weight(1f),
                    onClick = {
                        onSaveSettings(PanicSettings(waInputs.toList(), tgInputs.toList(), blockScreenshots))
                        saved = true
                    }
                ) { Text(if (saved) "SAVED ✓" else "SAVE") }

                if (!panicState.isActive) {
                    Button(
                        modifier = Modifier.weight(2f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB71C1C)),
                        onClick = {
                            onSaveSettings(PanicSettings(waInputs.toList(), tgInputs.toList(), blockScreenshots))
                            onTriggerPanic()
                        }
                    ) { Text("PANIC", fontWeight = FontWeight.Bold, color = Color.White) }
                } else {
                    Button(
                        modifier = Modifier.weight(2f),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF37474F)),
                        onClick = onStopPanic
                    ) { Text("STOP PANIC", fontWeight = FontWeight.Bold, color = Color.White) }
                }
            }
        }

        if (panicState.liveUrl != null) {
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Live Feed Ready", fontWeight = FontWeight.Bold)
                        Text(panicState.liveUrl, style = MaterialTheme.typography.bodySmall)
                        waInputs.forEachIndexed { idx, num ->
                            if (num.isNotBlank()) {
                                OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = { onSendWhatsApp(num, panicState.liveUrl) }) {
                                    Text("Send WhatsApp #${idx + 1} (${PanicContactsStore.normalizeZaPhone(num)})")
                                }
                            }
                        }
                        Button(modifier = Modifier.fillMaxWidth(), onClick = { onShareEverywhere(panicState.liveUrl) }) {
                            Text("Share via SMS / Nearby / Other Apps")
                        }
                    }
                }
            }
        }

        item {
            Text("3 WhatsApp Contacts (SA 083... or 27...)", fontWeight = FontWeight.SemiBold)
            Spacer(modifier = Modifier.height(6.dp))
            (0 until 3).forEach { i ->
                OutlinedTextField(
                    value = waInputs[i],
                    onValueChange = { waInputs[i] = it; saved = false },
                    label = { Text("WhatsApp Contact ${i + 1}") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                )
            }
        }

        item {
            Text("3 Telegram Chat IDs (Automatic Alerts)", fontWeight = FontWeight.SemiBold)
            Text("Contacts tap /start on your Telegram bot once to get their numeric Chat ID.", style = MaterialTheme.typography.bodySmall)
            Spacer(modifier = Modifier.height(6.dp))
            (0 until 3).forEach { i ->
                OutlinedTextField(
                    value = tgInputs[i],
                    onValueChange = { tgInputs[i] = it; saved = false },
                    label = { Text("Telegram Chat ID ${i + 1}") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SecurityScreen(
    modifier: Modifier = Modifier,
    report: SecurityReport?,
    isScanning: Boolean,
    showBluetoothCard: Boolean,
    onRequestBluetoothPermission: () -> Unit,
    onOpenAppSettings: (String) -> Unit,
    onOpenAction: (FindingAction) -> Unit,
    onShareSummary: () -> Unit
) {
    LazyColumn(modifier = modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (isScanning) item { LinearProgressIndicator(modifier = Modifier.fillMaxWidth()) }
        if (report != null) {
            item {
                val bg = when (report.level) {
                    SecurityReport.Level.SECURE -> MaterialTheme.colorScheme.primaryContainer
                    SecurityReport.Level.CAUTION -> MaterialTheme.colorScheme.secondaryContainer
                    SecurityReport.Level.AT_RISK -> MaterialTheme.colorScheme.tertiaryContainer
                    SecurityReport.Level.COMPROMISED -> MaterialTheme.colorScheme.errorContainer
                }
                Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = bg), border = BorderStroke(1.dp, Color(0xFF00D4FF))) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text(report.level.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                            Text("${report.score}/100", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(report.level.subtitle, style = MaterialTheme.typography.bodyMedium)
                        Spacer(modifier = Modifier.height(10.dp))
                        OutlinedButton(onClick = onShareSummary) { Text("Share Redacted Test Summary") }
                    }
                }
            }
        }
        if (showBluetoothCard) {
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text("Optional: Enable Bluetooth Posture Check", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Spacer(modifier = Modifier.height(4.dp))
                        Text("Used solely on-device to check Bluetooth discoverability and paired devices.", style = MaterialTheme.typography.bodySmall)
                        Spacer(modifier = Modifier.height(8.dp))
                        Button(onClick = onRequestBluetoothPermission) { Text("Enable Bluetooth Check") }
                    }
                }
            }
        }
        val findings = report?.findings.orEmpty()
        items(findings, key = { it.id }) { f ->
            val sevColor = when (f.severity.label.uppercase()) {
                "HIGH", "CRITICAL" -> Color(0xFFFF1744)
                "MEDIUM" -> Color(0xFFFF9100)
                else -> Color(0xFF00D4FF)
            }
            var showAllApps by remember(f.id) { mutableStateOf(false) }
            Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color(0xFF0D1B2A)), border = BorderStroke(1.dp, sevColor)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Surface(color = sevColor, shape = MaterialTheme.shapes.small) {
                        Text(f.severity.label.uppercase(), modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color.Black)
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(f.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(f.detail, style = MaterialTheme.typography.bodyMedium)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text("Recommended: ${f.remediation}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (f.flaggedApps.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        val visibleApps = if (showAllApps) f.flaggedApps else f.flaggedApps.take(8)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            visibleApps.forEach { app ->
                                AssistChip(onClick = { onOpenAppSettings(app.packageName) }, label = {
                                    Column {
                                        Text(app.appName, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(app.packageName, fontSize = 10.sp, color = Color(0xFF8FB8CC), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                })
                            }
                        }
                        if (f.flaggedApps.size > 8) {
                            OutlinedButton(onClick = { showAllApps = !showAllApps }) {
                                Text(if (showAllApps) "Show less" else "Show all ${f.flaggedApps.size} apps", color = Color(0xFF00D4FF))
                            }
                        }
                    }
                    f.notes.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
                    if (f.action != null) {
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedButton(onClick = { onOpenAction(f.action) }) { Text("Open Android Settings") }
                    }
                }
            }
        }
        item {
            Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                Text(
                    "Privacy & Limits: Security audit runs 100% locally on your device. Live camera & GPS stream only when you press PANIC.",
                    modifier = Modifier.padding(14.dp),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}
