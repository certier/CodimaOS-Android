package io.codima.installer.ui

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.PowerManager
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.codima.installer.bundle.BundleLoader
import io.codima.installer.bundle.CodimaBundle
import io.codima.installer.shizuku.ShizukuController
import io.codima.installer.shizuku.ShizukuState
import io.codima.installer.update.CodimaUpdate
import io.codima.installer.update.UpdateRepository
import io.codima.installer.usb.CodimaException
import io.codima.installer.usb.DeviceInspection
import io.codima.installer.usb.InstallOptions
import io.codima.installer.usb.InstallStep
import io.codima.installer.usb.InstallerEngine
import io.codima.installer.usb.NativeUsb
import io.codima.installer.usb.UsbHostController
import io.codima.installer.usb.UsbIds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

private const val KEY_AUTO_INSTALL = "auto_install_latest"
private const val KEY_LAST_SHA = "last_update_sha"

data class InstallerUiState(
    val bundle: CodimaBundle? = null,
    val isLoadingBundle: Boolean = false,
    val isInstalling: Boolean = false,
    val installSucceeded: Boolean = false,
    val currentStep: InstallStep? = null,
    val completedSteps: Set<InstallStep> = emptySet(),
    val transferSent: Int = 0,
    val transferTotal: Int = 0,
    val useDisplayBootloader: Boolean = false,
    val skipVerify: Boolean = false,
    val externalInitrd: Boolean = false,
    val shizukuState: ShizukuState = ShizukuState.UNAVAILABLE,
    val autoInstallLatest: Boolean = false,
    val isDownloadingUpdate: Boolean = false,
    val updateLabel: String? = null,
    val deviceInspection: DeviceInspection = DeviceInspection(
        stateLabel = "Scanning USB...",
        vidPid = null,
        serial = null,
        isPwned = false,
        hasPermission = false,
    ),
    val usbInventory: List<String> = emptyList(),
    val errorMessage: String? = null,
    val logs: List<String> = emptyList(),
)

class InstallerViewModel(application: Application) : AndroidViewModel(application) {
    private val appContext = application.applicationContext
    private val preferences = appContext.getSharedPreferences("codima_installer", Context.MODE_PRIVATE)
    private val usbHost = UsbHostController(
        context = appContext,
        autoGranter = { device ->
            ShizukuController.grantUsbPermission(appContext, device) { msg -> appendLog(msg) }
        },
        requireAutoGrantWhenAvailable = { ShizukuController.isAvailable },
    )
    private val engine = InstallerEngine(usbHost) {
        appContext.assets.open("SHAtter-shellcode.bin").use { it.readBytes() }
    }

    private val _uiState = MutableStateFlow(
        InstallerUiState(
            autoInstallLatest = preferences.getBoolean(KEY_AUTO_INSTALL, true),
        )
    )
    val uiState: StateFlow<InstallerUiState> = _uiState.asStateFlow()

    private var activeJob: Job? = null
    private val usbOperationGate = AtomicBoolean(false)
    @Volatile private var autoInstallAttempted = false
    private var autoShizukuPermissionRequested = false

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { _, result ->
        refreshShizuku()
        if (result == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            autoShizukuPermissionRequested = false
            appendLog("Shizuku API permission granted; auto-granting connected USB devices")
            grantConnectedTargetDevices()
        } else {
            appendLog("Shizuku API permission denied; no per-device USB dialog will be opened while Shizuku is running")
        }
        maybeAutoInstall()
    }

    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshShizuku()
        requestAutoShizukuPermission()
        if (ShizukuController.isGranted) grantConnectedTargetDevices()
        maybeAutoInstall()
    }

    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        autoShizukuPermissionRequested = false
        _uiState.update { it.copy(shizukuState = ShizukuState.UNAVAILABLE) }
    }

    private val usbAttachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val usbIntent = intent ?: return
            when (usbIntent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    val device = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                        usbIntent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        usbIntent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    }
                    if (device != null && isCodimaUsbDevice(device)) {
                        requestPermissionForDevice(device)
                    } else {
                        refreshUsbStatus()
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val device = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    }
                    if (device != null && isCodimaUsbDevice(device)) {
                        appendLog("USB device detached: %04x:%04x".format(device.vendorId, device.productId))
                        // Allow the next attach/re-plug to trigger auto-install
                        // again without requiring a manual "Install" tap.
                        autoInstallAttempted = false
                    }
                    refreshUsbStatus()
                }
            }
        }
    }

    private fun isCodimaUsbDevice(device: UsbDevice): Boolean =
        (device.vendorId == UsbIds.APPLE_VID && device.productId == UsbIds.DFU_PID) ||
            (device.vendorId == UsbIds.OPENIBOOT_VID && device.productId == UsbIds.OPENIBOOT_PID)

    /** Handle the USB attach intent used to launch the app from Android's device filter. */
    fun handleUsbIntent(intent: Intent?) {
        val usbIntent = intent ?: return
        if (usbIntent.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        val device = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            usbIntent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            usbIntent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
        if (device != null && isCodimaUsbDevice(device)) {
            requestPermissionForDevice(device)
        }
    }

    private fun requestPermissionForDevice(device: UsbDevice) {
        if (ShizukuController.isAvailable && !ShizukuController.isGranted) {
            appendLog(
                "USB device attached: %04x:%04x; waiting for one-time Shizuku API approval"
                    .format(device.vendorId, device.productId)
            )
            requestAutoShizukuPermission()
            return
        }
        val viaShizuku = ShizukuController.isGranted
        appendLog(
            "USB device attached: %04x:%04x; %s"
                .format(
                    device.vendorId,
                    device.productId,
                    if (viaShizuku) "granting access through Shizuku shell" else "requesting Android USB permission (Shizuku unavailable)",
                )
        )
        // Request as soon as Android reports the new interface. The install
        // polling loop shares this request through UsbHostController.
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val granted = usbHost.requestPermission(device, timeoutMs = 60_000L)
                appendLog(
                    if (granted) {
                        "USB permission granted for %04x:%04x".format(device.vendorId, device.productId)
                    } else {
                        "USB permission was not granted for %04x:%04x".format(device.vendorId, device.productId)
                    }
                )
            }.onFailure {
                appendLog("USB permission request failed: ${it.message ?: it.javaClass.simpleName}")
            }
            refreshUsbStatus()
            maybeAutoInstall()
        }
    }

    init {
        usbHost.register()
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(
            appContext,
            usbAttachReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED,
        )
        runCatching { Shizuku.addRequestPermissionResultListener(shizukuPermissionListener) }
        runCatching { Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener) }
        runCatching { Shizuku.addBinderDeadListener(shizukuBinderDeadListener) }
        appendLog("CodimaOS Android Installer ready (JNI USB reset: ${if (NativeUsb.isLoaded) "active" else "fallback"})")
        refreshShizuku()
        requestAutoShizukuPermission()
        tryRestoreCachedBundle()
        refreshUsbStatus()
        if (_uiState.value.autoInstallLatest) {
            downloadLatest()
        }
    }

    override fun onCleared() {
        super.onCleared()
        runCatching { Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener) }
        runCatching { Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener) }
        runCatching { Shizuku.removeBinderDeadListener(shizukuBinderDeadListener) }
        runCatching { appContext.unregisterReceiver(usbAttachReceiver) }
        usbHost.unregister()
    }

    private fun bundleCacheDir(): File = File(appContext.cacheDir, "codima-bundle")
    private fun archiveNameFile(): File = File(appContext.cacheDir, "codima-bundle-name.txt")

    private fun tryRestoreCachedBundle() {
        viewModelScope.launch(Dispatchers.IO) {
            val dir = bundleCacheDir()
            val manifestFile = File(dir, "manifest.json")
            val hasNestedManifest = dir.listFiles()?.any { it.isDirectory && File(it, "manifest.json").isFile } == true
            if (!manifestFile.isFile && !hasNestedManifest) return@launch
            val savedName = runCatching { archiveNameFile().readText().trim() }
                .getOrDefault("Cached bundle")
            runCatching {
                BundleLoader.loadFromDirectory(
                    extractedDir = dir,
                    archiveName = savedName,
                    verifyChecksums = !_uiState.value.skipVerify,
                ) { msg -> appendLog(msg) }
            }.onSuccess { bundle ->
                _uiState.update {
                    it.copy(
                        bundle = bundle,
                        errorMessage = null,
                    )
                }
                maybeAutoInstall()
            }.onFailure { error ->
                appendLog("cached bundle could not be restored: ${error.message}")
                maybeAutoInstall()
            }
        }
    }

    fun refreshUsbStatus() {
        // Avoid opening a second UsbDeviceConnection while the installer owns
        // the DFU or openiBoot interface during a live transfer.
        if (_uiState.value.isInstalling) return
        viewModelScope.launch(Dispatchers.IO) {
            if (_uiState.value.isInstalling) return@launch
            val info = engine.inspectConnectedAppleTv()
            val inventory = usbInventorySnapshot()
            _uiState.update { it.copy(deviceInspection = info, usbInventory = inventory) }
        }
    }

    fun requestUsbPermission() {
        if (ShizukuController.isAvailable && !ShizukuController.isGranted) {
            appendLog("Shizuku is running; requesting its one-time API approval instead of an Android USB dialog")
            requestShizukuPermission()
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val dev = usbHost.findDevice(UsbIds.APPLE_VID, UsbIds.DFU_PID)
                ?: usbHost.findDevice(UsbIds.OPENIBOOT_VID, UsbIds.OPENIBOOT_PID)
            if (dev == null) {
                appendLog("no Apple TV USB device currently attached")
                refreshUsbStatus()
                return@launch
            }
            val granted = usbHost.requestPermission(dev)
            appendLog(if (granted) "USB permission granted" else "USB permission denied")
            refreshUsbStatus()
        }
    }

    fun refreshShizuku() {
        val shizukuState = ShizukuController.state
        _uiState.update { it.copy(shizukuState = shizukuState) }
    }

    fun onAppResumed() {
        refreshShizuku()
        if (ShizukuController.isGranted) {
            autoShizukuPermissionRequested = false
            grantConnectedTargetDevices()
        } else {
            requestAutoShizukuPermission()
        }
        refreshUsbStatus()
    }

    fun requestShizukuPermission() {
        if (!ShizukuController.isAvailable) {
            appendLog("Shizuku is not running; install and start Shizuku first")
            refreshShizuku()
            return
        }
        val requested = ShizukuController.requestPermission()
        appendLog(
            if (requested) "Shizuku permission requested"
            else "could not request Shizuku permission"
        )
    }

    private fun requestAutoShizukuPermission() {
        if (_uiState.value.shizukuState != ShizukuState.PERMISSION_REQUIRED) return
        if (autoShizukuPermissionRequested) return
        autoShizukuPermissionRequested = true
        requestShizukuPermission()
    }

    private fun grantConnectedTargetDevices() {
        if (!ShizukuController.isGranted) return
        usbHost.allUsbDevices()
            .filter(::isCodimaUsbDevice)
            .forEach(::requestPermissionForDevice)
    }

    private fun usbInventorySnapshot(): List<String> =
        usbHost.allUsbDevices()
            .sortedWith(compareBy({ it.vendorId }, { it.productId }, { it.deviceName }))
            .map { device ->
                val id = "%04X:%04X".format(device.vendorId, device.productId)
                val permission = if (usbHost.hasPermission(device)) "granted" else "not granted"
                val interfaces = (0 until device.interfaceCount).joinToString("; ") { index ->
                    val intf = device.getInterface(index)
                    "if$index class=%02x sub=%02x proto=%02x eps=%d".format(
                        intf.interfaceClass,
                        intf.interfaceSubclass,
                        intf.interfaceProtocol,
                        intf.endpointCount,
                    )
                }.ifBlank { "no interfaces exposed" }
                "$id • " + device.deviceName + " • permission=" + permission + " • " + interfaces
            }

    fun setAutoInstallLatest(enabled: Boolean) {
        preferences.edit().putBoolean(KEY_AUTO_INSTALL, enabled).apply()
        _uiState.update { it.copy(autoInstallLatest = enabled) }
        if (!enabled) return
        if (_uiState.value.bundle == null) {
            downloadLatest()
        } else {
            maybeAutoInstall()
        }
    }

    fun downloadLatest() {
        val current = _uiState.value
        if (current.isInstalling || current.isDownloadingUpdate || current.isLoadingBundle) return
        _uiState.update {
            it.copy(
                isDownloadingUpdate = true,
                isLoadingBundle = true,
                errorMessage = null,
                installSucceeded = false,
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val update = UpdateRepository.fetchLatest { appendLog(it) }
                _uiState.update {
                    it.copy(updateLabel = "${update.versionLabel} (${update.tag})")
                }
                val cachedLatest = preferences.getString(KEY_LAST_SHA, null) == update.sha256
                val bundle = if (cachedLatest && bundleCacheDirHasManifest()) {
                    appendLog("cached bundle already matches the latest release")
                    runCatching {
                        BundleLoader.loadFromDirectory(
                            extractedDir = bundleCacheDir(),
                            archiveName = update.assetName,
                            verifyChecksums = !_uiState.value.skipVerify,
                            log = { appendLog(it) },
                        )
                    }.getOrElse { cachedError ->
                        appendLog(
                            "cached bundle is unusable (${cachedError.message}); " +
                                "downloading a fresh copy"
                        )
                        downloadAndLoadLatest(update)
                    }
                } else {
                    downloadAndLoadLatest(update)
                }
                archiveNameFile().writeText(bundle.archiveName)
                _uiState.update {
                    it.copy(
                        bundle = bundle,
                        isLoadingBundle = false,
                        isDownloadingUpdate = false,
                        errorMessage = null,
                    )
                }
                maybeAutoInstall()
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                appendLog("latest update failed: $msg")
                _uiState.update {
                    it.copy(
                        isLoadingBundle = false,
                        isDownloadingUpdate = false,
                        errorMessage = msg,
                    )
                }
                // A cached bundle can still be installed when the network or
                // release lookup fails, so keep auto-install armed.
                maybeAutoInstall()
            }
        }
    }

    private suspend fun downloadAndLoadLatest(update: CodimaUpdate): CodimaBundle {
        val archive = UpdateRepository.download(appContext, update) { appendLog(it) }
        return BundleLoader.loadFromFile(
            archive = archive,
            destDir = bundleCacheDir(),
            verifyChecksums = !_uiState.value.skipVerify,
            log = { appendLog(it) },
        ).also {
            preferences.edit().putString(KEY_LAST_SHA, update.sha256).apply()
        }
    }

    private fun bundleCacheDirHasManifest(): Boolean {
        val dir = bundleCacheDir()
        if (File(dir, "manifest.json").isFile) return true
        return dir.listFiles()?.any { it.isDirectory && File(it, "manifest.json").isFile } == true
    }

    private fun maybeAutoInstall() {
        val state = _uiState.value
        if (!state.autoInstallLatest) return
        if (state.isInstalling || state.isDownloadingUpdate || state.isLoadingBundle) return
        if (state.bundle == null) return
        // Shizuku is an optional permission-grant helper, not a prerequisite.
        // UsbHostController falls back to Android's standard USB permission UI.
        if (autoInstallAttempted) return
        viewModelScope.launch(Dispatchers.IO) {
            val info = engine.inspectConnectedAppleTv { appendLog(it) }
            _uiState.update { it.copy(deviceInspection = info) }
            if (info.vidPid == null) {
                appendLog("auto-install armed: connect the Apple TV in DFU mode")
                return@launch
            }
            if (_uiState.value.isInstalling) return@launch
            autoInstallAttempted = true
            appendLog("auto-install starting (${info.stateLabel})")
            startInstall()
        }
    }

    fun runDoctor() {
        viewModelScope.launch(Dispatchers.IO) {
            appendLog("--- USB / ADB Shell Doctor ---")
            appendLog("Shizuku: " + ShizukuController.state + "; API granted: " + ShizukuController.isGranted)
            appendLog("Native USB reset: " + if (NativeUsb.isLoaded) "available" else "unavailable")
            val inventory = usbInventorySnapshot()
            appendLog("USB host devices detected: " + inventory.size)
            inventory.forEach { appendLog("USB: " + it) }
            if (ShizukuController.isGranted) {
                runCatching { ShizukuController.dumpUsbService() }
                    .onSuccess { dump ->
                        appendLog("--- dumpsys usb (Shizuku shell) ---")
                        dump.lineSequence().take(100).forEach { appendLog(it) }
                    }
                    .onFailure { appendLog("dumpsys usb failed: " + it.message) }
            } else {
                appendLog("ADB/Shizuku shell diagnostics unavailable; approve Shizuku API once to enable them")
            }
            val info = engine.inspectConnectedAppleTv { appendLog(it) }
            appendLog("status: " + info.stateLabel)
            info.vidPid?.let { appendLog("vid:pid: $it") }
            info.serial?.let { appendLog("serial: $it") }
            appendLog("native USBDEVFS_RESET: ${if (NativeUsb.isLoaded) "loaded" else "not loaded"}")
            _uiState.update { it.copy(deviceInspection = info, usbInventory = inventory) }
        }
    }

    fun loadBundleUri(uri: Uri) {
        if (_uiState.value.isLoadingBundle || _uiState.value.isInstalling) return
        _uiState.update {
            it.copy(
                isLoadingBundle = true,
                errorMessage = null,
                installSucceeded = false,
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            val displayName = queryDisplayName(uri) ?: "CodimaOS-bundle.tar.xz"
            try {
                val bundle = appContext.contentResolver.openInputStream(uri)?.use { stream ->
                    BundleLoader.loadFromStream(
                        rawStream = stream,
                        archiveName = displayName,
                        destDir = bundleCacheDir(),
                        verifyChecksums = !_uiState.value.skipVerify,
                    ) { msg -> appendLog(msg) }
                } ?: throw CodimaException("Could not open selected file: $displayName")

                archiveNameFile().writeText(displayName)
                preferences.edit().remove(KEY_LAST_SHA).apply()
                _uiState.update {
                    it.copy(
                        bundle = bundle,
                        isLoadingBundle = false,
                        errorMessage = null,
                    )
                }
                maybeAutoInstall()
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                appendLog("error loading bundle: $msg")
                _uiState.update {
                    it.copy(
                        isLoadingBundle = false,
                        errorMessage = msg,
                    )
                }
            }
        }
    }

    fun setDisplayBootloader(enabled: Boolean) {
        _uiState.update { it.copy(useDisplayBootloader = enabled) }
    }

    fun setSkipVerify(enabled: Boolean) {
        _uiState.update { it.copy(skipVerify = enabled) }
    }

    fun setExternalInitrd(enabled: Boolean) {
        _uiState.update { it.copy(externalInitrd = enabled) }
    }

    fun runPwnOnly() {
        if (!usbOperationGate.compareAndSet(false, true)) {
            appendLog("another USB operation is already running")
            return
        }
        _uiState.update {
            it.copy(
                isInstalling = true,
                errorMessage = null,
                installSucceeded = false,
                currentStep = InstallStep.PWN_DFU,
                completedSteps = emptySet(),
            )
        }
        activeJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                withWakeLock {
                    try {
                        val serial = engine.pwnOnly { msg -> appendLog(msg) }
                        appendLog("pwned serial: $serial")
                        _uiState.update {
                            it.copy(
                                isInstalling = false,
                                completedSteps = setOf(InstallStep.PWN_DFU),
                                currentStep = null,
                            )
                        }
                        refreshUsbStatus()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (t: Throwable) {
                        val msg = t.message ?: t.javaClass.simpleName
                        appendLog("error: $msg")
                        _uiState.update {
                            it.copy(
                                isInstalling = false,
                                errorMessage = msg,
                            )
                        }
                        refreshUsbStatus()
                    }
                }
            } finally {
                usbOperationGate.set(false)
            }
        }
    }

    fun startInstall() {
        val currentBundle = _uiState.value.bundle ?: return
        if (!usbOperationGate.compareAndSet(false, true)) {
            appendLog("another USB operation is already running")
            return
        }

        _uiState.update {
            it.copy(
                isInstalling = true,
                installSucceeded = false,
                errorMessage = null,
                currentStep = InstallStep.VERIFY_BUNDLE,
                completedSteps = emptySet(),
                transferSent = 0,
                transferTotal = 0,
            )
        }

        val options = InstallOptions(
            useDisplayBootloader = _uiState.value.useDisplayBootloader,
            externalInitrd = _uiState.value.externalInitrd,
        )

        activeJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                withWakeLock {
                    try {
                        val done = mutableSetOf<InstallStep>()
                        engine.installAndBoot(
                            bundle = currentBundle,
                            options = options,
                            onStep = { step ->
                                _uiState.value.currentStep?.let { prev ->
                                    if (prev != step) done.add(prev)
                                }
                                _uiState.update {
                                    it.copy(
                                        currentStep = step,
                                        completedSteps = done.toSet(),
                                        transferSent = 0,
                                        transferTotal = 0,
                                    )
                                }
                            },
                            onProgress = { sent, total ->
                                _uiState.update {
                                    it.copy(transferSent = sent, transferTotal = total)
                                }
                            },
                            log = { msg -> appendLog(msg) },
                        )
                        done.addAll(InstallStep.entries)
                        // Keep auto-install disarmed after success so later
                        // device events do not start a duplicate install.
                        autoInstallAttempted = true
                        _uiState.update {
                            it.copy(
                                isInstalling = false,
                                installSucceeded = true,
                                currentStep = null,
                                completedSteps = done.toSet(),
                            )
                        }
                        refreshUsbStatus()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (t: Throwable) {
                        val msg = t.message ?: t.javaClass.simpleName
                        appendLog("error: $msg")
                        _uiState.update {
                            it.copy(
                                isInstalling = false,
                                installSucceeded = false,
                                errorMessage = msg,
                            )
                        }
                        refreshUsbStatus()
                    }
                }
            } finally {
                usbOperationGate.set(false)
            }
        }
    }

    fun cancelInstall() {
        activeJob?.cancel()
        activeJob = null
        appendLog("installation cancelled by user")
        _uiState.update {
            it.copy(
                isInstalling = false,
                currentStep = null,
            )
        }
    }

    fun clearLogs() {
        _uiState.update { it.copy(logs = emptyList()) }
    }

    private suspend fun withWakeLock(block: suspend () -> Unit) {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "codima:install")
        lock.acquire(10 * 60 * 1000L)
        try {
            withContext(Dispatchers.IO) { block() }
        } finally {
            if (lock.isHeld) {
                runCatching { lock.release() }
            }
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) cursor.getString(idx) else null
                    } else {
                        null
                    }
                }
        }.getOrNull()
    }

    private fun appendLog(line: String) {
        _uiState.update { state ->
            val updated = (state.logs + "[codima] $line").takeLast(250)
            state.copy(logs = updated)
        }
    }
}
