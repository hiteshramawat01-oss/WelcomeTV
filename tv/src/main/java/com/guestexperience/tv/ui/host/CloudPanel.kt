package com.guestexperience.tv.ui.host

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import com.guestexperience.tv.data.CloudStatus
import com.guestexperience.tv.ui.components.GtvButton
import com.guestexperience.tv.ui.theme.Gtv
import com.guestexperience.tv.ui.theme.GtvType
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date

/** Host Mode › Cloud: connect this TV to the host's account so it can be managed from anywhere. */
@Composable
internal fun CloudPanel(vm: HostViewModel) {
    val status by vm.cloudStatus.collectAsStateWithLifecycle()

    DisposableEffect(Unit) {
        vm.cloudPanelVisible(true)
        onDispose { vm.cloudPanelVisible(false) }
    }

    Text(
        "Connect this TV to your Guest Experience Host account to change the welcome screen from anywhere, " +
            "not only on the same Wi-Fi. The TV needs an internet connection.",
        style = GtvType.Body,
    )

    when (val s = status) {
        CloudStatus.NotConfigured -> Text(
            "Cloud isn't set up in this build of the app. Add the Supabase URL and key to local.properties and build again.",
            style = GtvType.Body.copy(color = Gtv.Warn),
        )

        CloudStatus.Off -> GtvButton("Connect to cloud", vm::connectCloud, primary = true)

        CloudStatus.Connecting -> Text("Connecting…", style = GtvType.BodyStrong)

        is CloudStatus.WaitingForClaim -> {
            Text(
                "In the Host app on your phone: sign in, choose Add a TV, and enter this code.",
                style = GtvType.BodyStrong,
            )
            ClaimCode(s.code)
            s.expiresAtMs?.let { ExpiryText(it) }
            GtvButton("Turn cloud off", vm::disconnectCloud)
        }

        is CloudStatus.Connected -> {
            Text(
                if (s.name.isBlank()) "Connected." else "Connected as “${s.name}”.",
                style = GtvType.BodyStrong.copy(color = Gtv.Ok),
            )
            Text(
                "Changes from the Host app appear here within a minute. Changes made here with the remote are sent to the Host app.",
                style = GtvType.Body,
            )
            Text("Last checked ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(s.lastSyncMs))}", style = GtvType.Label)
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                GtvButton("Check now", vm::syncCloudNow)
                GtvButton("Disconnect this TV", vm::disconnectCloud)
            }
            Text(
                "To give this TV to another account, remove it in the Host app first, then disconnect it here.",
                style = GtvType.Label,
            )
        }

        is CloudStatus.Problem -> {
            Text(s.message, style = GtvType.Body.copy(color = Gtv.Warn))
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                GtvButton("Try again", vm::syncCloudNow, primary = true)
                GtvButton("Turn cloud off", vm::disconnectCloud)
            }
        }
    }
}

@Composable
private fun ClaimCode(code: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        code.forEachIndexed { i, ch ->
            if (i == 3) Spacer(Modifier.width(14.dp))
            Box(
                Modifier
                    .width(56.dp)
                    .height(72.dp)
                    .background(Gtv.Card, RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center,
            ) { Text(ch.toString(), style = GtvType.Clock.copy(fontSize = GtvType.Clock.fontSize * 0.7f)) }
        }
    }
}

@Composable
private fun ExpiryText(expiresAtMs: Long) {
    var secondsLeft by remember(expiresAtMs) { mutableLongStateOf(0L) }
    LaunchedEffect(expiresAtMs) {
        while (true) {
            secondsLeft = ((expiresAtMs - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
            if (secondsLeft == 0L) break
            delay(1000)
        }
    }
    Text(
        if (secondsLeft > 0) "Code changes in ${secondsLeft / 60}:${(secondsLeft % 60).toString().padStart(2, '0')}" else "Getting a new code…",
        style = GtvType.Label,
    )
}
