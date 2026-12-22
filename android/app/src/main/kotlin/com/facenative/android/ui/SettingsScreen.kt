package com.facenative.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.PhoneInTalk
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.facenative.android.core.AuthUiState
import com.facenative.android.core.CallScreenOrientation
import com.facenative.android.core.CameraOrientationMode
import com.facenative.android.core.LEGACY_BRIDGE
import com.facenative.android.core.OrientationSettings
import com.facenative.android.core.RegistrationStatus
import com.facenative.android.core.RelayCheck
import com.facenative.android.core.bridgeOrigin
import com.facenative.android.core.displayHandle
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date

private val CodeKeyboard = KeyboardOptions(
    capitalization = KeyboardCapitalization.None,
    autoCorrectEnabled = false,
    keyboardType = KeyboardType.Password
)

@Composable
fun SettingsScreen(
    authState: AuthUiState,
    registration: RegistrationStatus?,
    relayCheck: RelayCheck,
    onCheckRelay: () -> Unit,
    onRetryRenewal: () -> Unit,
    onConfigureRelay: (host: String, code: String, token: String) -> Unit,
    onSignInApple: (email: String, password: String) -> Unit,
    onSubmitTwoFactor: (code: String) -> Unit,
    onRetryRegister: () -> Unit,
    onStartLoopback: (isVideo: Boolean, incoming: Boolean) -> Unit,
    orientationSettings: OrientationSettings,
    onSelectScreenOrientation: (CallScreenOrientation) -> Unit,
    onSelectCameraOrientation: (CameraOrientationMode) -> Unit,
    historySize: Int,
    onClearHistory: () -> Unit,
    insets: PaddingValues
) {
    var recover by remember(authState) { mutableStateOf(false) }
    val pairedError = authState is AuthUiState.Error && registration != null
    val registered = authState is AuthUiState.Registered

    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier
                .widthIn(max = 640.dp)
                .fillMaxWidth()
                .padding(insets)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(28.dp)
        ) {
            LargeTitle(if (registered) "Settings" else "Set Up FaceNative")
            AccountStatus(authState)

            if (registered) {
                RegistrationCard(registration, relayCheck, onCheckRelay, onRetryRenewal)
            } else if (pairedError) {
                Text(
                    "Your relay pairing is saved. Check the iPhone connection and try again.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = FnAmber,
                    modifier = Modifier.padding(horizontal = 18.dp)
                )
            } else if (authState is AuthUiState.Unconfigured || authState is AuthUiState.Error) {
                RelayForm(relayCheck, onConfigureRelay)
            }

            if (recover || pairedError || authState is AuthUiState.RelayConfigured ||
                authState is AuthUiState.SigningIn ||
                authState is AuthUiState.NeedsTwoFactor ||
                (authState is AuthUiState.Error && relayCheck.reachable != false)
            ) {
                SignInForm(
                    authState = authState,
                    returning = registration != null,
                    onSignIn = onSignInApple,
                    onSubmitCode = onSubmitTwoFactor,
                    onRetryRegister = onRetryRegister
                )
            } else if (registered) {
                Group { GroupRow("Sign In Again", color = FnBlue, onClick = { recover = true }) }
            }

            Group(
                "Call Orientation",
                "Choose how the call screen turns, and the angle your camera is sent at. Auto suits most tablets and phones."
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Call screen", style = MaterialTheme.typography.bodyMedium, color = FnTextSecondary)
                    Segmented(
                        CallScreenOrientation.entries.map { it.label },
                        orientationSettings.screen.ordinal,
                        { onSelectScreenOrientation(CallScreenOrientation.entries[it]) },
                        Modifier.fillMaxWidth()
                    )
                    Text(
                        "Outgoing camera",
                        style = MaterialTheme.typography.bodyMedium,
                        color = FnTextSecondary,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                    Segmented(
                        CameraOrientationMode.entries.map { it.label },
                        orientationSettings.camera.ordinal,
                        { onSelectCameraOrientation(CameraOrientationMode.entries[it]) },
                        Modifier.fillMaxWidth()
                    )
                }
            }

            if (historySize > 0) ClearHistory(historySize, onClearHistory)

            Group(
                "Test Calls",
                "These stay on this device and check the camera, microphone, codecs and ringing without an iPhone."
            ) {
                GroupRow("Video loopback", icon = Icons.Rounded.Videocam, onClick = { onStartLoopback(true, false) })
                RowDivider(56.dp)
                GroupRow("Simulate an incoming call", icon = Icons.Rounded.PhoneInTalk, onClick = { onStartLoopback(false, true) })
            }
        }
    }
}

@Composable
private fun ClearHistory(size: Int, onClear: () -> Unit) {
    var asking by remember { mutableStateOf(false) }
    Group("Call History", "Kept only on this device. Names and favourites are not removed.") {
        GroupRow(
            "Clear Call History",
            detail = if (size == 1) "1 call" else "$size calls",
            icon = Icons.Rounded.Delete,
            color = FnRed,
            onClick = { asking = true }
        )
    }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text("Clear call history?") },
            text = { Text("This removes every call in the list from this device. It cannot be undone.") },
            confirmButton = {
                TextButton(onClick = { asking = false; onClear() }) { Text("Clear", color = FnRed) }
            },
            dismissButton = { TextButton(onClick = { asking = false }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun RelayForm(check: RelayCheck, onConfigure: (String, String, String) -> Unit) {
    var host by remember { mutableStateOf(LEGACY_BRIDGE) }
    var code by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    val bridgeOk = bridgeOrigin(host) != null
    Group(
        "1. Connect your iPhone relay",
        "The legacy iPhone relay connects through Beeper’s bridge. Only continue if you trust the bridge above. " +
            "Use the relay’s registration code here. Your Apple password belongs in the next step."
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            FnField(
                host, { host = it }, "HTTPS bridge address",
                isError = !bridgeOk,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Uri
                ),
                trailing = if (host.isEmpty()) null else {
                    {
                        IconButton(onClick = { host = "" }) {
                            Icon(Icons.Rounded.Close, "Clear bridge address", tint = FnTextSecondary)
                        }
                    }
                }
            )
            if (!bridgeOk) {
                Text(
                    "Enter one address like https://name.example, with nothing after it.",
                    style = MaterialTheme.typography.bodySmall, color = FnRed
                )
            }
            FnField(
                code, { code = it }, "Registration code",
                visualTransformation = PasswordVisualTransformation(), keyboardOptions = CodeKeyboard
            )
            FnField(
                token, { token = it }, "Bridge access token, if required",
                visualTransformation = PasswordVisualTransformation(), keyboardOptions = CodeKeyboard
            )
            PillButton(
                if (check.checking) "Checking bridge…" else "Connect Relay",
                { onConfigure(host, code, token) },
                Modifier.fillMaxWidth(),
                fill = FnBlueFill,
                enabled = bridgeOk && code.isNotBlank() && !check.checking
            )
        }
    }
}

@Composable
private fun SignInForm(
    authState: AuthUiState,
    returning: Boolean,
    onSignIn: (String, String) -> Unit,
    onSubmitCode: (String) -> Unit,
    onRetryRegister: () -> Unit
) {
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    Group(
        if (returning) "Apple Account" else "2. Apple Account",
        if (returning) "Sign in with the same Apple Account, using your saved relay." else null
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (authState is AuthUiState.NeedsTwoFactor) {
                Text(authState.detail, style = MaterialTheme.typography.bodyMedium, color = FnAmber)
                FnField(
                    code, { code = it }, "6-digit verification code",
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                )
                PillButton(
                    "Verify", { onSubmitCode(code); code = "" }, Modifier.fillMaxWidth(),
                    fill = FnBlueFill, enabled = code.isNotBlank()
                )
            } else {
                val busy = authState is AuthUiState.SigningIn
                FnField(
                    email, { email = it }, "Apple Account email",
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Email
                    )
                )
                FnField(
                    password, { password = it }, "Password",
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = CodeKeyboard
                )
                PillButton(
                    if (busy) "Signing in…" else "Sign In",
                    { onSignIn(email.trim(), password); password = "" },
                    Modifier.fillMaxWidth(),
                    fill = FnBlueFill,
                    enabled = !busy && email.isNotBlank() && password.isNotEmpty()
                )
                if (authState is AuthUiState.Error) {
                    PillButton("Retry FaceTime Registration", onRetryRegister, Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun RegistrationCard(
    status: RegistrationStatus?,
    check: RelayCheck,
    onCheckRelay: () -> Unit,
    onRetry: () -> Unit
) {
    var now by remember { mutableStateOf(System.currentTimeMillis() / 1000) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis() / 1000
            delay(15_000)
        }
    }
    fun date(seconds: Long?) = seconds?.let {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it * 1000))
    } ?: "Unknown"

    Group(
        "iPhone Relay",
        "Keep the iPhone online during renewal, and allow notifications for reminders. Calls may stop if Apple asks to renew early."
    ) {
        if (status == null) {
            GroupRow("Waiting for registration details…", color = FnTextSecondary)
        } else {
            val attention = status.failed || now >= (status.reminderAt ?: 0)
            Text(
                status.advice(now),
                style = MaterialTheme.typography.bodyMedium,
                color = if (attention) FnAmber else FnTextSecondary,
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 14.dp)
            )
            RowDivider()
            Fact("Incoming calls", when (status.push) {
                "ready" -> "Connected"
                "working" -> "Connecting"
                "retrying" -> "Reconnecting"
                else -> "Unavailable"
            }, if (status.push == "ready") FnGreen else FnAmber)
            RowDivider()
            Fact("Last registration", date(status.registeredAt))
            RowDivider()
            Fact("Next renewal", date(status.renewAt))
        }
        check.reachable?.let { reachable ->
            RowDivider()
            Fact(
                if (reachable) "Relay answered" else "No relay response",
                date(check.at),
                if (reachable) FnGreen else FnAmber
            )
        }
        check.firstMiss?.let { first ->
            Text(
                "${((now - first) / 60).coerceAtLeast(0)} min since the first missed check. Check again after reconnecting.",
                style = MaterialTheme.typography.bodySmall,
                color = FnTextSecondary,
                modifier = Modifier.padding(start = 18.dp, end = 18.dp, bottom = 12.dp)
            )
        }
        RowDivider()
        GroupRow(
            if (check.checking) "Checking…" else "Check Relay",
            color = FnBlue, enabled = !check.checking, onClick = onCheckRelay
        )
        if (status?.registration == "retrying") {
            RowDivider()
            GroupRow("Retry Renewal Now", color = FnBlue, onClick = onRetry)
        }
    }
}

@Composable
private fun Fact(name: String, value: String, color: Color = FnTextSecondary) {
    GroupRow(name) { Text(value, style = MaterialTheme.typography.bodyMedium, color = color) }
}

@Composable
private fun AccountStatus(state: AuthUiState) {
    if (state is AuthUiState.Registered) {
        Group("Reachable At") {
            state.handles.distinct().forEachIndexed { i, handle ->
                if (i > 0) RowDivider()
                GroupRow(displayHandle(handle))
            }
        }
        return
    }
    val (label, color) = when (state) {
        is AuthUiState.Unconfigured -> "Not paired yet. Connect your iPhone relay to make and receive calls." to FnTextSecondary
        is AuthUiState.RelayConfigured -> "Saved bridge: ${state.host}" to FnTextSecondary
        is AuthUiState.SigningIn -> "Signing in to your Apple Account…" to FnTextSecondary
        is AuthUiState.NeedsTwoFactor -> "Enter the verification code from Apple." to FnAmber
        is AuthUiState.RegisteringIds -> "Registering with FaceTime…" to FnTextSecondary
        is AuthUiState.Error -> state.message to FnRed
        is AuthUiState.Registered -> "" to FnGreen
    }
    Text(label, color = color, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(horizontal = 18.dp))
}
