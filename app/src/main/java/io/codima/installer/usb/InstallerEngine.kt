package io.codima.installer.usb

import io.codima.installer.bundle.CodimaBundle
import kotlinx.coroutines.delay

enum class InstallStep(val label: String) {
    VERIFY_BUNDLE("Verify bundle"),
    PWN_DFU("Exploit DFU (SHAtter)"),
    UPLOAD_OPENIBOOT("Upload openiBoot"),
    WAIT_OPENIBOOT("Wait for openiBoot console"),
    PUSH_KERNEL("Push CodimaOS kernel"),
    BOOT_OS("Boot CodimaOS"),
}

data class InstallOptions(
    val useDisplayBootloader: Boolean = false,
    val externalInitrd: Boolean = false,
    val skipExploit: Boolean = false,
    val noBoot: Boolean = false,
    val dfuWaitTimeoutMs: Long = 60_000L,
    val bootTimeoutMs: Long = 60_000L,
)

data class DeviceInspection(
    val stateLabel: String,
    val vidPid: String?,
    val serial: String?,
    val isPwned: Boolean,
    val hasPermission: Boolean,
)

class InstallerEngine(
    private val usbHost: UsbHostController,
    private val shellcodeProvider: () -> ByteArray,
) {
    suspend fun inspectConnectedAppleTv(log: (String) -> Unit = {}): DeviceInspection {
        val dfuDev = usbHost.findDevice(UsbIds.APPLE_VID, UsbIds.DFU_PID)
        if (dfuDev != null) {
            val hasPerm = usbHost.hasPermission(dfuDev)
            if (!hasPerm) {
                return DeviceInspection(
                    stateLabel = "Apple TV in DFU mode (USB permission needed)",
                    vidPid = "05ac:1227",
                    serial = null,
                    isPwned = false,
                    hasPermission = false,
                )
            }
            val serial = runCatching {
                usbHost.openDevice(dfuDev).use { it.readLiveSerial() }
            }.getOrNull() ?: ""
            val pwned = ShatterExploit.isPwned(serial)
            return DeviceInspection(
                stateLabel = if (pwned) "Pwned DFU (ready for openiBoot)" else "DFU Mode (unpwned)",
                vidPid = "05ac:1227",
                serial = serial.ifBlank { null },
                isPwned = pwned,
                hasPermission = true,
            )
        }

        val oibDev = usbHost.findDevice(UsbIds.OPENIBOOT_VID, UsbIds.OPENIBOOT_PID)
        if (oibDev != null) {
            val hasPerm = usbHost.hasPermission(oibDev)
            return DeviceInspection(
                stateLabel = if (hasPerm) "openiBoot console ready" else "openiBoot console (permission needed)",
                vidPid = "0525:1280",
                serial = null,
                isPwned = true,
                hasPermission = hasPerm,
            )
        }

        val all = usbHost.allUsbDevices()
        if (all.isNotEmpty()) {
            log("other USB devices attached: ${all.joinToString { "%04x:%04x".format(it.vendorId, it.productId) }}")
        }

        return DeviceInspection(
            stateLabel = "No Apple TV detected",
            vidPid = null,
            serial = null,
            isPwned = false,
            hasPermission = false,
        )
    }

    suspend fun pwnOnly(log: (String) -> Unit): String {
        val shellcode = shellcodeProvider()
        ShatterExploit.exploit(usbHost, shellcode, log = log)
        return DfuTransport.acquireDfu(usbHost, timeoutMs = 10_000L).use { session ->
            session.readLiveSerial()
        }
    }

    suspend fun installAndBoot(
        bundle: CodimaBundle,
        options: InstallOptions,
        onStep: (InstallStep) -> Unit,
        onProgress: (sent: Int, total: Int) -> Unit,
        log: (String) -> Unit,
    ) {
        onStep(InstallStep.VERIFY_BUNDLE)
        val loaderFile = bundle.resolveBootloaderFile(options.useDisplayBootloader)
        val bootloaderBytes = loaderFile.readBytes()
        if (options.useDisplayBootloader) {
            log("using experimental RGBOUT display openiBoot image")
        } else {
            log("verified official AppleTV2,1 openiBoot 0.3 image (pinned SHA-256)")
        }
        val kernelBytes = bundle.resolveKernelBytes()
        log("kernel ${formatSize(kernelBytes.size)} (${if (bundle.isSeparateInitramfs) "external initramfs" else "embedded initramfs"})")

        var initrdBytes: ByteArray? = null
        if (bundle.isSeparateInitramfs) {
            if (!options.externalInitrd) {
                throw CodimaException(
                    "This bundle expects a separate initramfs; enable 'Send separate initramfs' to boot it."
                )
            }
            initrdBytes = bundle.resolveInitrdBytes()
            log("initramfs ${formatSize(initrdBytes.size)}")
        }

        // Check if openiBoot is already running; if so, skip straight to kernel push!
        val alreadyOpeniBoot = usbHost.findDevice(UsbIds.OPENIBOOT_VID, UsbIds.OPENIBOOT_PID) != null
        if (!alreadyOpeniBoot) {
            if (!options.skipExploit) {
                onStep(InstallStep.PWN_DFU)
                log("waiting up to ${options.dfuWaitTimeoutMs / 1000}s for Apple TV in DFU mode")
                val shellcode = shellcodeProvider()
                ShatterExploit.exploit(
                    usbHost = usbHost,
                    shellcode = shellcode,
                    waitTimeoutMs = options.dfuWaitTimeoutMs,
                    log = log,
                )
            } else {
                log("skipping SHAtter exploit (--no-exploit)")
            }

            onStep(InstallStep.UPLOAD_OPENIBOOT)
            DfuTransport.acquireDfu(usbHost, timeoutMs = options.dfuWaitTimeoutMs).use { session ->
                val serial = session.readLiveSerial()
                // Never send an openiBoot image to an arbitrary DFU device.
                // Validate CPID + SecureROM version even when SHAtter was skipped
                // or the device already carries a PWND marker.
                ShatterExploit.checkDevice(serial)
                if (!ShatterExploit.isPwned(serial)) {
                    throw CodimaException(
                        "DFU device is not SHAtter-pwned (serial: $serial). Disable 'Skip SHAtter' so SHAtter can prepare it."
                    )
                }
                log("openiBoot: ${loaderFile.name}")
                DfuTransport.uploadBootloader(session, bootloaderBytes, log) { sent, total ->
                    onProgress(sent, total)
                }
            }

            delay(1000L)
        } else {
            log("openiBoot console (0525:1280) is already connected; skipping DFU/SHAtter")
        }

        onStep(InstallStep.WAIT_OPENIBOOT)
        val oibSession = DfuTransport.waitForOpeniBoot(usbHost, timeoutMs = options.bootTimeoutMs)
        OibcClient.open(oibSession).use { console ->
            console.initialize(log)
            console.drain(quiet = true, firstTimeoutMs = 300, log = log)

            onStep(InstallStep.PUSH_KERNEL)
            var lastLoggedPct = -10
            console.boot(
                kernel = kernelBytes,
                initrd = initrdBytes,
                boot = !options.noBoot,
                log = log,
            ) { sent, total ->
                onProgress(sent, total)
                val pct = if (total > 0) (sent * 100) / total else 0
                if (pct >= lastLoggedPct + 20 || sent == total) {
                    lastLoggedPct = pct
                    log("transferring kernel: $pct% (${formatSize(sent)} / ${formatSize(total)})")
                }
            }
        }

        if (!options.noBoot) {
            onStep(InstallStep.BOOT_OS)
            log("CodimaOS is booting!")
            log("The Apple TV should switch to 720p HDMI output.")
            log("Keep USB attached: AppleTV2,1 boot is tethered.")
        }
    }

    companion object {
        fun formatSize(bytes: Int): String {
            return when {
                bytes >= 1024 * 1024 -> "%.1f MiB".format(bytes / (1024.0 * 1024.0))
                bytes >= 1024 -> "%.1f KiB".format(bytes / 1024.0)
                else -> "$bytes B"
            }
        }
    }
}
