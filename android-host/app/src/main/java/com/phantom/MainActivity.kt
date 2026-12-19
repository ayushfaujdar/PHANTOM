package com.phantom

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import com.phantom.auth.AuthService
import com.phantom.auth.ClientSession
import com.phantom.auth.LoginSecurityState
import com.phantom.auth.PairingCode
import com.phantom.auth.PasswordChangeResult
import com.phantom.auth.PasswordHasher
import com.phantom.auth.QrCode
import com.phantom.auth.TotpConfirmResult
import com.phantom.auth.TotpEnrollment
import com.phantom.database.FileRootEntity
import com.phantom.search.IndexingState
import com.phantom.search.ModelState
import com.phantom.server.PhantomServer
import com.phantom.server.PhantomService
import com.phantom.ui.PhantomTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * On-phone control panel.
 *
 * Phase 1: start/stop the server, show the dashboard URL.
 * Phase 2: pair new browsers (QR code + 6-digit code), approve or deny
 * pairing requests, list paired sessions, revoke all sessions.
 * Phase 3: grant photo access for the Gallery, grant folders for the
 * File Manager, and revoke folder grants.
 * Phase 4: download the Smart Search model and build the search index.
 * Phase 5: set the remote-login password, enrol a TOTP second factor,
 * and manage backup codes (Remote login card).
 * Everything else lives in the React dashboard (opened from the laptop).
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            PhantomTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    ControlPanel(
                        onStart = { startPhantomService() },
                        onStop = { stopPhantomService() },
                    )
                }
            }
        }
    }

    private fun startPhantomService() {
        val intent = Intent(this, PhantomService::class.java)
            .setAction(PhantomService.ACTION_START)
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopPhantomService() {
        val intent = Intent(this, PhantomService::class.java)
            .setAction(PhantomService.ACTION_STOP)
        startService(intent)
    }
}

@Composable
private fun ControlPanel(
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    val context = LocalContext.current
    val authService = remember {
        (context.applicationContext as PhantomApp).authService
    }
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    var running by remember { mutableStateOf(PhantomService.isRunning) }
    var tailscaleIp by remember { mutableStateOf(NetworkUtils.getTailscaleIpv4()) }
    var lanIp by remember { mutableStateOf(NetworkUtils.getWifiLanIpv4()) }
    var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }
    var pairingCode by remember { mutableStateOf<PairingCode?>(null) }
    var pairingQr by remember { mutableStateOf<Bitmap?>(null) }
    val pendingPairings by authService.pendingPairings.collectAsState()
    var sessions by remember { mutableStateOf<List<ClientSession>>(emptyList()) }
    var showRevokeConfirm by remember { mutableStateOf(false) }
    // Phase 3: photo permission state and SAF granted folders.
    var photoState by remember { mutableStateOf(readPhotoState(context)) }
    var fileRoots by remember { mutableStateOf<List<FileRootEntity>>(emptyList()) }
    var folderToRevoke by remember { mutableStateOf<FileRootEntity?>(null) }
    // Phase 4: Smart Search model + index state.
    val app = remember { context.applicationContext as PhantomApp }
    val modelManager = remember { app.modelManager }
    val searchIndexer = remember { app.searchIndexer }
    val modelState by modelManager.state.collectAsState()
    val indexingState by searchIndexer.state.collectAsState()
    var showDeleteModelConfirm by remember { mutableStateOf(false) }

    fun refreshSessions() {
        scope.launch { sessions = authService.listActiveSessions() }
    }

    fun refreshIndexCounts() {
        scope.launch { searchIndexer.refreshCounts() }
    }

    fun refreshRoots() {
        scope.launch {
            val db = (context.applicationContext as PhantomApp).database
            fileRoots = try {
                withContext(Dispatchers.IO) { db.fileRootDao().getAll() }
            } catch (_: Exception) {
                emptyList()
            }
        }
    }

    // Refresh status, addresses and sessions while the screen is visible.
    // Sessions and folder grants refresh every 5 s (a Room query every
    // second would be waste); the photo permission state is a cheap
    // check, so it refreshes every second.
    LaunchedEffect(Unit) {
        refreshSessions()
        refreshRoots()
        refreshIndexCounts()
        var tick = 0
        while (true) {
            running = PhantomService.isRunning
            tailscaleIp = NetworkUtils.getTailscaleIpv4()
            lanIp = NetworkUtils.getWifiLanIpv4()
            nowMillis = System.currentTimeMillis()
            photoState = readPhotoState(context)
            if (pairingCode != null && pairingCode!!.expiresAt <= nowMillis) {
                pairingCode = null
                pairingQr = null
            }
            if (tick % 5 == 0) {
                refreshSessions()
                refreshRoots()
                refreshIndexCounts()
            }
            tick++
            delay(1_000)
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        // Start either way: without the permission the service still runs,
        // only its persistent notification stays hidden (Android 13+).
        onStart()
    }

    // Phase 3: photo permission (Gallery) and the SAF folder picker
    // (File Manager). The photo request asks for images + videos; on
    // Android 14+ the system dialog itself offers "selected photos",
    // which the Gallery reports as limited access.
    val photoPermissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
        )
    } else {
        @Suppress("DEPRECATION")
        arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }
    val photoPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        photoState = readPhotoState(context)
    }

    fun grantFolder(uri: Uri) {
        scope.launch {
            val db = (context.applicationContext as PhantomApp).database
            try {
                // Persist the grant across restarts (without this the
                // permission dies with the process).
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            } catch (_: SecurityException) {
                // The picker already returned the URI, so this should
                // not happen; without the persisted grant the folder
                // would stop working after a restart, so do not store it.
                return@launch
            }
            val displayName = DocumentFile.fromTreeUri(context, uri)?.name
                ?: uri.lastPathSegment?.substringAfter(':')
                ?: "Folder"
            withContext(Dispatchers.IO) {
                val existing = db.fileRootDao().getByUri(uri.toString())
                db.fileRootDao().insert(
                    FileRootEntity(
                        id = existing?.id ?: 0,
                        uri = uri.toString(),
                        displayName = displayName,
                        grantedAt = System.currentTimeMillis(),
                    ),
                )
            }
            refreshRoots()
        }
    }

    val folderPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) grantFolder(uri)
    }

    fun revokeFolder(root: FileRootEntity) {
        scope.launch {
            val db = (context.applicationContext as PhantomApp).database
            try {
                context.contentResolver.releasePersistableUriPermission(
                    Uri.parse(root.uri),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            } catch (_: SecurityException) {
                // Already revoked in system settings; just drop the row.
            }
            withContext(Dispatchers.IO) { db.fileRootDao().deleteById(root.id) }
            refreshRoots()
        }
    }

    // Connect address: the Tailscale address first, the Wi-Fi LAN address
    // as a fallback. Never a cellular/CGNAT address (Phase 2 fix).
    val connectIp = tailscaleIp ?: lanIp
    val dashboardUrl = connectIp?.let { "http://$it:${PhantomServer.DEFAULT_PORT}" }
    val viaTailscale = tailscaleIp != null

    fun startPairing() {
        scope.launch {
            val code = authService.createPairingCode()
            pairingCode = code
            val ip = NetworkUtils.getTailscaleIpv4() ?: NetworkUtils.getWifiLanIpv4()
            val payload = ip?.let {
                "http://$it:${PhantomServer.DEFAULT_PORT}/?pair=${code.code}"
            }
            pairingQr = withContext(Dispatchers.Default) {
                payload?.let { QrCode.generateBitmap(it) }
            }
        }
    }

    fun cancelPairing() {
        val code = pairingCode ?: return
        scope.launch { authService.cancelPairingCode(code.pairingId) }
        pairingCode = null
        pairingQr = null
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.Top,
    ) {
        Text(
            text = "PHANTOM",
            fontSize = 28.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Text(
            text = "Your phone. Your data. Your private ecosystem.",
            fontSize = 14.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(24.dp))

        // --- Server ---

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
            ),
        ) {
            Column(modifier = Modifier.padding(20.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(running = running)
                    Text(
                        text = if (running) "Server running" else "Server stopped",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(start = 12.dp),
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = if (running) {
                        "Dashboard and API are live on port " +
                            "${PhantomServer.DEFAULT_PORT}."
                    } else {
                        "Start the server to open the dashboard from " +
                            "your laptop."
                    },
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(16.dp))
                if (running) {
                    OutlinedButton(
                        onClick = onStop,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Stop server")
                    }
                } else {
                    Button(
                        onClick = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                ContextCompat.checkSelfPermission(
                                    context,
                                    Manifest.permission.POST_NOTIFICATIONS,
                                ) != PackageManager.PERMISSION_GRANTED
                            ) {
                                notificationPermissionLauncher.launch(
                                    Manifest.permission.POST_NOTIFICATIONS,
                                )
                            } else {
                                onStart()
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Start server")
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // --- Dashboard address ---

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
            ),
        ) {
            Column(modifier = Modifier.padding(20.dp)) {
                Text(
                    text = "Dashboard",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(8.dp))
                if (dashboardUrl != null) {
                    Text(
                        text = if (viaTailscale) {
                            "Open this address in your laptop browser " +
                                "(Tailscale must be connected on both devices):"
                        } else {
                            "Tailscale is not connected, so this is the " +
                                "same-Wi-Fi address (laptop must be on the " +
                                "same Wi-Fi network):"
                        },
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = dashboardUrl,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedButton(
                        onClick = { clipboard.setText(AnnotatedString(dashboardUrl)) },
                    ) {
                        Text("Copy address")
                    }
                } else {
                    Text(
                        text = "No usable address yet. Connect Tailscale " +
                            "or join a Wi-Fi network, then this screen shows " +
                            "the dashboard address.",
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // --- Pair a new browser ---

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
            ),
        ) {
            Column(modifier = Modifier.padding(20.dp)) {
                Text(
                    text = "Pair a new browser",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(8.dp))
                val code = pairingCode
                if (!running) {
                    Text(
                        text = "Start the server first — pairing needs " +
                            "the server running.",
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (code == null) {
                    Text(
                        text = "Show a QR code and a 6-digit code. Scan " +
                            "the QR code with another device's camera, or " +
                            "type the code into the dashboard's login " +
                            "screen — then approve the pairing here.",
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Button(
                        onClick = { startPairing() },
                        enabled = connectIp != null,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Pair new device")
                    }
                    if (connectIp == null) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "No dashboard address is available yet, " +
                                "so a QR code cannot be generated.",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    val qr = pairingQr
                    if (qr != null) {
                        Image(
                            bitmap = qr.asImageBitmap(),
                            contentDescription = "QR code for pairing a browser",
                            modifier = Modifier
                                .size(220.dp)
                                .align(Alignment.CenterHorizontally),
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                    Text(
                        text = "Or type this code on the laptop:",
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.CenterHorizontally),
                    )
                    Text(
                        text = code.code,
                        fontSize = 32.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 8.sp,
                        modifier = Modifier.align(Alignment.CenterHorizontally),
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Expires in " +
                            formatCountdown(code.expiresAt - nowMillis),
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.CenterHorizontally),
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    OutlinedButton(
                        onClick = { cancelPairing() },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Cancel pairing code")
                    }
                }
            }
        }

        // --- Pending approvals ---

        if (pendingPairings.isNotEmpty()) {
            Spacer(modifier = Modifier.height(16.dp))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            ) {
                Column(modifier = Modifier.padding(20.dp)) {
                    Text(
                        text = "Pairing request",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    pendingPairings.forEach { request ->
                        Text(
                            text = request.clientLabel,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "Requested ${formatAgo(request.requestedAt, nowMillis)} · " +
                                "expires in ${formatCountdown(request.expiresAt - nowMillis)}",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Button(
                                onClick = {
                                    scope.launch {
                                        authService.approvePairing(request.pairingId)
                                        refreshSessions()
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Approve")
                            }
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        authService.denyPairing(request.pairingId)
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Deny")
                            }
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // --- Paired browsers / sessions ---

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
            ),
        ) {
            Column(modifier = Modifier.padding(20.dp)) {
                Text(
                    text = "Paired browsers",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(8.dp))
                if (sessions.isEmpty()) {
                    Text(
                        text = "No browsers are paired yet. Pair one from " +
                            "the section above.",
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    sessions.forEach { session ->
                        Text(
                            text = session.clientLabel,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "Created ${formatTime(session.createdAt)} · " +
                                "Last seen ${formatAgo(session.lastSeenAt, nowMillis)} · " +
                                "Expires ${formatTime(session.expiresAt)}",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = when (session.createdVia) {
                                "login" -> "Signed in with password"
                                "backup_code" -> "Signed in with a backup code"
                                else -> "Paired from the phone"
                            } + (session.createdFromIp?.let { " · From $it" } ?: ""),
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                    }
                    OutlinedButton(
                        onClick = { showRevokeConfirm = true },
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Revoke all sessions")
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // --- Remote login (Phase 5): password + authenticator ---

        RemoteLoginCard(
            authService = authService,
            scope = scope,
            clipboard = clipboard,
            nowMillis = nowMillis,
            onSessionsChanged = { refreshSessions() },
        )

        Spacer(modifier = Modifier.height(16.dp))

        // --- Photos & files (Phase 3) ---

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
            ),
        ) {
            Column(modifier = Modifier.padding(20.dp)) {
                Text(
                    text = "Photos",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(8.dp))
                when (photoState) {
                    PhotoState.FULL -> Text(
                        text = "Full photo access granted — the Gallery " +
                            "on your laptop can see all your photos and videos.",
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    PhotoState.LIMITED -> {
                        Text(
                            text = "Limited access — only the photos you " +
                                "selected are visible in the Gallery. Tap " +
                                "below to choose more photos.",
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        OutlinedButton(
                            onClick = { photoPermissionLauncher.launch(photoPermissions) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Choose more photos")
                        }
                    }
                    PhotoState.DENIED -> {
                        Text(
                            text = "Photo access is not granted, so the " +
                                "Gallery on your laptop is empty. Grant " +
                                "access to browse your photos and videos " +
                                "from the dashboard.",
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Button(
                            onClick = { photoPermissionLauncher.launch(photoPermissions) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Grant photo access")
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
            ),
        ) {
            Column(modifier = Modifier.padding(20.dp)) {
                Text(
                    text = "Folders",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Folders you grant here appear in the File " +
                        "Manager on your laptop. Only granted folders are " +
                        "reachable — nothing else on the phone is shared.",
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(12.dp))
                if (fileRoots.isEmpty()) {
                    Text(
                        text = "No folders granted yet.",
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    fileRoots.forEach { root ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = root.displayName,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = { folderToRevoke = root },
                            ) {
                                Text(
                                    "Revoke",
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
                Button(
                    onClick = { folderPickerLauncher.launch(null) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Add folder")
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // --- Smart Search (Phase 4) ---

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface,
            ),
        ) {
            Column(modifier = Modifier.padding(20.dp)) {
                Text(
                    text = "Smart Search",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Describe a photo in words on the dashboard " +
                        "and PHANTOM finds it on this phone — the search " +
                        "runs entirely on-device, nothing is sent anywhere.",
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(12.dp))
                when (val state = modelState) {
                    ModelState.NotDownloaded -> {
                        Text(
                            text = "The search model (about 65 MB, " +
                                "MobileCLIP-S0) is not downloaded yet. It " +
                                "downloads once from Hugging Face and is " +
                                "verified with a checksum before use.",
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Button(
                            onClick = { modelManager.startDownload() },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Download search model (~65 MB)")
                        }
                    }
                    is ModelState.Downloading -> {
                        Text(
                            text = "Downloading the search model… " +
                                "${(state.progress * 100).toInt()}% " +
                                "(${(state.downloadedBytes / 1_048_576)} MB " +
                                "of 65 MB). Keep the app open until it " +
                                "finishes.",
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        LinearProgressIndicator(
                            progress = { state.progress },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        OutlinedButton(
                            onClick = {
                                scope.launch { modelManager.cancelDownload() }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Cancel download")
                        }
                    }
                    is ModelState.Failed -> {
                        Text(
                            text = "The model could not be downloaded or " +
                                "loaded: ${state.message}",
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Button(
                            onClick = { modelManager.startDownload() },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Retry download")
                        }
                    }
                    ModelState.Ready -> {
                        Text(
                            text = "Search model ready.",
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        when (val index = indexingState) {
                            is IndexingState.Idle -> {
                                Text(
                                    text = if (index.total == 0) {
                                        "No photos found to index."
                                    } else if (index.indexed == 0) {
                                        "No photos indexed yet — build the " +
                                            "index to search ${index.total} " +
                                            "photos. It takes a few minutes " +
                                            "for a large library and can be " +
                                            "paused any time."
                                    } else if (index.indexed < index.total) {
                                        "${index.indexed} of ${index.total} " +
                                            "photos indexed. Build the index " +
                                            "to cover the rest."
                                    } else {
                                        "All ${index.total} photos indexed — " +
                                            "search is ready on the dashboard."
                                    },
                                    fontSize = 14.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(modifier = Modifier.height(12.dp))
                                val canIndex = running &&
                                    photoState != PhotoState.DENIED &&
                                    index.total > 0 &&
                                    index.indexed < index.total
                                Button(
                                    onClick = {
                                        val intent = Intent(
                                            context,
                                            PhantomService::class.java,
                                        ).setAction(
                                            PhantomService.ACTION_START_INDEXING,
                                        )
                                        context.startService(intent)
                                    },
                                    enabled = canIndex,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text("Build search index")
                                }
                                if (!running) {
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text(
                                        text = "Start the server first — " +
                                            "indexing runs inside it.",
                                        fontSize = 13.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                } else if (photoState == PhotoState.DENIED) {
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text(
                                        text = "Grant photo access first " +
                                            "(Photos section above).",
                                        fontSize = 13.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            is IndexingState.Indexing -> {
                                Text(
                                    text = "Indexing photos… " +
                                        "${index.indexed} of ${index.total}. " +
                                        "Progress is saved as it goes, so " +
                                        "you can cancel and resume later.",
                                    fontSize = 14.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                LinearProgressIndicator(
                                    progress = {
                                        if (index.total > 0) {
                                            index.indexed.toFloat() / index.total
                                        } else {
                                            0f
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Spacer(modifier = Modifier.height(12.dp))
                                OutlinedButton(
                                    onClick = {
                                        val intent = Intent(
                                            context,
                                            PhantomService::class.java,
                                        ).setAction(
                                            PhantomService.ACTION_STOP_INDEXING,
                                        )
                                        context.startService(intent)
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text("Pause indexing")
                                }
                            }
                            is IndexingState.Completed -> {
                                Text(
                                    text = "Index complete: ${index.indexed} " +
                                        "of ${index.total} photos indexed." +
                                        if (index.skipped > 0) {
                                            " ${index.skipped} photos could " +
                                                "not be read and were skipped."
                                        } else {
                                            ""
                                        },
                                    fontSize = 14.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            is IndexingState.Cancelled -> {
                                Text(
                                    text = "Indexing paused at " +
                                        "${index.indexed} of ${index.total} " +
                                        "photos. Your progress is saved.",
                                    fontSize = 14.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(modifier = Modifier.height(12.dp))
                                Button(
                                    onClick = {
                                        val intent = Intent(
                                            context,
                                            PhantomService::class.java,
                                        ).setAction(
                                            PhantomService.ACTION_START_INDEXING,
                                        )
                                        context.startService(intent)
                                    },
                                    enabled = running,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text("Resume indexing")
                                }
                            }
                            is IndexingState.Failed -> {
                                Text(
                                    text = "Indexing failed: ${index.message}",
                                    fontSize = 14.sp,
                                    color = MaterialTheme.colorScheme.error,
                                )
                                Spacer(modifier = Modifier.height(12.dp))
                                Button(
                                    onClick = {
                                        val intent = Intent(
                                            context,
                                            PhantomService::class.java,
                                        ).setAction(
                                            PhantomService.ACTION_START_INDEXING,
                                        )
                                        context.startService(intent)
                                    },
                                    enabled = running,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text("Retry indexing")
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(12.dp))
                        TextButton(
                            onClick = { showDeleteModelConfirm = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                "Delete model (frees ~65 MB)",
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = "Version ${BuildConfig.VERSION_NAME} · Phase 5: " +
                "Password + authenticator login.",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(8.dp))
    }

    if (showRevokeConfirm) {
        AlertDialog(
            onDismissRequest = { showRevokeConfirm = false },
            title = { Text("Revoke all sessions?") },
            text = {
                Text(
                    "Every browser will be signed out and must log in " +
                        "or pair again. Use this if a laptop is lost or you " +
                        "no longer trust a browser.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRevokeConfirm = false
                        scope.launch {
                            authService.revokeAllSessions()
                            refreshSessions()
                        }
                    },
                ) {
                    Text("Revoke all")
                }
            },
            dismissButton = {
                TextButton(onClick = { showRevokeConfirm = false }) {
                    Text("Cancel")
                }
            },
        )
    }

    val rootToRevoke = folderToRevoke
    if (rootToRevoke != null) {
        AlertDialog(
            onDismissRequest = { folderToRevoke = null },
            title = { Text("Revoke access to \"${rootToRevoke.displayName}\"?") },
            text = {
                Text(
                    "The File Manager on your laptop will no longer see " +
                        "this folder. The files themselves are not touched — " +
                        "you can grant the folder again any time.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        folderToRevoke = null
                        revokeFolder(rootToRevoke)
                    },
                ) {
                    Text("Revoke")
                }
            },
            dismissButton = {
                TextButton(onClick = { folderToRevoke = null }) {
                    Text("Cancel")
                }
            },
        )
    }

    if (showDeleteModelConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteModelConfirm = false },
            title = { Text("Delete the search model?") },
            text = {
                Text(
                    "The ~65 MB model files are removed and Smart Search " +
                        "stops working until you download them again. " +
                        "Your search index is kept, so after a re-download " +
                        "you do not need to rebuild it.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteModelConfirm = false
                        scope.launch {
                            app.dropEmbedder()
                            modelManager.deleteModel()
                        }
                    },
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteModelConfirm = false }) {
                    Text("Cancel")
                }
            },
        )
    }
}

/** Photo permission state for the Gallery (Phase 3). */
private enum class PhotoState {
    /** Full media access (or legacy storage permission). */
    FULL,

    /** Android 14+ partial access — only selected photos are visible. */
    LIMITED,

    /** No photo access granted. */
    DENIED,
}

/** Reads the current photo permission state (cheap check, no I/O). */
private fun readPhotoState(context: android.content.Context): PhotoState {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        val images = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_MEDIA_IMAGES,
        ) == PackageManager.PERMISSION_GRANTED
        val videos = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_MEDIA_VIDEO,
        ) == PackageManager.PERMISSION_GRANTED
        if (images && videos) {
            PhotoState.FULL
        } else if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            PhotoState.LIMITED
        } else if (images || videos) {
            // One type granted (set in system settings): the Gallery
            // shows what it can; treat as full rather than inventing
            // a fourth state — the server filters by type anyway.
            PhotoState.FULL
        } else {
            PhotoState.DENIED
        }
    } else {
        @Suppress("DEPRECATION")
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_EXTERNAL_STORAGE,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) PhotoState.FULL else PhotoState.DENIED
    }
}

@Composable
private fun StatusDot(running: Boolean) {
    val color = if (running) {
        androidx.compose.ui.graphics.Color(0xFF34D399)
    } else {
        androidx.compose.ui.graphics.Color(0xFF6B6B76)
    }
    androidx.compose.foundation.Canvas(modifier = Modifier.size(12.dp)) {
        drawCircle(color = color)
    }
}

private fun formatTime(millis: Long): String =
    SimpleDateFormat("d MMM yyyy, HH:mm", Locale.getDefault()).format(Date(millis))

private fun formatAgo(millis: Long, now: Long): String {
    val seconds = maxOf(0, (now - millis) / 1000)
    return when {
        seconds < 60 -> "${seconds}s ago"
        seconds < 3600 -> "${seconds / 60}m ago"
        seconds < 86400 -> "${seconds / 3600}h ago"
        else -> "${seconds / 86400}d ago"
    }
}

private fun formatCountdown(remainingMillis: Long): String {
    val seconds = maxOf(0, remainingMillis / 1000)
    return "${seconds / 60}:${"%02d".format(seconds % 60)}"
}

/**
 * Remote login (Phase 5): the password + TOTP second factor that let
 * any browser log in without touching the phone. Everything here runs
 * on the phone — there is deliberately no remote API for setting a
 * password, enrolling 2FA, or resetting it. The password is the
 * owner's own; PHANTOM never invents one, and remote login refuses
 * to work until one is set here.
 *
 * Crypto-heavy calls (PBKDF2 hashing) run on Dispatchers.Default so
 * the UI thread never stalls on a ~100 ms hash.
 */
@Composable
private fun RemoteLoginCard(
    authService: AuthService,
    scope: CoroutineScope,
    clipboard: ClipboardManager,
    nowMillis: Long,
    onSessionsChanged: () -> Unit,
) {
    var state by remember { mutableStateOf<LoginSecurityState?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }

    // Password set / change form.
    var newPassword by remember { mutableStateOf("") }
    var confirmPassword by remember { mutableStateOf("") }
    var currentPassword by remember { mutableStateOf("") }
    var showChangeForm by remember { mutableStateOf(false) }

    // 2FA enrollment.
    var enrollment by remember { mutableStateOf<TotpEnrollment?>(null) }
    var enrollmentQr by remember { mutableStateOf<Bitmap?>(null) }
    var confirmCode by remember { mutableStateOf("") }
    // Backup codes, shown once after enrollment or regeneration.
    var freshBackupCodes by remember { mutableStateOf<List<String>?>(null) }

    // Password-confirmed destructive actions (dialog).
    var pendingAction by remember { mutableStateOf<PendingLoginAction?>(null) }
    var actionPassword by remember { mutableStateOf("") }

    fun refresh() {
        scope.launch { state = authService.getLoginSecurityState() }
    }

    // Reload every 5 s: the last-login line changes on remote logins.
    LaunchedEffect(nowMillis / 5_000) { refresh() }

    fun setPassword() {
        val password = newPassword
        busy = true
        error = null
        notice = null
        scope.launch {
            val result = withContext(Dispatchers.Default) {
                authService.setPassword(password)
            }
            when (result) {
                PasswordChangeResult.Ok -> {
                    notice = "Password set. Remote login is now available."
                    newPassword = ""
                    confirmPassword = ""
                    refresh()
                }
                is PasswordChangeResult.TooWeak ->
                    error = result.strength.guidance.firstOrNull()
                        ?: "That password is too short — use at least 12 characters."
                PasswordChangeResult.AlreadySet ->
                    error = "A password is already set. Use Change password instead."
                else -> error = "Could not set the password. Try again."
            }
            busy = false
        }
    }

    fun changePassword() {
        val current = currentPassword
        val next = newPassword
        busy = true
        error = null
        notice = null
        scope.launch {
            val result = withContext(Dispatchers.Default) {
                authService.changePassword(current, next)
            }
            when (result) {
                PasswordChangeResult.Ok -> {
                    notice = "Password changed. Every browser was signed out."
                    currentPassword = ""
                    newPassword = ""
                    confirmPassword = ""
                    showChangeForm = false
                    refresh()
                    onSessionsChanged()
                }
                PasswordChangeResult.WrongCurrentPassword ->
                    error = "The current password is not correct."
                is PasswordChangeResult.TooWeak ->
                    error = result.strength.guidance.firstOrNull()
                        ?: "The new password is too short — use at least 12 characters."
                else -> error = "Could not change the password. Try again."
            }
            busy = false
        }
    }

    fun beginEnrollment() {
        busy = true
        error = null
        notice = null
        scope.launch {
            val result = authService.beginTotpEnrollment()
            if (result == null) {
                error = "Set a password first, or 2FA is already on."
                busy = false
                return@launch
            }
            enrollment = result
            enrollmentQr = withContext(Dispatchers.Default) {
                QrCode.generateBitmap(result.otpauthUri)
            }
            busy = false
        }
    }

    fun cancelEnrollment() {
        scope.launch { authService.cancelTotpEnrollment() }
        enrollment = null
        enrollmentQr = null
        confirmCode = ""
        error = null
    }

    fun confirmEnrollment() {
        val code = confirmCode
        busy = true
        error = null
        notice = null
        scope.launch {
            val result = withContext(Dispatchers.Default) {
                authService.confirmTotpEnrollment(code)
            }
            when (result) {
                is TotpConfirmResult.Enabled -> {
                    freshBackupCodes = result.backupCodes
                    enrollment = null
                    enrollmentQr = null
                    confirmCode = ""
                    notice = "Two-factor authentication is on. " +
                        "Save the backup codes below — they are shown once."
                    refresh()
                }
                TotpConfirmResult.InvalidCode ->
                    error = "That code didn't work — check the 6 digits in " +
                        "your authenticator app and try again."
                TotpConfirmResult.NoEnrollmentInProgress -> {
                    enrollment = null
                    error = "That setup expired. Start it again."
                }
            }
            busy = false
        }
    }

    fun runPendingAction() {
        val action = pendingAction ?: return
        val password = actionPassword
        busy = true
        error = null
        notice = null
        scope.launch {
            when (action) {
                PendingLoginAction.REGENERATE_CODES -> {
                    val codes = withContext(Dispatchers.Default) {
                        authService.regenerateBackupCodes(password)
                    }
                    if (codes == null) {
                        error = "The password is not correct."
                    } else {
                        freshBackupCodes = codes
                        notice = "New backup codes — the old ones no longer " +
                            "work. Save these; they are shown once."
                        refresh()
                    }
                }
                PendingLoginAction.RESET_2FA -> {
                    val ok = withContext(Dispatchers.Default) {
                        authService.resetTotp(password)
                    }
                    if (!ok) {
                        error = "The password is not correct."
                    } else {
                        notice = "Two-factor authentication is off. " +
                            "Every browser was signed out."
                        refresh()
                        onSessionsChanged()
                    }
                }
            }
            pendingAction = null
            actionPassword = ""
            busy = false
        }
    }

    val currentState = state
    val strength = PasswordHasher.evaluate(newPassword)
    val passwordsMatch = newPassword.isNotEmpty() && newPassword == confirmPassword

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            Text(
                text = "Remote login",
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Log in from any browser with a password — plus a " +
                    "6-digit code from an authenticator app when 2FA is on. " +
                    "No approval on the phone is needed at login.",
                fontSize = 14.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (currentState == null) {
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = "Loading…",
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                // Last login, from the credentials row.
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = if (currentState.lastLoginAt != null) {
                        "Last login: ${formatTime(currentState.lastLoginAt)}" +
                            (currentState.lastLoginIp?.let { " from $it" } ?: "")
                    } else {
                        "No logins yet."
                    },
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (!currentState.passwordSet) {
                    // --- First-time password setup ---
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = "No login password is set yet — remote login " +
                            "can't work until you set one here.",
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    PasswordField(
                        value = newPassword,
                        onValueChange = { newPassword = it },
                        label = "New password",
                        enabled = !busy,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    PasswordField(
                        value = confirmPassword,
                        onValueChange = { confirmPassword = it },
                        label = "Confirm password",
                        enabled = !busy,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    PasswordChecklist(password = newPassword)
                    if (confirmPassword.isNotEmpty() && !passwordsMatch) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "The passwords don't match.",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = { setPassword() },
                        enabled = strength.meetsMinimum && passwordsMatch && !busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (busy) "Setting…" else "Set password")
                    }
                } else {
                    // --- Password is set ---
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "Password set ✓",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    if (!showChangeForm) {
                        Spacer(modifier = Modifier.height(8.dp))
                        TextButton(onClick = { showChangeForm = true }) {
                            Text("Change password")
                        }
                    } else {
                        Spacer(modifier = Modifier.height(12.dp))
                        PasswordField(
                            value = currentPassword,
                            onValueChange = { currentPassword = it },
                            label = "Current password",
                            enabled = !busy,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        PasswordField(
                            value = newPassword,
                            onValueChange = { newPassword = it },
                            label = "New password",
                            enabled = !busy,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        PasswordField(
                            value = confirmPassword,
                            onValueChange = { confirmPassword = it },
                            label = "Confirm new password",
                            enabled = !busy,
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        PasswordChecklist(password = newPassword)
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Changing the password signs out every browser.",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Row {
                            Button(
                                onClick = { changePassword() },
                                enabled = currentPassword.isNotEmpty() &&
                                    strength.meetsMinimum && passwordsMatch && !busy,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(if (busy) "Changing…" else "Change password")
                            }
                            Spacer(modifier = Modifier.padding(4.dp))
                            OutlinedButton(
                                onClick = {
                                    showChangeForm = false
                                    currentPassword = ""
                                    newPassword = ""
                                    confirmPassword = ""
                                    error = null
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Cancel")
                            }
                        }
                    }

                    // --- 2FA ---
                    Spacer(modifier = Modifier.height(16.dp))
                    if (!currentState.totpEnabled && enrollment == null) {
                        Text(
                            text = "Two-factor authentication is off. Turn it " +
                                "on so a stolen password alone can't log in.",
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Button(
                            onClick = { beginEnrollment() },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(if (busy) "Starting…" else "Set up authenticator")
                        }
                    }
                    val enrolling = enrollment
                    if (enrolling != null) {
                        Text(
                            text = "Scan this code with your authenticator " +
                                "app (Google Authenticator, Authy, 1Password, …):",
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        val qr = enrollmentQr
                        if (qr != null) {
                            Image(
                                bitmap = qr.asImageBitmap(),
                                contentDescription = "QR code for the authenticator app",
                                modifier = Modifier.size(220.dp),
                            )
                        } else {
                            Text(
                                text = "Generating QR code…",
                                fontSize = 14.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "Or enter this code by hand:",
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = enrolling.manualCode,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = {
                                clipboard.setText(AnnotatedString(enrolling.manualCode))
                            },
                        ) {
                            Text("Copy manual code")
                        }
                        Spacer(modifier = Modifier.height(16.dp))
                        OutlinedTextField(
                            value = confirmCode,
                            onValueChange = {
                                confirmCode = it.filter { ch -> ch.isDigit() }.take(6)
                            },
                            label = { Text("6-digit code from the app") },
                            singleLine = true,
                            enabled = !busy,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Number,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Row {
                            Button(
                                onClick = { confirmEnrollment() },
                                enabled = confirmCode.length == 6 && !busy,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(if (busy) "Checking…" else "Confirm")
                            }
                            Spacer(modifier = Modifier.padding(4.dp))
                            OutlinedButton(
                                onClick = { cancelEnrollment() },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Cancel")
                            }
                        }
                    }
                    if (currentState.totpEnabled) {
                        Text(
                            text = "Two-factor authentication is on ✓",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Backup codes left: ${currentState.backupCodesRemaining}",
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Row {
                            OutlinedButton(
                                onClick = {
                                    pendingAction = PendingLoginAction.REGENERATE_CODES
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("New backup codes")
                            }
                            Spacer(modifier = Modifier.padding(4.dp))
                            OutlinedButton(
                                onClick = {
                                    pendingAction = PendingLoginAction.RESET_2FA
                                },
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error,
                                ),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Reset 2FA")
                            }
                        }
                    }
                }

                // --- Backup codes, shown once ---
                val codes = freshBackupCodes
                if (codes != null) {
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = "Backup codes — save these now",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Each code signs in once, if you ever lose " +
                            "your authenticator. They are shown only here — " +
                            "PHANTOM can't show them again.",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    codes.forEach { code ->
                        Text(text = code, fontSize = 15.sp)
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Row {
                        OutlinedButton(
                            onClick = {
                                clipboard.setText(
                                    AnnotatedString(codes.joinToString("\n")),
                                )
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Copy all")
                        }
                        Spacer(modifier = Modifier.padding(4.dp))
                        Button(
                            onClick = { freshBackupCodes = null },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("I've saved these")
                        }
                    }
                }

                val errorText = error
                if (errorText != null) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = errorText,
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                val noticeText = notice
                if (noticeText != null) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = noticeText,
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    val action = pendingAction
    if (action != null) {
        AlertDialog(
            onDismissRequest = {
                pendingAction = null
                actionPassword = ""
            },
            title = {
                Text(
                    when (action) {
                        PendingLoginAction.REGENERATE_CODES -> "New backup codes?"
                        PendingLoginAction.RESET_2FA -> "Reset two-factor authentication?"
                    },
                )
            },
            text = {
                Column {
                    Text(
                        when (action) {
                            PendingLoginAction.REGENERATE_CODES ->
                                "The old backup codes stop working. Save the " +
                                    "new ones when they appear."
                            PendingLoginAction.RESET_2FA ->
                                "2FA turns off, the backup codes are cleared, " +
                                    "and every browser is signed out. You can " +
                                    "set it up again afterwards."
                        },
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    PasswordField(
                        value = actionPassword,
                        onValueChange = { actionPassword = it },
                        label = "Login password",
                        enabled = !busy,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { runPendingAction() },
                    enabled = actionPassword.isNotEmpty() && !busy,
                ) {
                    Text(
                        when (action) {
                            PendingLoginAction.REGENERATE_CODES -> "Generate"
                            PendingLoginAction.RESET_2FA -> "Reset 2FA"
                        },
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        pendingAction = null
                        actionPassword = ""
                    },
                ) {
                    Text("Cancel")
                }
            },
        )
    }
}

/** Which password-confirmed action the dialog is asking about. */
private enum class PendingLoginAction {
    REGENERATE_CODES,
    RESET_2FA,
}

/** A password field with a text Show/Hide toggle (no icon dependency). */
@Composable
private fun PasswordField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    enabled: Boolean,
) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        enabled = enabled,
        visualTransformation = if (visible) {
            VisualTransformation.None
        } else {
            PasswordVisualTransformation()
        },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = {
            TextButton(onClick = { visible = !visible }) {
                Text(if (visible) "Hide" else "Show")
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

/**
 * Live strength checklist for a password being typed. Only the length
 * is a gate — the rest is guidance, so a long passphrase of plain
 * words is never rejected for lacking a symbol.
 */
@Composable
private fun PasswordChecklist(password: String) {
    val strength = PasswordHasher.evaluate(password)
    val rows = listOf(
        "At least 12 characters (required)" to strength.meetsMinimum,
        "Uppercase letter" to strength.hasUpper,
        "Lowercase letter" to strength.hasLower,
        "Number" to strength.hasDigit,
        "Symbol (!@#…)" to strength.hasSymbol,
    )
    Column {
        Text(
            text = "Longer is stronger — a passphrase of plain words works too.",
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(6.dp))
        rows.forEach { (label, met) ->
            Text(
                text = (if (met) "✓ " else "· ") + label,
                fontSize = 13.sp,
                color = if (met) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}
