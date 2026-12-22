package com.facenative.android.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.facenative.android.core.*
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
private fun MoveDialog(title: String, close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = close, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(shape = MaterialTheme.shapes.extraLarge, color = FnSurface) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(title, style = MaterialTheme.typography.headlineSmall)
                content()
                TextButton(onClick = close, modifier = Modifier.align(Alignment.End)) { Text("Close") }
            }
        }
    }
}

@Composable
internal fun PickUpDialog(repo: FaceNativeRepository, initial: String, resumeCount: Int, close: () -> Unit) {
    val context = LocalContext.current
    var input by remember(initial) { mutableStateOf(initial) }
    var calls by remember { mutableStateOf<List<LiveCall>?>(null) }
    var loading by remember { mutableStateOf(true) }
    var refresh by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<LiveCall?>(null) }
    val signal by repo.pickupSignal.collectAsState()
    val registration by repo.registration.collectAsState()
    val auth by repo.authState.collectAsState()
    var showAddresses by remember(auth) { mutableStateOf(false) }
    var status by remember(auth) { mutableStateOf<Discovery?>(null) }
    var baseline by remember(auth) { mutableStateOf<Discovery?>(null) }
    var showDetails by remember { mutableStateOf(false) }
    var showLink by remember(initial) { mutableStateOf(initial.isNotEmpty()) }
    LaunchedEffect(refresh, signal, registration, auth, resumeCount) {
        loading = true
        while (true) {
            calls = repo.liveCalls()
            if (selected !in calls.orEmpty()) selected = null
            loading = false
            status = repo.discovery()
            delay(3000)
        }
    }
    val choice = selected
    if (choice != null) {
        MoveDialog("Join on this device?", { selected = null }) {
            Text(choice.peers.joinToString(", "))
            Text("Your microphone and camera start off. Keep your other device connected until you can hear the call here. Then leave on that device and unmute here.", color = FnTextSecondary)
            Button(enabled = !loading, onClick = { close(); repo.pickUpHere(choice) }, modifier = Modifier.fillMaxWidth()) {
                Text("Join muted")
            }
        }
        return
    }
    MoveDialog("Move a call here", close) {
        Text("Keep the original call open. This list updates automatically when FaceNative receives call events. It cannot query your iPhone directly.", color = FnTextSecondary)
        when {
            loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
            calls == null -> Text("Call list unavailable. Check your FaceNative connection.", color = FnAmber)
            calls.isNullOrEmpty() -> {
                val healthy = registration?.let { !it.failed && it.push == "ready" } == true
                Text(if (healthy) status?.explanation() ?: signal.emptyReason(registration)
                    else signal.emptyReason(registration), color = FnTextPrimary)
                val addresses = registeredAddresses((auth as? AuthUiState.Registered)?.handles.orEmpty())
                if (addresses.isNotEmpty()) {
                    Text("If only your iPhone rang, check whether the caller used an address registered here.", color = FnTextSecondary)
                    TextButton(onClick = { showAddresses = !showAddresses }) {
                        Text(if (showAddresses) "Hide addresses" else "Show registered addresses")
                    }
                    if (showAddresses) Text(addresses.joinToString("\n"))
                }
            }
            else -> calls.orEmpty().forEach { call ->
                FilledTonalButton(onClick = { selected = call }, modifier = Modifier.fillMaxWidth()) {
                    Text((if (call.video) "Video · " else "Audio · ") + call.peers.joinToString(", "))
                }
            }
        }
        OutlinedButton(onClick = { refresh++ }, enabled = !loading, modifier = Modifier.fillMaxWidth()) {
            Text("Recheck local calls")
        }
        HorizontalDivider()
        TextButton(onClick = { showDetails = !showDetails }) {
            Text(if (showDetails) "Hide call diagnostics" else "Call diagnostics")
        }
        if (showDetails) {
            status?.let { d ->
                Text(if (baseline == null) "Since listener start" else "Since reset")
                Text(d.summary(baseline))
                Text("Fresh snapshots ${d.snapshots}   Joinable ${d.ready}")
                TextButton(onClick = { baseline = d }) { Text("Reset counters") }
            } ?: Text("Waiting for listener status")
        }
        if (!showLink) {
            TextButton(onClick = { showLink = true }) { Text("Other joining options") }
            return@MoveDialog
        }
        Text("Have a FaceTime link?", style = MaterialTheme.typography.titleMedium)
        Text("Paste the link for the current call. You’ll join as a guest in your browser. Wait for admission before leaving the other device.", color = FnTextSecondary)
        OutlinedTextField(value = input, onValueChange = { input = it.take(2049); error = false },
            label = { Text("FaceTime link") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        val url = faceTimeLink(input)
        if (input.isNotBlank() && url == null) Text("Use a complete facetime.apple.com join link.", color = FnAmber)
        if (error) Text("Open the link in Chrome or Edge.", color = FnAmber)
        Button(onClick = {
            if (url != null) {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)
                if (runCatching { context.startActivity(intent) }.isSuccess) close() else error = true
            }
        }, enabled = url != null, modifier = Modifier.fillMaxWidth()) { Text("Open in browser") }
    }
}

private fun makeQr(link: String): Bitmap {
    val matrix = QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, 640, 640)
    val pixels = IntArray(matrix.width * matrix.height) { index ->
        if (matrix[index % matrix.width, index / matrix.width]) android.graphics.Color.BLACK
        else android.graphics.Color.WHITE
    }
    return Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
}

@Composable
internal fun MoveFromCall(repo: FaceNativeRepository, call: ActiveCallState, controlsShown: Boolean, inPipMode: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val guid = call.guid
    var open by remember(guid) { mutableStateOf(false) }
    var alternatives by remember(guid) { mutableStateOf(false) }
    var status by remember(guid) { mutableStateOf<Discovery?>(null) }
    var warning by remember(guid) { mutableStateOf<String?>(null) }
    var retrying by remember(guid) { mutableStateOf(false) }
    var retryStatus by remember(guid) { mutableStateOf<String?>(null) }
    LaunchedEffect(guid, call.isMuted, call.isCameraEnabled) {
        warning = null
        var previous: CallProgress? = null
        while (true) {
            val current = repo.discovery(guid)
            status = current
            warning = current?.media?.warning(previous, call.isCameraEnabled, call.isMuted)
            previous = current?.media
            delay(4000)
        }
    }
    var loading by remember(guid) { mutableStateOf(false) }
    var link by remember(guid) { mutableStateOf<String?>(null) }
    var failure by remember(guid) { mutableStateOf<String?>(null) }
    var confirmLeave by remember(guid) { mutableStateOf(false) }
    var guest by remember(guid) { mutableStateOf<JoinRequest?>(null) }
    var responding by remember(guid) { mutableStateOf(false) }
    LaunchedEffect(guid, link, responding) {
        if (link == null || responding) return@LaunchedEffect
        while (true) {
            guest = repo.pendingGuest(guid)
            delay(3000)
        }
    }
    // The invitation and the wait for a guest above must outlive a trip through picture in picture.
    if (inPipMode) return
    val issue = warning
    val notice = when {
        guest != null -> "Review join request"
        issue != null -> issue
        status?.sibling == true && !call.isPickup -> "Another device joined"
        call.isPickup && call.isMuted -> "Check audio before switching"
        else -> null
    }
    if (controlsShown || notice != null) {
        GlassButton(onClick = { open = true; confirmLeave = false }, label = "Move or check this call") {
            Text(
                notice ?: "Move call",
                color = if (notice != null) FnAmber else FnTextPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 13.dp)
            )
        }
    }
    if (!open) return
    val invite = link
    val request = guest
    val close = { open = false; confirmLeave = false }
    MoveDialog(if (confirmLeave) "Leave this device?" else "Move call", close) {
        if (confirmLeave) {
            Text("Only leave if you can hear the other person on the new device. Leaving too early could end the call.")
            Button(enabled = status?.sibling == true || invite != null,
                onClick = { close(); repo.endCall(guid) }, modifier = Modifier.fillMaxWidth()) { Text("Leave here") }
            OutlinedButton(onClick = { confirmLeave = false }, modifier = Modifier.fillMaxWidth()) { Text("Stay connected") }
        } else {
            if (request != null) {
                Text("Join request", style = MaterialTheme.typography.titleMedium)
                Text(request.name.take(60).ifBlank { "Unnamed guest" })
                Text("Names are unverified. Admit only the device you expect.", color = FnAmber)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    for (allow in listOf(false, true)) {
                        OutlinedButton(enabled = !responding, onClick = {
                            responding = true
                            scope.launch {
                                val ok = repo.answerGuest(guid, request.id, allow)
                                guest = null
                                responding = false
                                failure = if (ok) null else "Request expired or could not be answered."
                            }
                        }) { Text(if (allow) "Admit" else "Decline") }
                    }
                }
                HorizontalDivider()
            }
            Text("Switch to iPhone", style = MaterialTheme.typography.titleMedium)
            Text(if (status?.sibling == true)
                "A device on this account joined. Check that your iPhone can hear the other person and they can hear you before leaving here."
                else "Look for Join or Switch on your iPhone for this same call. If neither appears, stay here. FaceNative cannot start a transfer on your iPhone.",
                color = FnTextSecondary)
            warning?.let { Text(it, color = FnAmber) }
            status?.media?.let { m ->
                Text("Local media counters", style = MaterialTheme.typography.titleSmall)
                Text("Audio   in ${m.audioIn}   out ${m.audioOut}\nVideo   in ${m.videoIn}   out ${m.videoOut}\nSend errors   ${m.errors}")
                Text("Outgoing counts show local submissions. Confirm playback with the other person.", color = FnTextSecondary)
            }
            if (warning != null || retryStatus != null || retrying) {
                TextButton(enabled = !retrying, onClick = {
                    retrying = true
                    scope.launch {
                        retryStatus = if (repo.refreshMedia(guid))
                            "Stream settings refreshed. Check audio with the other person."
                        else "Could not refresh this call."
                        delay(4000)
                        retrying = false
                    }
                }) { Text(if (retrying) "Refreshing streams" else "Refresh media without redialing") }
                retryStatus?.let { Text(it, color = FnTextSecondary) }
            }
            if (!alternatives) {
                TextButton(onClick = { alternatives = true }) { Text("Other joining options") }
            } else if (invite == null) {
                Text("iPhone or Mac", style = MaterialTheme.typography.titleMedium)
                Text("Create a FaceTime invitation for this call. The call may show the link to its participants. Anyone with the link can request to join.", color = FnTextSecondary)
                Button(onClick = {
                    loading = true
                    failure = null
                    scope.launch {
                        link = repo.sessionLink(guid)
                        loading = false
                        if (link == null) failure = "Could not get a link for this call. Stay connected here."
                    }
                }, enabled = !loading, modifier = Modifier.fillMaxWidth()) {
                    Text(if (loading) "Getting link…" else "Get link and QR code")
                }
                Text("Another Android device", style = MaterialTheme.typography.titleMedium)
                Text("Open FaceNative with the same account and tap Move a call here. If the call is missing, use the link.", color = FnTextSecondary)
            } else {
                Text("Scan with your iPhone camera, or share the link privately with your other device.")
                val image by produceState<Bitmap?>(null, invite) {
                    value = withContext(Dispatchers.Default) { runCatching { makeQr(invite) }.getOrNull() }
                }
                image?.let {
                    Image(it.asImageBitmap(), "FaceTime invitation QR code",
                        Modifier.align(Alignment.CenterHorizontally).size(194.dp))
                }
                OutlinedButton(onClick = {
                    val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, invite)
                    runCatching { context.startActivity(Intent.createChooser(share, "Share privately")) }
                        .onFailure { failure = "No sharing app available." }
                }, modifier = Modifier.fillMaxWidth()) { Text("Share FaceTime link") }
            }
            failure?.let { Text(it, color = FnAmber) }
            Text("Keep this device connected until you hear the call on your other device.", color = FnTextSecondary)
            OutlinedButton(onClick = { confirmLeave = true },
                enabled = status?.sibling == true || invite != null, modifier = Modifier.fillMaxWidth()) {
                Text("I’m connected there")
            }
        }
    }
}
