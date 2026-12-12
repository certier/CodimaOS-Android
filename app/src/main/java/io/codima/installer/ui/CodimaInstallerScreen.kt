package io.codima.installer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.codima.installer.shizuku.ShizukuState
import io.codima.installer.usb.InstallStep
import io.codima.installer.usb.InstallerEngine

private val BgDark = Color(0xFF080D18)
private val CardDark = Color(0xFF111B2B)
private val CardBorder = Color(0xFF24344B)
private val AccentBlue = Color(0xFF62D5FF)
private val AccentGreen = Color(0xFF22C55E)
private val AccentAmber = Color(0xFFF59E0B)
private val AccentRed = Color(0xFFEF4444)
private val TextMuted = Color(0xFF94A3B8)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CodimaInstallerScreen(
    state: InstallerUiState,
    onPickBundle: () -> Unit,
    onDownloadLatest: () -> Unit,
    onRefreshUsb: () -> Unit,
    onRequestUsbPermission: () -> Unit,
    onRequestShizukuPermission: () -> Unit,
    onRunDoctor: () -> Unit,
    onRunPwnOnly: () -> Unit,
    onStartInstall: () -> Unit,
    onCancelInstall: () -> Unit,
    onToggleDisplayBootloader: (Boolean) -> Unit,
    onToggleSkipVerify: (Boolean) -> Unit,
    onToggleExternalInitrd: (Boolean) -> Unit,
    onToggleAutoInstall: (Boolean) -> Unit,
    onClearLogs: () -> Unit,
) {
    val rootView = LocalView.current
    DisposableEffect(state.isInstalling) {
        rootView.keepScreenOn = state.isInstalling
        onDispose { rootView.keepScreenOn = false }
    }

    val scrollState = rememberScrollState()
    val clipboard = LocalClipboardManager.current

    Scaffold(
        containerColor = BgDark,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = BgDark,
                    titleContentColor = Color.White,
                ),
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Tv,
                            contentDescription = null,
                            tint = AccentBlue,
                            modifier = Modifier.size(26.dp),
                        )
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text(
                                "CODIMAOS",
                                fontWeight = FontWeight.Bold,
                                fontSize = 18.sp,
                            )
                            Text(
                                "MOBILE INSTALLER  •  APPLE TV 2,1",
                                color = TextMuted,
                                fontSize = 11.sp,
                            )
                        }
                    }
                },
                actions = {
                    IconButton(onClick = onRefreshUsb, enabled = !state.isInstalling) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh USB", tint = Color.White)
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp)
                .verticalScroll(scrollState),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            InstallerHero(state = state)

            // CodimaOS image
            SectionCard(title = "CODIMAOS IMAGE") {
                val bundle = state.bundle
                if (bundle == null) {
                    Text(
                        "Select your CodimaOS bundle archive (.tar.xz, .tar.gz, .tar, or GitHub Actions .zip).",
                        color = TextMuted,
                        fontSize = 13.sp,
                    )
                } else {
                    Text(
                        bundle.archiveName,
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(4.dp))
                    val m = bundle.manifest
                    Text(
                        "${m.name} ${m.version} • ${m.device} (${m.board}, ${m.soc})" +
                            if (m.commit.isNotBlank()) " • #${m.commit}" else "",
                        color = AccentBlue,
                        fontSize = 12.sp,
                    )
                }

                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = onPickBundle,
                    enabled = !state.isLoadingBundle && !state.isInstalling,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E293B)),
                ) {
                    if (state.isLoadingBundle) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = AccentBlue,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Extracting & verifying...", color = Color.White)
                    } else {
                        Icon(Icons.Default.FolderOpen, contentDescription = null, tint = AccentBlue)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (bundle == null) "Select .tar.xz / .tar.gz Bundle" else "Change Bundle",
                            color = Color.White,
                        )
                    }
                }

                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onDownloadLatest,
                    enabled = !state.isInstalling && !state.isDownloadingUpdate && !state.isLoadingBundle,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (state.isDownloadingUpdate) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = AccentBlue,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Downloading latest release...", color = Color.White)
                    } else {
                        Icon(Icons.Default.Download, contentDescription = null, tint = AccentBlue)
                        Spacer(Modifier.width(8.dp))
                        Text("Download Latest from GitHub", color = Color.White)
                    }
                }
                state.updateLabel?.let { label ->
                    Spacer(Modifier.height(6.dp))
                    Text("Latest release: $label", color = TextMuted, fontSize = 11.sp)
                }
            }

            // Apple TV connection
            SectionCard(title = "APPLE TV CONNECTION") {
                val info = state.deviceInspection
                val statusColor = when {
                    info.vidPid == null -> TextMuted
                    !info.hasPermission -> AccentAmber
                    info.isPwned -> AccentGreen
                    else -> AccentBlue
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(statusColor),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        info.stateLabel,
                        color = Color.White,
                        fontWeight = FontWeight.Medium,
                        fontSize = 14.sp,
                    )
                }

                if (info.vidPid != null || info.serial != null) {
                    Spacer(Modifier.height(6.dp))
                    info.vidPid?.let {
                        Text("USB ID: $it", color = TextMuted, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    }
                    info.serial?.let {
                        Text("Serial: $it", color = TextMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                    }
                } else {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "DFU Mode: Unplug ATV2 power -> Hold Menu + Play/Pause on remote -> Reconnect power -> Hold ~7s until LED flashes fast.",
                        color = TextMuted,
                        fontSize = 12.sp,
                    )
                }

                Spacer(Modifier.height(10.dp))
                val shizukuColor = when (state.shizukuState) {
                    ShizukuState.READY -> AccentGreen
                    ShizukuState.PERMISSION_REQUIRED -> AccentAmber
                    ShizukuState.UNAVAILABLE -> TextMuted
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(shizukuColor),
                    )
                    Spacer(Modifier.width(8.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "Shizuku shell access",
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            when (state.shizukuState) {
                                ShizukuState.READY -> "Silent USB grants + shell diagnostics enabled"
                                ShizukuState.PERMISSION_REQUIRED -> "One-time approval required in Shizuku; then USB prompts are suppressed"
                                ShizukuState.UNAVAILABLE -> "Start Shizuku via Wireless debugging to avoid per-device USB prompts"
                            },
                            color = TextMuted,
                            fontSize = 11.sp,
                        )
                    }
                    if (state.shizukuState == ShizukuState.PERMISSION_REQUIRED) {
                        OutlinedButton(
                            onClick = onRequestShizukuPermission,
                            enabled = !state.isInstalling,
                        ) {
                            Text("Allow", color = Color.White)
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (info.vidPid != null && !info.hasPermission) {
                        Button(
                            onClick = onRequestUsbPermission,
                            enabled = !state.isInstalling,
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = AccentAmber),
                        ) {
                            Icon(Icons.Default.Usb, contentDescription = null, tint = Color.Black)
                            Spacer(Modifier.width(6.dp))
                            Text("Grant USB", color = Color.Black)
                        }
                    } else {
                        OutlinedButton(
                            onClick = onRunDoctor,
                            enabled = !state.isInstalling,
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Default.Usb, contentDescription = null, tint = AccentBlue)
                            Spacer(Modifier.width(6.dp))
                            Text("USB Doctor", color = Color.White)
                        }
                    }

                    OutlinedButton(
                        onClick = onRunPwnOnly,
                        enabled = !state.isInstalling && !state.isLoadingBundle,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Pwn DFU Only", color = Color.White)
                    }
                }
            }

            // USB inventory includes every host-mode device, not just Apple TV.
            SectionCard(title = "USB DIAGNOSTICS  •  ${state.usbInventory.size} DEVICES") {
                if (state.usbInventory.isEmpty()) {
                    Text("No USB host devices detected. Connect a device through OTG and refresh.", color = TextMuted, fontSize = 12.sp)
                } else {
                    state.usbInventory.forEachIndexed { index, entry ->
                        if (index > 0) HorizontalDivider(color = CardBorder, modifier = Modifier.padding(vertical = 5.dp))
                        Text(
                            entry,
                            color = if (entry.contains("05AC:1227") || entry.contains("0525:1280")) AccentBlue else TextMuted,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "USB inventory comes from Android USB Host. USB Doctor also reads dumpsys usb through Shizuku shell when authorized.",
                    color = TextMuted,
                    fontSize = 10.sp,
                )
            }

            // Advanced boot options
            SectionCard(title = "ADVANCED OPTIONS") {
                ToggleRow(
                    title = "Experimental RGBOUT Display Bootloader",
                    subtitle = "Use only if HDMI stays black with the standard bootloader",
                    checked = state.useDisplayBootloader,
                    enabled = !state.isInstalling && (state.bundle?.hasDisplayBootloader != false),
                    onCheckedChange = onToggleDisplayBootloader,
                )
                HorizontalDivider(color = CardBorder, modifier = Modifier.padding(vertical = 6.dp))
                ToggleRow(
                    title = "Auto-install Latest Release",
                    subtitle = "Downloads the newest CodimaOS on launch and starts when the Apple TV appears; Shizuku enables silent USB access",
                    checked = state.autoInstallLatest,
                    enabled = !state.isInstalling,
                    onCheckedChange = onToggleAutoInstall,
                )
                HorizontalDivider(color = CardBorder, modifier = Modifier.padding(vertical = 6.dp))
                ToggleRow(
                    title = "Skip Bundle SHA-256 Verification",
                    subtitle = "Skips manifest file-list checks only; the standard openiBoot SHA-256 and size pin is still enforced.",
                    checked = state.skipVerify,
                    enabled = !state.isInstalling && !state.isLoadingBundle,
                    onCheckedChange = onToggleSkipVerify,
                )
                if (state.bundle?.isSeparateInitramfs == true) {
                    HorizontalDivider(color = CardBorder, modifier = Modifier.padding(vertical = 6.dp))
                    ToggleRow(
                        title = "Send Separate Initramfs",
                        subtitle = "Required when bundle initramfs is not embedded",
                        checked = state.externalInitrd,
                        enabled = !state.isInstalling,
                        onCheckedChange = onToggleExternalInitrd,
                    )
                }
            }

            // 4. Primary Install Button & Progress
            if (state.isInstalling) {
                Button(
                    onClick = onCancelInstall,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = AccentRed),
                ) {
                    Text("Cancel Installation", fontWeight = FontWeight.Bold, color = Color.White)
                }
            } else {
                Button(
                    onClick = onStartInstall,
                    enabled = state.bundle != null && !state.isLoadingBundle,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AccentGreen,
                        disabledContainerColor = Color(0xFF1E293B),
                    ),
                ) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, tint = Color.Black)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "Install & Boot CodimaOS",
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp,
                        color = if (state.bundle != null) Color.Black else TextMuted,
                    )
                }
            }

            if (state.isInstalling || state.installSucceeded || state.errorMessage != null) {
                SectionCard(title = "INSTALLATION PROGRESS") {
                    InstallStep.entries.forEach { step ->
                        val isDone = step in state.completedSteps
                        val isCurrent = step == state.currentStep && state.isInstalling
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(vertical = 3.dp),
                        ) {
                            when {
                                isDone -> Icon(
                                    Icons.Default.CheckCircle,
                                    contentDescription = null,
                                    tint = AccentGreen,
                                    modifier = Modifier.size(16.dp),
                                )
                                isCurrent -> CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = AccentBlue,
                                )
                                else -> Box(
                                    modifier = Modifier
                                        .size(16.dp)
                                        .padding(4.dp)
                                        .clip(CircleShape)
                                        .background(CardBorder),
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Text(
                                step.label,
                                color = when {
                                    isDone -> AccentGreen
                                    isCurrent -> Color.White
                                    else -> TextMuted
                                },
                                fontSize = 13.sp,
                                fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                            )
                        }
                    }

                    if (state.transferTotal > 0) {
                        Spacer(Modifier.height(8.dp))
                        val progress = (state.transferSent.toFloat() / state.transferTotal.toFloat())
                            .coerceIn(0f, 1f)
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth(),
                            color = AccentBlue,
                            trackColor = CardBorder,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "${(progress * 100).toInt()}% (${InstallerEngine.formatSize(state.transferSent)} / ${InstallerEngine.formatSize(state.transferTotal)})",
                            color = TextMuted,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }

                    if (state.installSucceeded) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Boot command sent. Keep USB connected (tethered boot) and check the Apple TV HDMI output.",
                            color = AccentGreen,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp,
                        )
                    }

                    state.errorMessage?.let { err ->
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.Top) {
                            Icon(
                                Icons.Default.Warning,
                                contentDescription = null,
                                tint = AccentRed,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(err, color = AccentRed, fontSize = 13.sp)
                        }
                    }
                }
            }

            // 5. Console Log Card
            SectionCard(
                title = "LIVE CONSOLE",
                trailing = {
                    Row {
                        IconButton(
                            onClick = {
                                clipboard.setText(AnnotatedString(state.logs.joinToString("\n")))
                            },
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(
                                Icons.Default.ContentCopy,
                                contentDescription = "Copy log",
                                tint = TextMuted,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        IconButton(
                            onClick = onClearLogs,
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(
                                Icons.Default.DeleteSweep,
                                contentDescription = "Clear log",
                                tint = TextMuted,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                },
            ) {
                val logScroll = rememberScrollState()
                LaunchedEffect(state.logs.size) {
                    logScroll.animateScrollTo(logScroll.maxValue)
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 120.dp, max = 220.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF06080D))
                        .padding(10.dp)
                        .verticalScroll(logScroll),
                ) {
                    if (state.logs.isEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Default.Terminal,
                                contentDescription = null,
                                tint = TextMuted,
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("Logs will appear here.", color = TextMuted, fontSize = 12.sp)
                        }
                    } else {
                        Text(
                            text = state.logs.joinToString("\n"),
                            color = Color(0xFFCBD5E1),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                        )
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun InstallerHero(state: InstallerUiState) {
    val info = state.deviceInspection
    val connected = info.vidPid != null
    val headline = when {
        state.installSucceeded -> "CodimaOS is ready to boot"
        state.isInstalling -> "Preparing your Apple TV"
        connected -> "Your Apple TV is connected"
        else -> "A new life for Apple TV 2"
    }
    val detail = when {
        state.installSucceeded -> "Keep the USB connection attached for this tethered boot."
        state.isInstalling -> "Keep the phone connected. CodimaOS is being transferred."
        connected -> info.stateLabel
        else -> "Install CodimaOS from your Android phone. No computer required."
    }
    val status = when {
        state.installSucceeded -> "BOOT COMMAND SENT"
        state.isInstalling -> "INSTALLATION IN PROGRESS"
        connected -> "DEVICE DETECTED"
        else -> "WAITING FOR APPLE TV"
    }
    val statusColor = when {
        state.installSucceeded -> AccentGreen
        state.isInstalling -> AccentBlue
        connected -> AccentGreen
        else -> AccentAmber
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(28.dp))
            .background(
                Brush.linearGradient(
                    listOf(Color(0xFF172D49), Color(0xFF101B30), Color(0xFF17152F)),
                ),
            )
            .border(1.dp, Color(0xFF35516F), RoundedCornerShape(28.dp))
            .padding(22.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(statusColor),
            )
            Spacer(Modifier.width(9.dp))
            Text(
                status,
                color = statusColor,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.4.sp,
            )
            Spacer(Modifier.weight(1f))
            Icon(Icons.Default.Tv, contentDescription = null, tint = AccentBlue, modifier = Modifier.size(30.dp))
        }
        Spacer(Modifier.height(26.dp))
        Text(
            headline,
            color = Color.White,
            fontSize = 27.sp,
            lineHeight = 32.sp,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            detail,
            color = Color(0xFFB8C8DB),
            fontSize = 13.sp,
            lineHeight = 19.sp,
        )
        Spacer(Modifier.height(22.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HeroMetric("TARGET", "AppleTV2,1", Modifier.weight(1f))
            HeroMetric("CHIP", "S5L8930", Modifier.weight(1f))
            HeroMetric("METHOD", "USB OTG", Modifier.weight(1f))
        }
    }
}

@Composable
private fun HeroMetric(label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0x332D4C70))
            .padding(horizontal = 10.dp, vertical = 11.dp),
    ) {
        Text(label, color = Color(0xFF8DA9C7), fontSize = 9.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
        Spacer(Modifier.height(4.dp))
        Text(value, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun SectionCard(
    title: String,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = CardDark),
        shape = RoundedCornerShape(22.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, CardBorder, RoundedCornerShape(22.dp)),
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    title,
                    color = AccentBlue,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                )
                trailing?.invoke()
            }
            Spacer(Modifier.height(8.dp))
            content()
        }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = TextMuted, fontSize = 11.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
        )
    }
}
