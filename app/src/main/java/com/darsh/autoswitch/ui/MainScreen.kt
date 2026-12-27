package com.darsh.autoswitch.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings as SystemSettings
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DirectionsWalk
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AdminPanelSettings
import androidx.compose.material.icons.rounded.BatterySaver
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.BluetoothConnected
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeveloperMode
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.HourglassEmpty
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.Map
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.PauseCircle
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SettingsEthernet
import androidx.compose.material.icons.rounded.SignalCellularAlt
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.darsh.autoswitch.Actions
import com.darsh.autoswitch.BtDevice
import com.darsh.autoswitch.Commands
import com.darsh.autoswitch.Engine
import com.darsh.autoswitch.Geo
import com.darsh.autoswitch.Helper
import com.darsh.autoswitch.HelperSetupService
import com.darsh.autoswitch.LeaveDevice
import com.darsh.autoswitch.LogEntry
import com.darsh.autoswitch.Mode
import com.darsh.autoswitch.Perms
import com.darsh.autoswitch.PhoneMaker
import com.darsh.autoswitch.Platform
import com.darsh.autoswitch.Presence
import com.darsh.autoswitch.Settings
import com.darsh.autoswitch.Shell
import com.darsh.autoswitch.ShizukuStatus
import com.darsh.autoswitch.StateInfo
import com.darsh.autoswitch.Store
import com.darsh.autoswitch.Switcher
import com.darsh.autoswitch.Toggle
import com.darsh.autoswitch.WifiHelper
import com.darsh.autoswitch.WatcherService
import com.darsh.autoswitch.WirelessAdb
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import androidx.compose.material3.Surface
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

private const val SHIZUKU_DOWNLOAD = "https://shizuku.rikka.app/download/"

private data class Checks(
    /** What you chose to switch with. */
    val switcher: Switcher,
    val shizuku: ShizukuStatus,
    val helper: Boolean,
    /** The helper isn't running, but AutoSwitch can start it over the local port when it's needed. */
    val standby: Boolean,
    val fine: Boolean,
    val background: Boolean,
    val locationOn: Boolean,
    val battery: Boolean,
    val notifications: Boolean,
    val makerDone: Boolean,
) {
    companion object {
        fun read(ctx: Context, switcher: Switcher, helper: Boolean, standby: Boolean) = Checks(
            switcher = switcher,
            shizuku = Shell.shizukuStatus(),
            helper = helper,
            standby = standby,
            fine = Perms.fineLocation(ctx),
            background = Perms.backgroundLocation(ctx),
            locationOn = Perms.locationOn(ctx),
            battery = Perms.batteryUnrestricted(ctx),
            notifications = Perms.notifications(ctx),
            makerDone = PhoneMaker.current == null || Store.makerDone,
        )
    }

    val wireless get() = switcher == Switcher.HELPER

    /** Something can run the switches: what you chose, or Shizuku standing in for Wireless debugging. */
    val canSwitch get() = (wireless && (helper || standby)) || shizuku == ShizukuStatus.READY

    val pending get() = listOf(
        canSwitch, fine, background || !fine, battery, notifications, makerDone,
    ).count { !it }
}

private fun Toggle.icon(): ImageVector = when (this) {
    Toggle.MOBILE_DATA -> Icons.Rounded.SignalCellularAlt
    Toggle.BLUETOOTH -> Icons.Rounded.Bluetooth
    Toggle.WIFI -> Icons.Rounded.Wifi
    Toggle.BATTERY_SAVER -> Icons.Rounded.BatterySaver
    Toggle.LOCATION -> Icons.Rounded.LocationOn
}

/** For switching started on the screen. It has to go on when Android redraws the screen halfway,
 *  which Battery Saver causes by switching the dark theme too. */
private val work = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

/** Messages for the bar at the bottom. They wait here while the screen is redrawn. */
private val messages = Channel<String>(Channel.BUFFERED)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(tick: Int) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by Store.settings.collectAsStateWithLifecycle()
    val state by Store.state.collectAsStateWithLifecycle()
    val log by Store.log.collectAsStateWithLifecycle()
    val sleeping by Store.sleepActive.collectAsStateWithLifecycle()
    val wifiOffAtHome by Store.wifiOffAtHome.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }

    val helperRunning by Helper.running.collectAsStateWithLifecycle()
    val adb by WirelessAdb.status.collectAsStateWithLifecycle()
    var localTick by remember { mutableIntStateOf(0) }
    val standby by WirelessAdb.standby.collectAsStateWithLifecycle()
    val switcher by Store.switcher.collectAsStateWithLifecycle()
    val standIn by Store.standIn.collectAsStateWithLifecycle()
    val checks = remember(tick, localTick, switcher, helperRunning, standby) { Checks.read(ctx, switcher, helperRunning, standby) }
    var currentSsid by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(tick, localTick) {
        if (Helper.ping(ctx) == null) {
            WirelessAdb.refreshStandby(ctx)
            WatcherService.instance?.poke() // starts it again if you're home
        }
        currentSsid = WifiHelper.snapshot(ctx).known.firstOrNull()
    }
    // Pairing finished in the background: refresh what the screen shows.
    LaunchedEffect(adb.phase) { if (adb.phase == WirelessAdb.Phase.READY) localTick++ }

    fun rearm() {
        work.launch { Engine.arm(ctx.applicationContext, fromUi = true) }
    }

    fun change(rearm: Boolean = false, f: (Settings) -> Settings) {
        Store.update(f)
        if (rearm) rearm()
    }

    LaunchedEffect(Unit) { for (m in messages) snackbar.showSnackbar(m) }

    fun toast(msg: String) {
        messages.trySend(msg)
    }

    /** The Test buttons. */
    fun test(title: String, actions: Map<Toggle, Mode>, connect: BtDevice? = null) {
        work.launch {
            val r = Actions.run(ctx.applicationContext, actions)
            Store.log(title, Actions.summarize(r), r.all { it.ok })
            toast(Actions.summarize(r))
            // The Test button for leaving connects your device too, once.
            if (connect == null) return@launch
            val problem = LeaveDevice.connect(connect)
            val text = if (problem == null) "Connected to ${connect.name}" else "${connect.name} didn't connect: $problem"
            Store.log("Test: connect a device", "$text.", problem == null)
            toast(text)
        }
    }

    val refreshAndArm: (Any?) -> Unit = {
        localTick++
        rearm()
    }
    val settingsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult(), refreshAndArm)

    fun startSetup() {
        WirelessAdb.startSetup(ctx)
        // The details are in a card further down, so say what's wrong here too.
        WirelessAdb.status.value.takeIf { it.phase == WirelessAdb.Phase.FAILED }?.let { toast(it.msg) }
    }

    // After two refusals Android answers "no" by itself, without asking. Then only the app's settings page helps.
    var askedAt by remember { mutableLongStateOf(0L) }
    fun answered(granted: Boolean) {
        localTick++
        rearm()
        if (!granted && SystemClock.elapsedRealtime() - askedAt < 500) {
            val page = Intent(SystemSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))
            runCatching { settingsLauncher.launch(page) }
        }
    }
    val bgLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission(), ::answered)
    var setupAfterNotifications by remember { mutableStateOf(false) }
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        answered(granted)
        if (setupAfterNotifications) {
            setupAfterNotifications = false
            if (granted) startSetup()
            else toast("Allow notifications: the pairing code is typed into one.")
        }
    }
    fun requestBackground() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        askedAt = SystemClock.elapsedRealtime()
        bgLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
    }
    val fineLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val granted = it[Manifest.permission.ACCESS_FINE_LOCATION] == true
        answered(granted)
        // Android leaves "Allow all the time" out of its first question, so go on to the second.
        if (granted && !Perms.backgroundLocation(ctx)) requestBackground()
    }

    /** With the helper or Shizuku there, AutoSwitch can allow itself what you tapped Allow for. If that fails, [ask] Android. */
    fun allow(commands: List<List<String>>, done: () -> Boolean, ask: () -> Unit) {
        if (!checks.canSwitch) return ask()
        scope.launch {
            if (Shell.ready() != null) commands.forEach { Shell.exec(it) }
            localTick++
            rearm()
            if (!done()) ask()
        }
    }

    fun askLocation() {
        allow(Commands.ALLOW_LOCATION, { Perms.backgroundLocation(ctx) }) {
            scope.launch {
                // Some installer apps keep "Allow all the time" from what they install: Android then refuses it to everyone.
                if (Shell.available() && Shell.exec(Commands.LOCATION_FLAGS).out.contains("APPLY_RESTRICTION")) {
                    toast("The app you installed AutoSwitch with blocked this. AutoSwitch installs itself again and is back in a moment.")
                    delay(3_000) // time to read that
                    Shell.exec(Commands.REINSTALL)
                    delay(60_000)
                    // Still here, so it wasn't installed again.
                    toast("That didn't work. Install the APK again with your phone's own installer.")
                } else if (Perms.fineLocation(ctx)) {
                    requestBackground()
                } else {
                    askedAt = SystemClock.elapsedRealtime()
                    fineLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                }
            }
        }
    }
    val requestFine: () -> Unit = { askLocation() }

    val openShizuku: () -> Unit = {
        when (checks.shizuku) {
            ShizukuStatus.NOT_RUNNING -> {
                val open = Shell.shizukuApp(ctx) ?: Intent(Intent.ACTION_VIEW, Uri.parse(SHIZUKU_DOWNLOAD))
                runCatching { ctx.startActivity(open) }.onFailure { toast("Shizuku isn't installed") }
            }
            ShizukuStatus.NO_PERMISSION -> runCatching {
                // Refused for good: only Shizuku's own list of apps can allow it now.
                val open = if (Shizuku.shouldShowRequestPermissionRationale()) Shell.shizukuApp(ctx) else null
                if (open != null) ctx.startActivity(open) else Shizuku.requestPermission(7)
            }
            ShizukuStatus.READY -> Unit
        }
    }
    // The pairing code goes into a notification, so ask for notifications first on Android 13+.
    val setUpHelper: () -> Unit = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !checks.notifications) {
            setupAfterNotifications = true
            askedAt = SystemClock.elapsedRealtime()
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startSetup()
        }
    }

    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(title = { Text("AutoSwitch") }, scrollBehavior = scrollBehavior)
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        LazyColumn(
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp,
                top = padding.calculateTopPadding() + 4.dp,
                bottom = padding.calculateBottomPadding() + 32.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // The keys keep your place when a card above appears or goes away.
            item(key = "status") {
                StatusCard(settings, state, sleeping, wifiOffAtHome) { on ->
                    if (on) Store.setPresence(Presence.UNKNOWN, "")
                    change(rearm = true) { it.copy(enabled = on) }
                }
            }

            if (checks.pending > 0) {
                item(key = "setup") {
                    SetupCard(
                        checks = checks,
                        paired = WirelessAdb.supported && WirelessAdb.paired(ctx),
                        onSwitching = {
                            when {
                                !checks.wireless -> openShizuku()
                                WirelessAdb.paired(ctx) -> HelperSetupService.start(ctx)
                                else -> setUpHelper()
                            }
                        },
                        onFine = requestFine,
                        onBackground = {
                            askLocation()
                        },
                        onLocationOn = {
                            settingsLauncher.launch(Intent(SystemSettings.ACTION_LOCATION_SOURCE_SETTINGS))
                        },
                        onBattery = {
                            @SuppressLint("BatteryLife")
                            val i = Intent(SystemSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                                .setData(Uri.parse("package:${ctx.packageName}"))
                            allow(Commands.ALLOW_BATTERY, { Perms.batteryUnrestricted(ctx) }) {
                                runCatching { settingsLauncher.launch(i) }
                            }
                        },
                        onNotifications = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                allow(Commands.ALLOW_NOTIFICATIONS, { Perms.notifications(ctx) }) {
                                    askedAt = SystemClock.elapsedRealtime()
                                    notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }
                            }
                        },
                        onMaker = {
                            if (PhoneMaker.current?.open(ctx) != true) toast("Couldn't open that page. The steps are on the card.")
                        },
                        onMakerDone = {
                            Store.makerDone = true
                            localTick++
                        },
                    )
                }
            }

            item(key = "networks") {
                NetworksCard(
                    settings = settings,
                    currentSsid = currentSsid,
                    canSeeNames = currentSsid != null || (checks.fine && checks.locationOn),
                    onAdd = { ssid ->
                        val name = ssid.trim()
                        if (name.isNotEmpty() && name !in settings.ssids) {
                            change(rearm = true) { it.copy(ssids = it.ssids + name) }
                        }
                    },
                    onRemove = { ssid -> change(rearm = true) { it.copy(ssids = it.ssids - ssid) } },
                    onNeedLocation = requestFine,
                )
            }

            item(key = "triggers") {
                TriggersCard(
                    settings = settings,
                    onWifiLeave = { on -> change(rearm = true) { it.copy(wifiLeaveEnabled = on) } },
                    onDelay = { sec -> change { it.copy(leaveDelaySec = sec) } },
                    onLocation = { on ->
                        change(rearm = true) { it.copy(locationEnabled = on) }
                        if (on && !checks.fine) requestFine()
                    },
                    onRadius = { r -> change(rearm = true) { it.copy(radiusM = r) } },
                    onPlace = { lat, lng -> change(rearm = true) { it.copy(lat = lat, lng = lng) } },
                    onUseCurrent = { done ->
                        if (!checks.fine) {
                            requestFine()
                            done()
                        } else {
                            scope.launch {
                                val here = Geo.currentLocation(ctx)
                                if (here == null) toast("Couldn't get your location. Is Location on?")
                                else change(rearm = true) { it.copy(lat = here.first, lng = here.second) }
                                done()
                            }
                        }
                    },
                    onOpenMap = { lat, lng ->
                        val uri = Uri.parse("geo:$lat,$lng?q=$lat,$lng(Your place)")
                        runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                            .onFailure { toast("No maps app found") }
                    },
                )
            }

            item(key = "leave") {
                ActionsCard(
                    title = "When I leave",
                    subtitle = "When you lose your Wi-Fi, or leave your place while Wi-Fi is off.",
                    actions = settings.leaveActions,
                    warning = if (settings.leaveActions[Toggle.WIFI] == Mode.OFF)
                        "With Wi-Fi off, AutoSwitch can't see you get back home until you turn Wi-Fi on again." else null,
                    onChange = { t, m -> change { it.copy(leaveActions = it.leaveActions + (t to m)) } },
                    onRun = { test("Test: leave switches", settings.effectiveLeaveActions, settings.leaveDevice) },
                    locked = if (settings.leaveDevice != null) mapOf(Toggle.BLUETOOTH to Mode.ON) else emptyMap(),
                    lockedNote = "Bluetooth always comes on, so your device can connect.",
                    extra = {
                        if (LeaveDevice.supported) {
                            DeviceRow(
                                device = settings.leaveDevice,
                                onChoose = { d ->
                                    LeaveDevice.cancel(ctx)
                                    change { it.copy(leaveDevice = d) }
                                },
                                onTurnOn = {
                                    val r = Actions.run(ctx.applicationContext, mapOf(Toggle.BLUETOOTH to Mode.ON))
                                    if (r.any { !it.ok }) toast(Actions.summarize(r))
                                },
                            )
                        }
                    },
                )
            }

            item(key = "back") {
                ActionsCard(
                    title = "When I'm back on my Wi-Fi",
                    subtitle = "Only reconnecting to your Wi-Fi counts, not entering the place.",
                    actions = settings.returnActions,
                    noOff = setOf(Toggle.LOCATION),
                    warning = if (settings.returnActions[Toggle.WIFI] == Mode.OFF)
                        "Turning Wi-Fi off when you get home would count as leaving straight away." else null,
                    onChange = { t, m -> change { it.copy(returnActions = it.returnActions + (t to m)) } },
                    onRun = { test("Test: back-home switches", settings.returnActions) },
                )
            }

            item(key = "sleep") {
                SleepCard(
                    settings = settings,
                    onEnabled = { on -> change(rearm = true) { it.copy(sleepEnabled = on) } },
                    onStart = { m -> change(rearm = true) { it.copy(sleepStartMin = m) } },
                    onEnd = { m -> change(rearm = true) { it.copy(sleepEndMin = m) } },
                )
            }

            if (settings.sleepEnabled) {
                item(key = "bedtime") {
                    ActionsCard(
                        title = "At bedtime",
                        subtitle = "Switched when sleep time starts.",
                        actions = settings.sleepActions,
                        noOff = setOf(Toggle.LOCATION),
                        warning = null,
                        onChange = { t, m -> change { it.copy(sleepActions = it.sleepActions + (t to m)) } },
                        onRun = { test("Test: bedtime switches", settings.sleepActions) },
                    )
                }
                item(key = "wake") {
                    ActionsCard(
                        title = "When sleep time ends",
                        subtitle = "Then AutoSwitch checks where you are and applies your home or away switches.",
                        actions = settings.wakeActions,
                        locked = if (settings.sleepActions[Toggle.WIFI] == Mode.OFF) mapOf(Toggle.WIFI to Mode.ON) else emptyMap(),
                        lockedNote = "Wi-Fi always comes back on, because bedtime turns it off.",
                        warning = null,
                        onChange = { t, m -> change { it.copy(wakeActions = it.wakeActions + (t to m)) } },
                        onRun = { test("Test: wake-up switches", settings.effectiveWakeActions) },
                    )
                }
            }

            item(key = "switching") {
                SwitchingCard(
                    checks = checks,
                    standIn = standIn,
                    onChoose = { s ->
                        WirelessAdb.choose(ctx, s)
                        localTick++
                        // Shizuku is there but AutoSwitch may not use it yet: ask right away.
                        if (s == Switcher.SHIZUKU && checks.shizuku == ShizukuStatus.NO_PERMISSION) openShizuku()
                    },
                    paired = remember(localTick, adb.phase, helperRunning) { WirelessAdb.paired(ctx) },
                    adb = adb,
                    onSetUp = setUpHelper,
                    onStart = { HelperSetupService.start(ctx) },
                    onPairAgain = {
                        WirelessAdb.pairAgain()
                        setUpHelper()
                    },
                    onPair = { code -> HelperSetupService.pair(ctx, code) },
                    onLocalPort = { on -> WirelessAdb.setLocalPort(ctx, on) },
                    onStop = {
                        work.launch {
                            WirelessAdb.stopHelper(ctx.applicationContext)
                            toast("Helper stopped. Tap Start to run it again.")
                        }
                    },
                    wirelessOn = remember(localTick, adb) { WirelessAdb.wirelessOn(ctx) },
                    onShizuku = openShizuku,
                )
            }

            item(key = "activity") { ActivityCard(log, onClear = { Store.clearLog() }) }

            item(key = "more") {
                MoreCard(
                    notify = settings.notifyOnRun,
                    onNotify = { on ->
                        change { it.copy(notifyOnRun = on) }
                        if (on && !checks.notifications && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            askedAt = SystemClock.elapsedRealtime()
                            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    },
                )
            }
        }
    }
}

// ---------------------------------------------------------------- building blocks

@Composable
private fun SectionCard(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(Modifier.padding(vertical = 8.dp)) { content() }
    }
}

@Composable
private fun SectionHeader(title: String, subtitle: String? = null, action: (@Composable () -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        action?.invoke()
    }
}

private val clearListItem @Composable get() = ListItemDefaults.colors(containerColor = Color.Transparent)

@Composable
private fun SwitchRow(
    icon: ImageVector, title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit, enabled: Boolean = true,
) {
    ListItem(
        modifier = Modifier.clickable(enabled = enabled) { onChange(!checked) },
        colors = clearListItem,
        leadingContent = { Icon(icon, null) },
        headlineContent = { Text(title) },
        supportingContent = { Text(subtitle) },
        trailingContent = { Switch(checked = checked, onCheckedChange = onChange, enabled = enabled) },
    )
}

// ---------------------------------------------------------------- status

@Composable
private fun StatusCard(settings: Settings, state: StateInfo, sleeping: Boolean, wifiOff: Boolean, onToggle: (Boolean) -> Unit) {
    val on = settings.enabled
    val (icon, headline, body) = when {
        !on -> Triple(Icons.Rounded.PauseCircle, "Paused", "Nothing will switch until you turn AutoSwitch on.")
        sleeping -> Triple(
            Icons.Rounded.Bedtime, "Sleeping",
            "Fully stopped until ${formatTime(settings.sleepEndMin)}. Nothing of AutoSwitch runs overnight.",
        )
        settings.ssids.isEmpty() ->
            Triple(Icons.Rounded.HourglassEmpty, "Almost ready", "Add your Wi-Fi network below.")
        state.presence == Presence.HOME && wifiOff ->
            Triple(
                Icons.Rounded.Home, "Home, Wi-Fi off",
                if (settings.locationEnabled && settings.hasPlace) "Turning Wi-Fi off isn't leaving. Your place tells when you leave."
                else "Turning Wi-Fi off isn't leaving. Set a place below so AutoSwitch can tell when you leave.",
            )
        state.presence == Presence.HOME ->
            Triple(Icons.Rounded.Home, "Home", "On ${state.detail}. Switches when you leave.")
        state.presence == Presence.AWAY ->
            Triple(
                Icons.AutoMirrored.Rounded.DirectionsWalk, "Away",
                (if (state.detail.startsWith("Left")) "${state.detail} ${timeAgo(state.since)}." else "${state.detail}.") +
                    " Switches back when you reconnect to your Wi-Fi.",
            )
        else -> Triple(Icons.Rounded.HourglassEmpty, "Waiting", "Connect to one of your Wi-Fi networks to start.")
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (on) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = if (on) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, null, Modifier.size(40.dp))
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(headline, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                Text(body, style = MaterialTheme.typography.bodyMedium)
            }
            Spacer(Modifier.width(12.dp))
            Switch(checked = on, onCheckedChange = onToggle)
        }
    }
}

private fun timeAgo(t: Long): String =
    if (t <= 0) "" else DateUtils.getRelativeTimeSpanString(t, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()
        .replaceFirstChar { it.lowercase(Locale.getDefault()) }

// ---------------------------------------------------------------- setup

@Composable
private fun SetupCard(
    checks: Checks,
    paired: Boolean,
    onSwitching: () -> Unit,
    onFine: () -> Unit,
    onBackground: () -> Unit,
    onLocationOn: () -> Unit,
    onBattery: () -> Unit,
    onNotifications: () -> Unit,
    onMaker: () -> Unit,
    onMakerDone: () -> Unit,
) {
    val maker = PhoneMaker.current
    SectionCard {
        SectionHeader("Finish setting up", "${checks.pending} left. AutoSwitch needs these to work in the background.")
        SetupRow(
            done = checks.canSwitch,
            icon = Icons.Rounded.DeveloperMode,
            title = when {
                checks.wireless -> if (paired) "Start the built-in helper" else "Set up Wireless debugging"
                checks.shizuku == ShizukuStatus.NO_PERMISSION -> "Allow Shizuku access"
                else -> "Start Shizuku"
            },
            body = when {
                checks.wireless && paired -> "It's paired but not running, so AutoSwitch can't switch anything yet."
                checks.wireless -> "Lets AutoSwitch switch mobile data and Bluetooth. Pair once, no computer or other app needed. " +
                    "(Or pick Shizuku under \"How it switches\".)"
                checks.shizuku == ShizukuStatus.NO_PERMISSION -> "Shizuku is running. Allow AutoSwitch to use it."
                else -> "Switches mobile data and Bluetooth for you. Shizuku+ works too." +
                    if (WirelessAdb.supported) " (Or pick Wireless debugging under \"How it switches\".)" else ""
            },
            button = when {
                checks.wireless -> if (paired) "Start" else "Set up"
                checks.shizuku == ShizukuStatus.NO_PERMISSION -> "Allow"
                else -> "Open"
            },
            onClick = onSwitching,
        )
        SetupRow(
            checks.fine, Icons.Rounded.LocationOn, "Allow location",
            "Android only shares Wi-Fi names with apps that have it. " +
                if (checks.canSwitch) "Tap Allow and AutoSwitch turns on \"Allow all the time\" for you."
                else "Pick \"While using the app\" first. The next page has \"Allow all the time\".",
            "Allow", onFine,
        )
        // One question at a time: the first one leads here.
        SetupRow(
            checks.background || !checks.fine, Icons.Rounded.LocationOn, "Allow location all the time",
            "Reads the Wi-Fi name and watches your place while AutoSwitch is closed. " +
                if (checks.canSwitch) "Tap Allow and AutoSwitch turns on \"Allow all the time\" for you."
                else "Pick \"Allow all the time\" on the page that opens. Not there? Do the step above first, then tap Allow again.",
            "Allow", onBackground,
        )
        SetupRow(
            checks.battery, Icons.Rounded.BatterySaver, "Set battery use to Unrestricted",
            "Lets Android restart the Wi-Fi watcher in the background. It costs nothing because AutoSwitch sleeps until Wi-Fi changes.",
            "Allow", onBattery,
        )
        maker?.let {
            SetupRow(checks.makerDone, Icons.Rounded.Bolt, "Let ${it.name} keep it running", it.steps, "Open", onMaker, onMakerDone)
        }
        SetupRow(checks.notifications, Icons.Rounded.Notifications, "Allow notifications (optional)", "To tell you when it switches something.", "Allow", onNotifications)
    }
}

@Composable
private fun SetupRow(
    done: Boolean, icon: ImageVector, title: String, body: String, button: String, onClick: () -> Unit,
    onDone: (() -> Unit)? = null,
) {
    if (done) return
    ListItem(
        colors = clearListItem,
        leadingContent = { Icon(icon, null, tint = MaterialTheme.colorScheme.primary) },
        headlineContent = { Text(title) },
        supportingContent = { Text(body) },
        trailingContent = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                FilledTonalButton(onClick = onClick) { Text(button) }
                onDone?.let { TextButton(onClick = it) { Text("Done") } }
            }
        },
    )
}

// ---------------------------------------------------------------- networks

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun NetworksCard(
    settings: Settings,
    currentSsid: String?,
    canSeeNames: Boolean,
    onAdd: (String) -> Unit,
    onRemove: (String) -> Unit,
    onNeedLocation: () -> Unit,
) {
    var showDialog by remember { mutableStateOf(false) }
    SectionCard {
        SectionHeader(
            "Your Wi-Fi networks",
            "Leaving all of them counts as leaving. Connecting to any of them counts as being back.",
        )
        Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
            if (settings.ssids.isEmpty()) {
                Text(
                    "No networks yet.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    settings.ssids.forEach { ssid ->
                        InputChip(
                            selected = ssid == currentSsid,
                            onClick = { },
                            label = { Text(ssid, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            leadingIcon = { Icon(Icons.Rounded.Wifi, null, Modifier.size(18.dp)) },
                            trailingIcon = {
                                Icon(
                                    Icons.Rounded.Close, "Remove $ssid",
                                    Modifier.size(18.dp).clickable { onRemove(ssid) },
                                )
                            },
                        )
                    }
                }
            }
            Spacer(Modifier.size(8.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (currentSsid != null && currentSsid !in settings.ssids) {
                    FilledTonalButton(onClick = { onAdd(currentSsid) }) {
                        Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Add $currentSsid", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                OutlinedButton(onClick = { showDialog = true }) {
                    Text(if (settings.ssids.isEmpty() && currentSsid == null) "Add a network" else "Add another")
                }
            }
            if (!canSeeNames) {
                Text(
                    "Allow location and turn it on to see the current Wi-Fi name",
                    Modifier.padding(top = 12.dp).clickable(onClick = onNeedLocation),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
    if (showDialog) {
        AddNetworkDialog(
            existing = settings.ssids,
            onDismiss = { showDialog = false },
            onAdd = {
                onAdd(it)
                showDialog = false
            },
        )
    }
}

@Composable
private fun AddNetworkDialog(existing: List<String>, onDismiss: () -> Unit, onAdd: (String) -> Unit) {
    val ctx = LocalContext.current
    var name by remember { mutableStateOf("") }
    val nearby = remember { WifiHelper.nearby(ctx).filter { it !in existing }.take(12) }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.Wifi, null) },
        title = { Text("Add a Wi-Fi network") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Network name (exactly as shown)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (nearby.isNotEmpty()) {
                    Spacer(Modifier.size(12.dp))
                    Text("Nearby", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    nearby.forEach { ssid ->
                        ListItem(
                            modifier = Modifier.clickable { onAdd(ssid) },
                            colors = clearListItem,
                            leadingContent = { Icon(Icons.Rounded.Wifi, null) },
                            headlineContent = { Text(ssid) },
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onAdd(name) }, enabled = name.isNotBlank()) { Text("Add") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

// ---------------------------------------------------------------- triggers

@Composable
private fun TriggersCard(
    settings: Settings,
    onWifiLeave: (Boolean) -> Unit,
    onDelay: (Int) -> Unit,
    onLocation: (Boolean) -> Unit,
    onRadius: (Int) -> Unit,
    onPlace: (Double, Double) -> Unit,
    onUseCurrent: (done: () -> Unit) -> Unit,
    onOpenMap: (Double, Double) -> Unit,
) {
    SectionCard {
        SectionHeader("What counts as leaving")
        SwitchRow(
            Icons.Rounded.WifiOff, "Leaving my Wi-Fi",
            "When you lose all of your networks while Wi-Fi is on. Switching Wi-Fi off yourself doesn't count.",
            settings.wifiLeaveEnabled, onWifiLeave,
        )
        AnimatedVisibility(settings.wifiLeaveEnabled) {
            var index by remember(settings.leaveDelaySec) {
                mutableFloatStateOf(DELAYS.indices.minBy { kotlin.math.abs(DELAYS[it] - settings.leaveDelaySec) }.toFloat())
            }
            Column(Modifier.padding(start = 56.dp, end = 24.dp)) {
                Text(
                    "Wait ${formatDelay(DELAYS[index.toInt()])} before switching",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Slider(
                    value = index,
                    onValueChange = { index = it },
                    onValueChangeFinished = { onDelay(DELAYS[index.toInt()]) },
                    valueRange = 0f..(DELAYS.size - 1).toFloat(),
                    steps = DELAYS.size - 2,
                )
                Text(
                    "A short drop in signal won't switch anything if the Wi-Fi comes back in time.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        HorizontalDivider(Modifier.padding(vertical = 8.dp, horizontal = 16.dp))

        SwitchRow(
            Icons.Rounded.LocationOn, "Use a place while Wi-Fi is off",
            "If you switch Wi-Fi off at home, leaving this place counts as leaving instead. " +
                "Location is only used while Wi-Fi is off, and AutoSwitch turns it on if needed.",
            settings.locationEnabled, onLocation,
        )
        AnimatedVisibility(settings.locationEnabled) {
            var radius by remember(settings.radiusM) { mutableFloatStateOf(settings.radiusM.toFloat()) }
            var locating by remember { mutableStateOf(false) }
            var editing by remember { mutableStateOf(false) }
            Column(Modifier.padding(start = 56.dp, end = 24.dp)) {
                if (settings.hasPlace) {
                    Text(
                        String.format(Locale.US, "%.5f, %.5f", settings.lat, settings.lng),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                } else {
                    Text(
                        "No place set yet. Go there and tap \"Use my location\".",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.size(8.dp))
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        onClick = {
                            locating = true
                            onUseCurrent { locating = false }
                        },
                        enabled = !locating,
                    ) {
                        if (locating) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        else Icon(Icons.Rounded.MyLocation, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Use my location")
                    }
                    OutlinedButton(onClick = { editing = true }) {
                        Icon(Icons.Rounded.Edit, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Type it")
                    }
                    if (settings.hasPlace) {
                        OutlinedButton(onClick = { onOpenMap(settings.lat!!, settings.lng!!) }) {
                            Icon(Icons.Rounded.Map, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Map")
                        }
                    }
                }
                Spacer(Modifier.size(8.dp))
                Text("Circle size: ${formatDistance(radius.toInt())}", style = MaterialTheme.typography.bodyMedium)
                Slider(
                    value = radius,
                    onValueChange = { radius = it },
                    onValueChangeFinished = { onRadius((radius / 50).toInt() * 50) },
                    valueRange = 100f..2000f,
                )
                Text(
                    "Bigger circles are more reliable. Below about 150 m, location drift can cause false alarms.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (editing) {
                PlaceDialog(
                    lat = settings.lat, lng = settings.lng,
                    onDismiss = { editing = false },
                    onSave = { la, ln ->
                        onPlace(la, ln)
                        editing = false
                    },
                )
            }
        }

        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.Info, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(12.dp))
            Text(
                "Coming back is detected only by reconnecting to your Wi-Fi, never by the place.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun PlaceDialog(lat: Double?, lng: Double?, onDismiss: () -> Unit, onSave: (Double, Double) -> Unit) {
    var latText by remember { mutableStateOf(lat?.toString() ?: "") }
    var lngText by remember { mutableStateOf(lng?.toString() ?: "") }
    // Accept "12.34, 56.78" pasted into the first box too.
    val pasted = latText.split(',').map { it.trim() }.takeIf { it.size == 2 }
    val la = (pasted?.get(0) ?: latText).trim().toDoubleOrNull()
    val ln = (pasted?.get(1) ?: lngText).trim().toDoubleOrNull()
    val valid = la != null && ln != null && la in -90.0..90.0 && ln in -180.0..180.0
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.LocationOn, null) },
        title = { Text("Set the place") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Tip: long-press a spot in Google Maps to copy its coordinates, then paste them here.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = latText, onValueChange = { latText = it },
                    label = { Text("Latitude") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                )
                OutlinedTextField(
                    value = lngText, onValueChange = { lngText = it },
                    label = { Text("Longitude") }, singleLine = true,
                    enabled = pasted == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                )
            }
        },
        confirmButton = { TextButton(onClick = { onSave(la!!, ln!!) }, enabled = valid) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private val DELAYS = listOf(5, 10, 20, 30, 45, 60, 90, 120, 180, 300)

// ---------------------------------------------------------------- sleep time

@Composable
private fun SleepCard(
    settings: Settings,
    onEnabled: (Boolean) -> Unit,
    onStart: (Int) -> Unit,
    onEnd: (Int) -> Unit,
) {
    var picking by remember { mutableStateOf<String?>(null) }
    SectionCard {
        SwitchRow(
            Icons.Rounded.Bedtime, "Sleep time",
            "Every night AutoSwitch stops completely: no watcher, no location, no Wi-Fi wake-ups. " +
                "One alarm in the morning starts it again.",
            settings.sleepEnabled, onEnabled,
        )
        AnimatedVisibility(settings.sleepEnabled) {
            Column(Modifier.padding(start = 56.dp, end = 24.dp, bottom = 8.dp)) {
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { picking = "start" }) { Text("From ${formatTime(settings.sleepStartMin)}") }
                    OutlinedButton(onClick = { picking = "end" }) { Text("To ${formatTime(settings.sleepEndMin)}") }
                }
                val minutes = Math.floorMod(settings.sleepEndMin - settings.sleepStartMin, 24 * 60)
                Text(
                    if (minutes == 0) "Pick different start and end times."
                    else "${formatDuration(minutes)} every night with no battery use from AutoSwitch.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    when (picking) {
        "start" -> TimeDialog("Sleep time starts", settings.sleepStartMin, { picking = null }) {
            onStart(it)
            picking = null
        }
        "end" -> TimeDialog("Sleep time ends", settings.sleepEndMin, { picking = null }) {
            onEnd(it)
            picking = null
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimeDialog(title: String, minutes: Int, onCancel: () -> Unit, onPick: (Int) -> Unit) {
    val ctx = LocalContext.current
    val state = rememberTimePickerState(
        initialHour = minutes / 60,
        initialMinute = minutes % 60,
        is24Hour = android.text.format.DateFormat.is24HourFormat(ctx),
    )
    // Same layout as the Material 3 time picker dialog.
    Dialog(onDismissRequest = onCancel, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            tonalElevation = 6.dp,
            modifier = Modifier.width(IntrinsicSize.Min).height(IntrinsicSize.Min),
        ) {
            Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    title,
                    Modifier.fillMaxWidth().padding(bottom = 20.dp),
                    style = MaterialTheme.typography.labelMedium,
                )
                TimePicker(state = state)
                Row(Modifier.fillMaxWidth().height(40.dp), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onCancel) { Text("Cancel") }
                    TextButton(onClick = { onPick(state.hour * 60 + state.minute) }) { Text("OK") }
                }
            }
        }
    }
}

private fun formatTime(minutes: Int): String =
    LocalTime.of(minutes / 60, minutes % 60).format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))

private fun formatDuration(minutes: Int) = when {
    minutes % 60 == 0 -> "${minutes / 60} h"
    minutes < 60 -> "$minutes min"
    else -> "${minutes / 60} h ${minutes % 60} min"
}

private fun formatDelay(sec: Int) = when {
    sec == 0 -> "no time"
    sec < 60 -> "$sec s"
    sec % 60 == 0 -> "${sec / 60} min"
    else -> "${sec / 60} min ${sec % 60} s"
}

private fun formatDistance(m: Int) =
    if (m < 1000) "${(m / 50) * 50} m" else String.format(Locale.US, "%.1f km", m / 1000.0)

// ---------------------------------------------------------------- actions

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ActionsCard(
    title: String,
    subtitle: String,
    actions: Map<Toggle, Mode>,
    warning: String?,
    onChange: (Toggle, Mode) -> Unit,
    onRun: () -> Unit,
    noOff: Set<Toggle> = emptySet(),
    locked: Map<Toggle, Mode> = emptyMap(),
    lockedNote: String? = null,
    extra: @Composable () -> Unit = {},
) {
    SectionCard {
        SectionHeader(title, subtitle) {
            TextButton(onClick = onRun) {
                Icon(Icons.Rounded.PlayArrow, null, Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text("Test")
            }
        }
        Toggle.entries.forEach { t ->
            val lockedMode = locked[t]
            val mode = lockedMode ?: actions[t] ?: Mode.SKIP
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(t.icon(), null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(16.dp))
                Text(t.label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                Spacer(Modifier.width(8.dp))
                val options = listOf(Mode.ON to "On", Mode.OFF to "Off", Mode.SKIP to "Skip")
                SingleChoiceSegmentedButtonRow(Modifier.width(174.dp)) {
                    options.forEachIndexed { i, (m, label) ->
                        // Greyed out: a locked row, or "Off" where it isn't allowed.
                        val allowed = lockedMode == null && !(m == Mode.OFF && t in noOff)
                        SegmentedButton(
                            selected = mode == m,
                            onClick = { onChange(t, m) },
                            enabled = allowed,
                            shape = SegmentedButtonDefaults.itemShape(i, options.size),
                            icon = {},
                        ) {
                            Text(
                                label,
                                color = if (allowed) Color.Unspecified
                                else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                            )
                        }
                    }
                }
            }
        }
        extra()
        if (locked.isNotEmpty() && lockedNote != null) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Info, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(12.dp))
                Text(lockedNote, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (noOff.isNotEmpty()) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Info, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(12.dp))
                Text(
                    "Location can't be turned off here, so your place keeps working if you switch Wi-Fi off.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (warning != null) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.WarningAmber, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(12.dp))
                Text(warning, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

/** "When I leave" can also connect a paired Bluetooth device. */
@Composable
private fun DeviceRow(device: BtDevice?, onChoose: (BtDevice?) -> Unit, onTurnOn: suspend () -> Unit) {
    var choosing by remember { mutableStateOf(false) }
    ListItem(
        modifier = Modifier.clickable { choosing = true },
        colors = clearListItem,
        leadingContent = { Icon(Icons.Rounded.BluetoothConnected, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) },
        headlineContent = { Text(if (device == null) "Connect a Bluetooth device" else "Connect ${device.name}") },
        supportingContent = {
            Text(
                if (device == null) "Off. Tap to choose one of your paired devices."
                else "Tries when you leave, 1 minute later and 2 minutes after that. Then it stops.",
            )
        },
        trailingContent = if (device == null) null else ({
            IconButton(onClick = { onChoose(null) }) { Icon(Icons.Rounded.Close, "Don't connect a device") }
        }),
    )
    if (choosing) {
        DeviceDialog(
            chosen = device,
            onDismiss = { choosing = false },
            onChoose = {
                choosing = false
                onChoose(it)
            },
            onTurnOn = onTurnOn,
        )
    }
}

@Composable
private fun DeviceDialog(chosen: BtDevice?, onDismiss: () -> Unit, onChoose: (BtDevice) -> Unit, onTurnOn: suspend () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(true) }
    var on by remember { mutableStateOf(true) }
    var found by remember { mutableStateOf<LeaveDevice.Found?>(null) }

    suspend fun load() {
        loading = true
        on = Platform.isOn(ctx, Toggle.BLUETOOTH) != false
        found = if (on) LeaveDevice.paired() else null
        loading = false
    }
    LaunchedEffect(Unit) { load() }

    val devices = found?.devices.orEmpty()
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.BluetoothConnected, null) },
        title = { Text("Connect when I leave") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                when {
                    loading -> CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally).size(32.dp))
                    !on -> Text("Bluetooth is off. Turn it on to see your paired devices.")
                    found?.problem != null -> Text("Couldn't read your paired devices: ${found?.problem}.")
                    devices.isEmpty() -> Text("No paired devices yet. Pair one in your phone's Bluetooth settings first.")
                    else -> devices.forEach { d ->
                        ListItem(
                            modifier = Modifier.clickable { onChoose(d) },
                            colors = clearListItem,
                            leadingContent = { RadioButton(selected = d.address == chosen?.address, onClick = { onChoose(d) }) },
                            headlineContent = { Text(d.name) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            if (!loading) {
                when {
                    !on -> TextButton(onClick = {
                        scope.launch {
                            loading = true
                            onTurnOn()
                            load()
                        }
                    }) { Text("Turn on") }
                    found?.problem != null -> TextButton(onClick = { scope.launch { load() } }) { Text("Try again") }
                    devices.isEmpty() -> TextButton(onClick = {
                        onDismiss()
                        runCatching { ctx.startActivity(Intent(SystemSettings.ACTION_BLUETOOTH_SETTINGS)) }
                    }) { Text("Open settings") }
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

// ---------------------------------------------------------------- activity

@Composable
private fun ActivityCard(log: List<LogEntry>, onClear: () -> Unit) {
    val ctx = LocalContext.current
    var expanded by remember { mutableStateOf(false) }
    SectionCard {
        SectionHeader("Activity") {
            if (log.isNotEmpty()) {
                Row {
                    TextButton(onClick = { copyLog(ctx, log) }) { Text("Copy") }
                    TextButton(onClick = onClear) { Text("Clear") }
                }
            }
        }
        if (log.isEmpty()) {
            Text(
                "Nothing yet. Switches and problems show up here.",
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        val shown = if (expanded) log else log.take(5)
        shown.forEach { e ->
            ListItem(
                colors = clearListItem,
                leadingContent = {
                    Icon(
                        if (e.ok) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline, null,
                        tint = if (e.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    )
                },
                overlineContent = {
                    Text(entryTime(ctx, e.time))
                },
                headlineContent = { Text(e.title) },
                supportingContent = if (e.detail.isNotBlank()) ({ Text(e.detail) }) else null,
            )
        }
        if (log.size > 5) {
            TextButton(onClick = { expanded = !expanded }, modifier = Modifier.padding(horizontal = 8.dp)) {
                Text(if (expanded) "Show less" else "Show all ${log.size}")
            }
        }
    }
}

private fun entryTime(ctx: Context, time: Long): String = DateUtils.formatDateTime(
    ctx, time,
    DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH or DateUtils.FORMAT_NO_YEAR,
)

/** Copies the whole log as text, newest first. Android 13+ shows its own "copied" message. */
private fun copyLog(ctx: Context, log: List<LogEntry>) {
    val version = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull()
    val text = buildString {
        appendLine("AutoSwitch $version, Android ${Build.VERSION.RELEASE}, ${Build.MANUFACTURER} ${Build.MODEL}")
        log.forEach { e ->
            append(entryTime(ctx, e.time)).append(if (e.ok) "  " else "  [problem] ").append(e.title)
            if (e.detail.isNotBlank()) append(": ").append(e.detail)
            appendLine()
        }
    }
    val copied = runCatching {
        ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("AutoSwitch activity", text))
    }.isSuccess
    if (!copied || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        Toast.makeText(ctx, if (copied) "Copied" else "Couldn't copy", Toast.LENGTH_SHORT).show()
    }
}

// ---------------------------------------------------------------- more

@Composable
private fun MoreCard(notify: Boolean, onNotify: (Boolean) -> Unit) {
    SectionCard {
        SwitchRow(Icons.Rounded.Notifications, "Tell me when it switches", "A quiet notification, no sound.", notify, onNotify)
        HorizontalDivider(Modifier.padding(vertical = 8.dp, horizontal = 16.dp))
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("How it saves battery", style = MaterialTheme.typography.titleSmall)
            Text(
                "Home and away: a small watcher waits for Wi-Fi to connect, drop or be switched off. It has no timers, " +
                    "doesn't poll and does no scanning, so it uses no CPU until something changes. Android requires " +
                    "it to show a notification, which you can hide by long-pressing it.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Sleep time (optional): nothing runs and nothing is registered. The only thing left is one alarm at each end.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "Place (optional): Google Play services checks your location every few minutes, only while you're " +
                    "home with Wi-Fi switched off. The rest of the time, no location is used.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// ---------------------------------------------------------------- how it switches

@Composable
private fun SwitchingCard(
    checks: Checks,
    standIn: Boolean,
    onChoose: (Switcher) -> Unit,
    paired: Boolean,
    adb: WirelessAdb.Status,
    onSetUp: () -> Unit,
    onStart: () -> Unit,
    onPairAgain: () -> Unit,
    onPair: (String) -> Unit,
    onLocalPort: (Boolean) -> Unit,
    onStop: () -> Unit,
    wirelessOn: Boolean,
    onShizuku: () -> Unit,
) {
    val ctx = LocalContext.current
    val autoRestart = remember(checks, adb) { WirelessAdb.restartsItself(ctx) }
    val stopped = remember(checks, adb) { WirelessAdb.stoppedByYou(ctx) }
    val localPort = remember(checks, adb) { WirelessAdb.localPortOn(ctx) }
    val shizukuInstalled = remember(checks) { Shell.shizukuApp(ctx) != null }
    val busy = adb.phase == WirelessAdb.Phase.PAIRING || adb.phase == WirelessAdb.Phase.STARTING
    SectionCard {
        SectionHeader(
            "How it switches",
            "Android doesn't let apps switch mobile data, Bluetooth or Wi-Fi. AutoSwitch does it with ADB rights, " +
                "through your phone's Wireless debugging or through Shizuku.",
        )
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            val options = listOf(Switcher.HELPER to "Wireless debugging", Switcher.SHIZUKU to "Shizuku")
            options.forEachIndexed { i, (s, label) ->
                SegmentedButton(
                    selected = checks.switcher == s,
                    onClick = { onChoose(s) },
                    enabled = s == Switcher.SHIZUKU || WirelessAdb.supported,
                    shape = SegmentedButtonDefaults.itemShape(i, options.size),
                ) { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        }
        if (!WirelessAdb.supported) {
            Text(
                "Wireless debugging needs Android 11 or newer.",
                Modifier.padding(horizontal = 16.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (checks.wireless) {
            ListItem(
                colors = clearListItem,
                leadingContent = { Icon(Icons.Rounded.DeveloperMode, null, tint = MaterialTheme.colorScheme.primary) },
                headlineContent = { Text("Built-in helper") },
                supportingContent = {
                    Text(
                        when {
                            checks.helper && autoRestart ->
                                "Running. After a restart it starts again by itself when you're home on Wi-Fi."
                            checks.helper ->
                                "Running. After a restart, turn on Wireless debugging and tap Start."
                            checks.standby -> "Ready. Your phone stopped it, so it starts again when something needs switching."
                            paired && stopped -> "You stopped it. Tap Start to run it again."
                            paired && autoRestart ->
                                "Paired, not running. It starts by itself when you're home on Wi-Fi, or tap Start."
                            paired -> "Paired, not running. Turn on Wireless debugging, then tap Start."
                            else -> "Pair once, on Wi-Fi. Like Shizuku, but built in."
                        },
                    )
                },
                trailingContent = when {
                    checks.helper || busy -> null
                    paired -> { { FilledTonalButton(onClick = onStart) { Text("Start") } } }
                    else -> {
                        {
                            FilledTonalButton(onClick = onSetUp) {
                                Text(if (adb.phase == WirelessAdb.Phase.WAITING) "Continue" else "Set up")
                            }
                        }
                    }
                },
            )
            if (adb.phase != WirelessAdb.Phase.IDLE && !(adb.phase == WirelessAdb.Phase.READY && checks.helper && !adb.msg.contains("off again"))) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 56.dp, end = 16.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (busy) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                    }
                    Text(
                        when (adb.phase) {
                            WirelessAdb.Phase.WAITING -> "Follow the AutoSwitch notification. ${adb.msg}"
                            else -> adb.msg
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (adb.phase == WirelessAdb.Phase.FAILED) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            // Pairing step: the code can also be typed here, with Settings and AutoSwitch side by side
            // (Settings closes the code when you leave it, so the notification is the usual way).
            if ((!paired || adb.pairing) && !busy && adb.phase != WirelessAdb.Phase.IDLE && wirelessOn) {
                var code by remember { mutableStateOf("") }
                Column(Modifier.fillMaxWidth().padding(start = 56.dp, end = 16.dp, bottom = 8.dp)) {
                    Text(
                        "Or use split screen with Settings and type the code here:",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = code,
                            onValueChange = { v -> code = v.filter(Char::isDigit).take(6) },
                            label = { Text("Pairing code") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(8.dp))
                        FilledTonalButton(onClick = { onPair(code); code = "" }, enabled = code.length == 6) { Text("Pair") }
                    }
                }
            }
            // Greyed out rather than hidden while it's busy, so the page doesn't jump under your finger.
            if (paired) {
                Row(Modifier.padding(start = 44.dp)) {
                    TextButton(onClick = onPairAgain, enabled = !busy) { Text("Pair again") }
                    if (checks.helper || checks.standby) TextButton(onClick = onStop, enabled = !busy) { Text("Stop helper") }
                }
                SwitchRow(
                    Icons.Rounded.SettingsEthernet, "Restart without Wi-Fi",
                    "For phones that keep stopping the helper, like OnePlus. Keeps a debugging port open until the phone restarts. " +
                        "Others on your Wi-Fi can find that port, but can't use it unless you allow them, " +
                        "so never accept a USB debugging request you didn't expect.",
                    localPort, onLocalPort, enabled = !busy,
                )
            }
            HorizontalDivider(Modifier.padding(vertical = 4.dp, horizontal = 16.dp))
        }
        ListItem(
            colors = clearListItem,
            leadingContent = { Icon(Icons.Rounded.AdminPanelSettings, null, tint = MaterialTheme.colorScheme.primary) },
            headlineContent = { Text(if (checks.wireless) "Backup: Shizuku" else "Shizuku") },
            supportingContent = {
                Text(
                    when (checks.shizuku) {
                        ShizukuStatus.READY -> when {
                            !checks.wireless -> "Running and allowed."
                            standIn && !checks.helper -> "Switching for now, until Wireless debugging works again."
                            else -> "Ready. It steps in by itself while Wireless debugging isn't working."
                        }
                        ShizukuStatus.NO_PERMISSION -> "Running, but AutoSwitch isn't allowed to use it yet."
                        ShizukuStatus.NOT_RUNNING ->
                            if (checks.wireless) "Optional. If it's running, it steps in while Wireless debugging isn't working."
                            else "Not running. Start it, and AutoSwitch does any switching it missed."
                    },
                )
            },
            trailingContent = when (checks.shizuku) {
                ShizukuStatus.NO_PERMISSION -> { { FilledTonalButton(onClick = onShizuku) { Text("Allow") } } }
                ShizukuStatus.NOT_RUNNING -> { { OutlinedButton(onClick = onShizuku) { Text(if (shizukuInstalled) "Open" else "Get") } } }
                ShizukuStatus.READY -> null
            },
        )
    }
}
