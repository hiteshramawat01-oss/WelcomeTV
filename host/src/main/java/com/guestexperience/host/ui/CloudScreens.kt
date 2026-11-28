package com.guestexperience.host.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.guestexperience.host.R
import com.guestexperience.shared.cloud.CloudTv
import com.guestexperience.shared.update.AppUpdates
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime

private enum class CloudTab(val label: String, val icon: Int) {
    STAY("Stay", R.drawable.ic_stay),
    WIFI("Wi-Fi", R.drawable.ic_wifi),
    PROPERTY("Property", R.drawable.ic_property),
    TVS("TVs", R.drawable.ic_tv),
}

@Composable
fun CloudRoot(s: CloudUiState, vm: CloudViewModel, updates: AppUpdates?) {
    when (s.stage) {
        CloudStage.LOADING -> Box(Modifier.fillMaxSize().background(HostColors.Ink))
        CloudStage.SIGNED_OUT, CloudStage.CODE_SENT -> SignInScreen(s, vm)
        CloudStage.READY -> when {
            !s.tvsLoaded -> Loading(s, vm)
            s.addingTv || s.tvs.isEmpty() -> AddTvScreen(s, vm)
            else -> CloudMainScreen(s, vm, updates)
        }
    }
}

@Composable
private fun Page(content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .background(HostColors.Ink)
            .statusBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) { content() }
}

@Composable
private fun CloudMessage(s: CloudUiState) {
    s.message?.let {
        Text(it, style = MaterialTheme.typography.bodyMedium, color = if (s.messageIsError) HostColors.Warn else HostColors.Ok)
    }
}

@Composable
private fun SignInScreen(s: CloudUiState, vm: CloudViewModel) {
    var email by rememberSaveable { mutableStateOf(s.email) }
    var code by rememberSaveable { mutableStateOf("") }
    Page {
        Header("Guest Experience Host", "Manage your TVs from anywhere")
        Text(
            "Sign in with your email. We'll send you a code — no password needed. Your TVs and their welcome screens are kept in your account.",
            style = MaterialTheme.typography.bodyMedium,
            color = HostColors.Muted,
        )
        if (s.stage == CloudStage.SIGNED_OUT) {
            OutlinedTextField(
                value = email,
                onValueChange = { email = it.trim().take(254) },
                label = { Text("Email") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                modifier = Modifier.fillMaxWidth(),
            )
            CloudMessage(s)
            Button(
                onClick = { vm.requestCode(email) },
                enabled = email.isNotBlank() && !s.busy,
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text(if (s.busy) "Sending…" else "Email me a code") }
        } else {
            Text("Code sent to ${s.email}", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(
                value = code,
                onValueChange = { code = it.filter(Char::isDigit).take(10) },
                label = { Text("Code from the email") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                textStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = 24.sp, letterSpacing = 6.sp, textAlign = TextAlign.Center),
                modifier = Modifier.fillMaxWidth(),
            )
            CloudMessage(s)
            Button(
                onClick = { vm.verify(code) },
                enabled = code.length >= 6 && !s.busy,
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text(if (s.busy) "Checking…" else "Sign in") }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TextButton(onClick = { vm.requestCode(s.email) }, enabled = !s.busy) { Text("Send a new code") }
                TextButton(onClick = vm::changeEmail) { Text("Use a different email") }
            }
        }
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = { vm.useLocal(true) }, modifier = Modifier.fillMaxWidth()) {
            Text("Use on the same Wi-Fi instead (no account)")
        }
    }
}

@Composable
private fun Loading(s: CloudUiState, vm: CloudViewModel) {
    Page {
        Header("Guest Experience Host", "Your TVs")
        Text(if (s.busy) "Loading your TVs…" else "Couldn't load your TVs.", style = MaterialTheme.typography.bodyMedium)
        CloudMessage(s)
        if (!s.busy) Button(onClick = vm::refresh) { Text("Try again") }
    }
}

@Composable
private fun AddTvScreen(s: CloudUiState, vm: CloudViewModel) {
    var code by rememberSaveable { mutableStateOf("") }
    var name by rememberSaveable { mutableStateOf("") }
    val canCancel = s.tvs.isNotEmpty()
    if (canCancel) BackHandler { vm.showAddTv(false) }
    Page {
        Header("Guest Experience Host", "Add a TV")
        Steps(
            "On the TV, open Guest Experience TV.",
            "Hold OK for 3 seconds (or choose ⚙) and enter your PIN.",
            "Choose Cloud › Connect to cloud. The TV shows a 6-digit code.",
            "Enter the code here. The TV needs an internet connection.",
        )
        OutlinedTextField(
            value = name,
            onValueChange = { name = it.take(60) },
            label = { Text("Name for this TV") },
            placeholder = { Text("Lake View flat · Living room") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = code,
            onValueChange = { code = it.filter(Char::isDigit).take(6) },
            label = { Text("Code shown on the TV") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
            textStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = 24.sp, letterSpacing = 6.sp, textAlign = TextAlign.Center),
            modifier = Modifier.fillMaxWidth(),
        )
        CloudMessage(s)
        Button(
            onClick = { vm.claim(code, name) },
            enabled = code.length == 6 && !s.busy,
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) { Text(if (s.busy) "Adding…" else "Add TV") }
        if (canCancel) OutlinedButton(onClick = { vm.showAddTv(false) }, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
        else AccountActions(s, vm)
    }
}

@Composable
private fun Steps(vararg steps: String) {
    Column(
        Modifier.fillMaxWidth().background(HostColors.Card, RoundedCornerShape(12.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        steps.forEachIndexed { i, step ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("${i + 1}", style = MaterialTheme.typography.bodyMedium, color = HostColors.Gold)
                Text(step, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun CloudMainScreen(s: CloudUiState, vm: CloudViewModel, updates: AppUpdates?) {
    var tab by rememberSaveable { mutableStateOf(CloudTab.STAY) }
    Scaffold(
        containerColor = HostColors.Ink,
        bottomBar = {
            Column {
                if (tab != CloudTab.TVS && s.draft != null) {
                    Row(
                        Modifier.fillMaxWidth().background(HostColors.Ink).padding(horizontal = 24.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (s.conflict) {
                            Button(onClick = vm::reloadLatest, enabled = !s.busy, modifier = Modifier.weight(1f).height(52.dp)) { Text("Load latest") }
                        } else {
                            if (tab == CloudTab.STAY) OutlinedButton(onClick = vm::nextGuest, modifier = Modifier.weight(1f).height(52.dp)) { Text("Next guest") }
                            Button(onClick = vm::save, enabled = !s.busy && s.dirty, modifier = Modifier.weight(1f).height(52.dp)) {
                                Text(if (s.busy && s.dirty) "Saving…" else if (s.dirty) "Save" else "Saved ✓")
                            }
                        }
                    }
                }
                NavigationBar(containerColor = HostColors.Ink) {
                    CloudTab.entries.forEach { t ->
                        NavigationBarItem(
                            selected = tab == t,
                            onClick = { tab = t },
                            icon = { Icon(painterResource(t.icon), contentDescription = null) },
                            label = { Text(t.label) },
                        )
                    }
                }
            }
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            UpdateBanner(updates)
            TvPicker(s, vm)
            Header("", when (tab) {
                CloudTab.STAY -> "This stay"
                CloudTab.WIFI -> "Guest Wi-Fi"
                CloudTab.PROPERTY -> "Property"
                CloudTab.TVS -> "Your TVs"
            })
            val d = s.draft
            if (tab != CloudTab.TVS && s.waitingForTv) {
                Text(
                    "This TV hasn't sent what it shows yet. Make sure it's on, connected to the internet, and the Guest Experience TV app is open. " +
                        "You can also fill in the details here and save.",
                    style = MaterialTheme.typography.bodySmall,
                    color = HostColors.Muted,
                )
                TextButton(onClick = vm::refresh, enabled = !s.busy) { Text("Check again") }
            }
            when {
                tab == CloudTab.TVS -> TvsTab(s, vm, updates)
                d == null -> Text("Choose a TV above.", style = MaterialTheme.typography.bodyMedium)
                tab == CloudTab.STAY -> StayTab(d, vm::edit)
                tab == CloudTab.WIFI -> WifiTab(d, vm::edit, viaCloud = true)
                tab == CloudTab.PROPERTY -> PropertyTab(d, vm::edit, photosOnTv = true)
            }
            if (tab != CloudTab.TVS) CloudMessage(s)
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** Which TV the form edits. A row of chips when there is more than one. */
@Composable
private fun TvPicker(s: CloudUiState, vm: CloudViewModel) {
    val selected = s.selected ?: return
    if (s.tvs.size > 1) {
        Row(
            Modifier.padding(top = 12.dp).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            s.tvs.forEach { tv ->
                FilterChip(selected = tv.id == s.selectedId, onClick = { vm.select(tv.id) }, label = { Text(tv.displayName()) })
            }
        }
    }
    val online = selected.isOnline()
    Row(
        Modifier.padding(top = if (s.tvs.size > 1) 0.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(8.dp).background(if (online) HostColors.Ok else HostColors.Dim, CircleShape))
        Text("${selected.displayName()} · ${selected.lastSeenText()}", style = MaterialTheme.typography.bodySmall, color = HostColors.Muted)
    }
}

@Composable
private fun TvsTab(s: CloudUiState, vm: CloudViewModel, updates: AppUpdates?) {
    var renaming by rememberSaveable { mutableStateOf<String?>(null) }
    var removing by rememberSaveable { mutableStateOf<String?>(null) }

    s.tvs.forEach { tv ->
        Column(
            Modifier.fillMaxWidth().background(HostColors.Card, RoundedCornerShape(12.dp)).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.size(8.dp).background(if (tv.isOnline()) HostColors.Ok else HostColors.Dim, CircleShape))
                Text(tv.displayName(), style = MaterialTheme.typography.titleMedium)
            }
            Text(
                tv.lastSeenText() + (tv.appVersion?.let { " · TV app $it" } ?: ""),
                style = MaterialTheme.typography.bodySmall,
                color = HostColors.Muted,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (tv.id != s.selectedId) TextButton(onClick = { vm.select(tv.id) }) { Text("Edit") }
                TextButton(onClick = { renaming = tv.id }) { Text("Rename") }
                TextButton(onClick = { removing = tv.id }) { Text("Remove", color = HostColors.Warn) }
            }
        }
    }
    CloudMessage(s)
    Button(onClick = { vm.showAddTv(true) }, modifier = Modifier.fillMaxWidth().height(52.dp)) { Text("Add a TV") }
    OutlinedButton(onClick = vm::refresh, enabled = !s.busy, modifier = Modifier.fillMaxWidth()) { Text("Refresh") }

    Text("ACCOUNT", style = Overline, modifier = Modifier.padding(top = 12.dp))
    AccountActions(s, vm)
    AppVersionRow(updates)

    renaming?.let { id ->
        val tv = s.tvs.firstOrNull { it.id == id }
        var name by rememberSaveable(id) { mutableStateOf(tv?.name.orEmpty()) }
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text("Rename TV") },
            text = {
                OutlinedTextField(value = name, onValueChange = { name = it.take(60) }, singleLine = true, label = { Text("Name") })
            },
            confirmButton = { TextButton(onClick = { vm.rename(id, name); renaming = null }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text("Cancel") } },
        )
    }
    removing?.let { id ->
        val tv = s.tvs.firstOrNull { it.id == id }
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Remove ${tv?.displayName() ?: "this TV"}?") },
            text = {
                Text(
                    "The TV keeps showing its current welcome screen, but you can no longer change it from this app. " +
                        "Its copy in the cloud is deleted. To add it again, connect it on the TV and enter the new code.",
                )
            },
            confirmButton = { TextButton(onClick = { vm.remove(id); removing = null }) { Text("Remove", color = HostColors.Warn) } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun AccountActions(s: CloudUiState, vm: CloudViewModel) {
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    if (s.email.isNotBlank()) Text("Signed in as ${s.email}", style = MaterialTheme.typography.bodySmall, color = HostColors.Muted)
    OutlinedButton(onClick = vm::signOut, enabled = !s.busy, modifier = Modifier.fillMaxWidth()) { Text("Sign out") }
    TextButton(onClick = { vm.useLocal(true) }, modifier = Modifier.fillMaxWidth()) { Text("Use on the same Wi-Fi instead") }
    TextButton(onClick = { confirmDelete = true }, modifier = Modifier.fillMaxWidth()) { Text("Delete my account", color = HostColors.Warn) }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete your account?") },
            text = {
                Text(
                    "This permanently deletes your account and the welcome screens stored in the cloud. " +
                        "Your TVs keep showing what they show now, and can be added to another account. This can't be undone.",
                )
            },
            confirmButton = {
                TextButton(onClick = { confirmDelete = false; vm.deleteAccount() }) { Text("Delete account", color = HostColors.Warn) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

private fun CloudTv.displayName(): String = name.ifBlank { "TV" }

private fun CloudTv.lastSeenMs(): Long? =
    lastSeenAt?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() }

/** The TV reports in at least every 5 minutes while its app or screensaver is showing. */
private fun CloudTv.isOnline(): Boolean = lastSeenMs()?.let { System.currentTimeMillis() - it < 7 * 60_000 } == true

private fun CloudTv.lastSeenText(): String {
    val seen = lastSeenMs() ?: return "not seen yet"
    if (isOnline()) return "online"
    val ago = Duration.between(Instant.ofEpochMilli(seen), Instant.now())
    return when {
        ago.toHours() < 1 -> "last seen ${ago.toMinutes()} min ago"
        ago.toDays() < 1 -> "last seen ${ago.toHours()} h ago"
        else -> "last seen ${ago.toDays()} days ago"
    }
}
