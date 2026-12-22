package com.facenative.android.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.telephony.PhoneNumberUtils
import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Contacts
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.PhonelinkRing
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.facenative.android.core.AuthUiState
import com.facenative.android.core.CallDirection
import com.facenative.android.core.CallHistory
import com.facenative.android.core.CallLogEntry
import com.facenative.android.core.People
import com.facenative.android.core.RegistrationStatus
import com.facenative.android.core.callTime
import com.facenative.android.core.displayHandle
import com.facenative.android.core.formatDuration
import com.facenative.android.core.handleKey
import kotlinx.coroutines.delay

data class HomeState(
    val auth: AuthUiState,
    val registration: RegistrationStatus? = null,
    val history: CallHistory = CallHistory(),
    val people: People = People(),
    val reachable: Pair<String, Boolean>? = null,
    val dialing: Boolean = false,
    val callError: String? = null,
    val joinable: Boolean = false
) {
    val handles get() = (auth as? AuthUiState.Registered)?.handles.orEmpty().distinct()
    val canCall get() = auth is AuthUiState.Registered && !dialing
}

class HomeActions(
    val check: (String) -> Unit = {},
    val call: (to: String, video: Boolean, from: String) -> Unit = { _, _, _ -> },
    val moveCall: () -> Unit = {},
    val rename: (handle: String, name: String) -> Unit = { _, _ -> },
    val favorite: (handle: String, on: Boolean) -> Unit = { _, _ -> },
    val delete: (CallLogEntry) -> Unit = {}
)

private val WideFrom = 720.dp
private val Bar = 60.dp

@Composable
fun LargeTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.headlineLarge,
        color = FnTextPrimary,
        modifier = modifier.padding(horizontal = 4.dp).semantics { heading() }
    )
}

/** [person] is a handle, "" for a new call, or null for nothing open. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    state: HomeState,
    actions: HomeActions,
    onSettings: Boolean,
    onTab: (settings: Boolean) -> Unit,
    settings: @Composable (PaddingValues) -> Unit
) {
    var person by rememberSaveable { mutableStateOf<String?>(null) }
    var caller by rememberSaveable { mutableStateOf("") }
    val from = caller.takeIf { it in state.handles }.orEmpty()
    val backdrop = rememberBackdrop()

    BackHandler(onSettings) { onTab(false) }

    BoxWithConstraints(Modifier.fillMaxSize().background(FnBackground)) {
        val wide = maxWidth >= WideFrom
        val safe = WindowInsets.safeDrawing.asPaddingValues()
        val top = safe.calculateTopPadding()
        val bottom = safe.calculateBottomPadding()
        // Room for the floating bar, so nothing comes to rest under it.
        val room = if (wide) PaddingValues(top = top + Bar + 24.dp, bottom = bottom + 32.dp)
        else PaddingValues(top = top + 16.dp, bottom = bottom + Bar + 40.dp)

        Box(Modifier.fillMaxSize().backdropSource(backdrop).background(FnBackground)) {
            Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))) {
                if (onSettings) {
                    settings(room)
                } else if (wide) {
                    Row(Modifier.fillMaxSize()) {
                        Calls(state, actions, from, person, { person = it }, room, Modifier.width(400.dp))
                        Box(Modifier.fillMaxHeight().width(0.5.dp).background(FnSeparator))
                        Box(
                            Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .imePadding()
                                .verticalScroll(rememberScrollState())
                                .padding(room)
                                .padding(horizontal = 32.dp),
                            contentAlignment = Alignment.TopCenter
                        ) {
                            Panel(
                                state, actions, person.orEmpty(), from, { caller = it }, { person = it },
                                Modifier.widthIn(max = 480.dp)
                            )
                        }
                    }
                } else {
                    Calls(state, actions, from, person, { person = it }, room, Modifier.fillMaxWidth())
                }
            }
            Fade(top + if (wide) Bar + 20.dp else 12.dp, atTop = true, Modifier.align(Alignment.TopCenter))
            if (!wide) Fade(bottom + Bar + 40.dp, atTop = false, Modifier.align(Alignment.BottomCenter))
        }

        CompositionLocalProvider(LocalBackdrop provides backdrop) {
            FloatingBar(
                onSettings = onSettings,
                onTab = onTab,
                onNew = { onTab(false); person = "" },
                modifier = if (wide) Modifier.align(Alignment.TopCenter).padding(top = top + 8.dp)
                else Modifier.align(Alignment.BottomCenter).padding(bottom = bottom + 12.dp)
            )
        }

        if (!wide && !onSettings) {
            person?.let { open ->
                ModalBottomSheet(
                    onDismissRequest = { person = null },
                    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                    containerColor = FnBackground,
                    shape = RoundedCornerShape(topStart = 34.dp, topEnd = 34.dp)
                ) {
                    Box(
                        Modifier
                            .verticalScroll(rememberScrollState())
                            .navigationBarsPadding()
                            .imePadding()
                            .padding(start = 16.dp, end = 16.dp, bottom = 24.dp)
                    ) {
                        Panel(state, actions, open, from, { caller = it }, { person = it })
                    }
                }
            }
        }
    }
}

/** Content dissolves before it reaches a floating bar or the status bar. */
@Composable
private fun Fade(height: Dp, atTop: Boolean, modifier: Modifier) {
    val solid = FnBackground
    val clear = solid.copy(alpha = 0f)
    Box(
        modifier
            .fillMaxWidth()
            .height(height)
            .background(
                Brush.verticalGradient(
                    if (atTop) listOf(solid, solid.copy(alpha = 0.7f), clear)
                    else listOf(clear, solid.copy(alpha = 0.55f), solid.copy(alpha = 0.9f))
                )
            )
    )
}

@Composable
private fun FloatingBar(onSettings: Boolean, onTab: (Boolean) -> Unit, onNew: () -> Unit, modifier: Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        val each = 104.dp
        val x by animateDpAsState(if (onSettings) each else 0.dp, spring(0.8f, 300f), label = "tab")
        Box(Modifier.height(Bar).glass().padding(4.dp)) {
            Box(Modifier.offset(x = x).width(each).fillMaxHeight().background(FnFill, CircleShape))
            Row(Modifier.selectableGroup()) {
                Tab(Icons.Rounded.Schedule, "Calls", !onSettings, each) { onTab(false) }
                Tab(Icons.Rounded.Settings, "Settings", onSettings, each) { onTab(true) }
            }
        }
        GlassButton(onNew, "New call", Modifier.size(Bar), tint = FnGreenFill) {
            Icon(Icons.Rounded.Add, "New call", tint = Color.White, modifier = Modifier.size(30.dp))
        }
    }
}

@Composable
private fun Tab(icon: ImageVector, label: String, selected: Boolean, width: Dp, onClick: () -> Unit) {
    val ink = if (selected) FnGreen else FnTextPrimary
    Column(
        Modifier
            .width(width)
            .fillMaxHeight()
            .clip(CircleShape)
            .selectable(
                selected, remember { MutableInteractionSource() }, indication = null,
                role = Role.Tab, onClick = onClick
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(icon, null, tint = ink, modifier = Modifier.size(24.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = ink)
    }
}

/** Says something only when calls may not work. */
private fun problem(state: HomeState): String? = when (val auth = state.auth) {
    is AuthUiState.Registered -> when {
        state.registration == null -> null
        state.registration.failed -> "Registration needs attention. See Settings."
        state.registration.push == "ready" || state.registration.push == "working" -> null
        else -> "Reconnecting. Incoming calls may not ring yet."
    }
    is AuthUiState.Error -> "${auth.message} See Settings."
    is AuthUiState.RegisteringIds -> "Registering with FaceTime…"
    is AuthUiState.SigningIn -> "Signing in to your Apple Account…"
    else -> "Finish setting up in Settings to make calls."
}

@Composable
private fun rememberNow(): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(30_000)
            now = System.currentTimeMillis()
        }
    }
    return now
}

@Composable
private fun whenCalled(entry: CallLogEntry, now: Long): String = callTime(
    entry.startedAtMs, now,
    locale = LocalConfiguration.current.locales[0],
    use24Hour = DateFormat.is24HourFormat(LocalContext.current)
)

@Composable
private fun Calls(
    state: HomeState,
    actions: HomeActions,
    from: String,
    open: String?,
    onOpen: (String) -> Unit,
    insets: PaddingValues,
    modifier: Modifier
) {
    var missedOnly by rememberSaveable { mutableStateOf(false) }
    val calls = remember(state.history, missedOnly) {
        state.history.entries.filter { !missedOnly || it.outcome.isMissed }
    }
    val now = rememberNow()
    LazyColumn(modifier.fillMaxHeight(), contentPadding = insets) {
        item {
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                LargeTitle("FaceTime")
                (state.callError ?: problem(state))?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = FnAmber, modifier = Modifier.padding(horizontal = 4.dp))
                }
                if (state.dialing) {
                    Text("Placing call…", style = MaterialTheme.typography.bodyMedium, color = FnTextSecondary, modifier = Modifier.padding(horizontal = 4.dp))
                }
                Spacer(Modifier.height(10.dp))
            }
        }
        if (state.people.favorites.isNotEmpty()) {
            item {
                LazyRow(contentPadding = PaddingValues(horizontal = 12.dp)) {
                    items(state.people.favorites, key = { it.handle }) { person ->
                        val name = state.people.name(person.handle)
                        Column(
                            Modifier
                                .width(88.dp)
                                .clip(RoundedCornerShape(22.dp))
                                .clickable(role = Role.Button) { onOpen(person.handle) }
                                .padding(vertical = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Avatar(if (state.people.hasName(person.handle)) name else "", 64.dp)
                            Text(
                                name, style = MaterialTheme.typography.bodySmall, color = FnTextPrimary,
                                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 4.dp)
                            )
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
        item {
            Group(modifier = Modifier.padding(horizontal = 16.dp)) {
                GroupRow(
                    if (state.joinable) "Join Your Call Here" else "Move a Call Here",
                    detail = if (state.joinable) "You are on a call on another device" else "Continue a call from your iPhone",
                    icon = Icons.Rounded.PhonelinkRing,
                    color = if (state.joinable) FnGreen else FnTextPrimary,
                    enabled = !state.dialing,
                    onClick = actions.moveCall
                )
            }
            Spacer(Modifier.height(24.dp))
            Segmented(
                listOf("All", "Missed"), if (missedOnly) 1 else 0, { missedOnly = it == 1 },
                Modifier.fillMaxWidth().padding(horizontal = 16.dp)
            )
            Spacer(Modifier.height(16.dp))
        }
        if (calls.isEmpty()) {
            item {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 40.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        if (missedOnly) "No Missed Calls" else "No Calls Yet",
                        style = MaterialTheme.typography.titleLarge, color = FnTextPrimary
                    )
                    if (!missedOnly) {
                        Text(
                            "Tap the plus button to start one.",
                            style = MaterialTheme.typography.bodyMedium, color = FnTextSecondary, textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }
        itemsIndexed(calls, key = { _, it -> "${it.guid}-${it.startedAtMs}" }) { i, entry ->
            val first = i == 0
            val last = i == calls.lastIndex
            val shape = RoundedCornerShape(
                topStart = if (first) 26.dp else 0.dp, topEnd = if (first) 26.dp else 0.dp,
                bottomStart = if (last) 26.dp else 0.dp, bottomEnd = if (last) 26.dp else 0.dp
            )
            val chosen = open != null && open.isNotEmpty() && handleKey(open) == handleKey(entry.peerHandle)
            Column(
                Modifier
                    .animateItem()
                    .padding(horizontal = 16.dp)
                    .clip(shape)
                    .background(FnSurface)
                    .background(if (chosen) FnFill else Color.Transparent)
            ) {
                CallRow(
                    entry,
                    name = state.people.name(entry.peerHandle),
                    named = state.people.hasName(entry.peerHandle),
                    time = whenCalled(entry, now),
                    canCall = state.canCall,
                    onOpen = { onOpen(entry.peerHandle) },
                    onCall = { actions.call(entry.peerHandle, entry.isVideo, from) }
                )
                if (!last) RowDivider(76.dp)
            }
        }
    }
}

@Composable
private fun CallRow(
    entry: CallLogEntry,
    name: String,
    named: Boolean,
    time: String,
    canCall: Boolean,
    onOpen: () -> Unit,
    onCall: () -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClickLabel = "Show details", role = Role.Button, onClick = onOpen)
            .heightIn(min = 68.dp)
            .padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Avatar(if (named) name else "", 46.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium,
                color = if (entry.outcome.isMissed) FnRed else FnTextPrimary,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Text(
                "${summary(entry)}  ·  $time",
                style = MaterialTheme.typography.bodySmall, color = FnTextSecondary,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        }
        IconButton(onCall, enabled = canCall, modifier = Modifier.size(48.dp)) {
            Icon(
                if (entry.isVideo) Icons.Rounded.Videocam else Icons.Rounded.Call,
                if (entry.isVideo) "Video call $name" else "Audio call $name",
                tint = if (canCall) FnGreen else FnTextSecondary,
                modifier = Modifier.size(26.dp)
            )
        }
    }
}

private fun summary(entry: CallLogEntry): String = when {
    entry.durationSecs > 0 ->
        (if (entry.direction == CallDirection.OUTGOING) "Outgoing, " else "Incoming, ") + formatDuration(entry.durationSecs)
    else -> entry.outcome.label
}

@Composable
private fun Panel(
    state: HomeState,
    actions: HomeActions,
    handle: String,
    from: String,
    onFrom: (String) -> Unit,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    if (handle.isEmpty()) NewCall(state, actions, from, onFrom, onOpen, modifier)
    else PersonDetails(state, actions, handle, from, onFrom, modifier)
}

@Composable
private fun CallButtons(state: HomeState, enabled: Boolean, onCall: (video: Boolean) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            PillButton(
                "Video", { onCall(true) }, Modifier.weight(1f), Icons.Rounded.Videocam,
                fill = FnGreenFill, enabled = enabled && state.canCall
            )
            PillButton(
                "Audio", { onCall(false) }, Modifier.weight(1f), Icons.Rounded.Call,
                ink = FnGreen, enabled = enabled && state.canCall
            )
        }
        val note = when {
            state.dialing -> "Placing call…"
            state.callError != null -> state.callError
            else -> problem(state)
        }
        if (note != null) {
            Text(
                note, style = MaterialTheme.typography.bodyMedium,
                color = if (state.dialing) FnTextSecondary else FnAmber,
                modifier = Modifier.padding(horizontal = 6.dp)
            )
        }
    }
}

@Composable
private fun CallFrom(state: HomeState, from: String, onFrom: (String) -> Unit) {
    if (state.handles.size < 2) return
    var choosing by remember { mutableStateOf(false) }
    fun shown(handle: String) = displayHandle(handle).ifEmpty { "Automatic" }
    Group {
        Box {
            GroupRow("Call From", onClick = { choosing = true }) {
                Text(
                    shown(from), style = MaterialTheme.typography.bodyLarge, color = FnTextSecondary,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 220.dp)
                )
            }
            DropdownMenu(choosing, { choosing = false }) {
                (listOf("") + state.handles).forEach { handle ->
                    DropdownMenuItem({ Text(shown(handle)) }, { onFrom(handle); choosing = false })
                }
            }
        }
    }
}

@Composable
private fun NewCall(
    state: HomeState,
    actions: HomeActions,
    from: String,
    onFrom: (String) -> Unit,
    onOpen: (String) -> Unit,
    modifier: Modifier
) {
    var target by rememberSaveable { mutableStateOf("") }
    val focus = LocalFocusManager.current
    fun enter(text: String) {
        target = text
        if (text.contains("@") || text.count(Char::isDigit) >= 10) actions.check(text)
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        Text(
            "New FaceTime", style = MaterialTheme.typography.headlineSmall, color = FnTextPrimary,
            modifier = Modifier.padding(horizontal = 4.dp).semantics { heading() }
        )
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            FnField(
                target, ::enter, "Phone number or email",
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Email
                ),
                trailing = {
                    PickContact { handle, name ->
                        if (name.isNotBlank() && !state.people.hasName(handle)) actions.rename(handle, name)
                        focus.clearFocus()
                        enter(handle)
                    }
                }
            )
            val reach = state.reachable
            val note = when {
                reach != null && reach.first.equals(target.trim(), ignoreCase = true) ->
                    if (reach.second) "Available on FaceTime" to FnGreen
                    else "Could not confirm this address on FaceTime" to FnAmber
                else -> "Start phone numbers with the country code, like +1." to FnTextSecondary
            }
            Text(note.first, style = MaterialTheme.typography.bodySmall, color = note.second, modifier = Modifier.padding(horizontal = 16.dp))
        }
        CallButtons(state, target.isNotBlank()) { video ->
            focus.clearFocus()
            actions.call(target, video, from)
        }
        CallFrom(state, from, onFrom)
        val known = remember(state.history, state.people, target) {
            val query = target.trim()
            (state.people.all.map { it.handle } + state.history.entries.map { it.peerHandle })
                .distinctBy(::handleKey)
                .filter {
                    query.isEmpty() || state.people.name(it).contains(query, true) || it.contains(query, true)
                }
                .filter { handleKey(it) != handleKey(query) }
                .take(5)
        }
        if (known.isNotEmpty()) {
            Group("Suggested") {
                known.forEachIndexed { i, handle ->
                    if (i > 0) RowDivider(70.dp)
                    val named = state.people.hasName(handle)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Button) { focus.clearFocus(); onOpen(handle) }
                            .heightIn(min = 60.dp)
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Avatar(if (named) state.people.name(handle) else "", 40.dp)
                        Spacer(Modifier.width(14.dp))
                        Column {
                            Text(
                                state.people.name(handle), style = MaterialTheme.typography.bodyLarge,
                                color = FnTextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                            if (named) Text(displayHandle(handle), style = MaterialTheme.typography.bodySmall, color = FnTextSecondary)
                        }
                    }
                }
            }
        }
    }
}

/** The system picker hands over one chosen entry, so the app never needs to read all contacts. */
@Composable
private fun PickContact(onPick: (handle: String, name: String) -> Unit) {
    val context = LocalContext.current
    val country = LocalConfiguration.current.locales[0].country
    var choosing by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data?.takeIf { result.resultCode == Activity.RESULT_OK } ?: return@rememberLauncherForActivityResult
        runCatching {
            // Phone and Email rows share DATA1 for the value and DATA4 for the E.164 number.
            context.contentResolver.query(
                uri, arrayOf(Phone.DISPLAY_NAME, Phone.NUMBER, Phone.NORMALIZED_NUMBER), null, null, null
            )?.use { row ->
                if (!row.moveToFirst()) return@use
                val value = row.getString(1).orEmpty().trim()
                if (value.isEmpty()) return@use
                val handle = if ('@' in value) value else {
                    row.getString(2)?.takeIf { it.startsWith("+") }
                        ?: PhoneNumberUtils.formatNumberToE164(value, country)
                        ?: value
                }
                onPick(handle, row.getString(0).orEmpty().takeIf { it != value }.orEmpty())
            }
        }.onFailure { failed = true }
    }
    fun pick(type: Uri) {
        choosing = false
        failed = false
        try {
            picker.launch(Intent(Intent.ACTION_PICK, type))
        } catch (_: ActivityNotFoundException) {
            failed = true
        }
    }
    Box {
        IconButton({ choosing = true }) { Icon(Icons.Rounded.Contacts, "Choose from contacts", tint = if (failed) FnAmber else FnBlue) }
        DropdownMenu(choosing, { choosing = false }) {
            DropdownMenuItem({ Text("Contact’s phone number") }, { pick(Phone.CONTENT_URI) })
            DropdownMenuItem({ Text("Contact’s email") }, { pick(Email.CONTENT_URI) })
        }
    }
}

@Composable
private fun PersonDetails(
    state: HomeState,
    actions: HomeActions,
    handle: String,
    from: String,
    onFrom: (String) -> Unit,
    modifier: Modifier
) {
    val people = state.people
    val named = people.hasName(handle)
    val favorite = people.isFavorite(handle)
    var name by remember(handle) { mutableStateOf(if (named) people.name(handle) else "") }
    val calls = remember(state.history, handle) {
        state.history.entries.filter { handleKey(it.peerHandle) == handleKey(handle) }
    }
    val now = rememberNow()
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(22.dp)) {
        Column(
            Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Avatar(if (named) people.name(handle) else "", 104.dp)
            Spacer(Modifier.height(6.dp))
            Text(
                people.name(handle), style = MaterialTheme.typography.headlineSmall, color = FnTextPrimary,
                textAlign = TextAlign.Center, modifier = Modifier.semantics { heading() }
            )
            if (named) Text(displayHandle(handle), style = MaterialTheme.typography.bodyMedium, color = FnTextSecondary)
        }
        CallButtons(state, true) { actions.call(handle, it, from) }
        Group(footer = "Names and favourites stay on this device.") {
            Column(Modifier.padding(16.dp)) {
                FnField(
                    name, { name = it; actions.rename(handle, it) }, "Add a name",
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words)
                )
            }
            RowDivider()
            GroupRow(
                if (favorite) "Remove from Favourites" else "Add to Favourites",
                icon = if (favorite) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                color = FnBlue,
                onClick = { actions.favorite(handle, !favorite) }
            )
        }
        CallFrom(state, from, onFrom)
        if (calls.isNotEmpty()) {
            Group("Calls") {
                calls.take(20).forEachIndexed { i, entry ->
                    if (i > 0) RowDivider()
                    GroupRow(
                        "${if (entry.isVideo) "Video" else "Audio"}  ·  ${whenCalled(entry, now)}",
                        detail = summary(entry)
                    ) {
                        IconButton({ actions.delete(entry) }) {
                            Icon(Icons.Rounded.Delete, "Delete this call", tint = FnTextSecondary)
                        }
                    }
                }
            }
        }
    }
}
