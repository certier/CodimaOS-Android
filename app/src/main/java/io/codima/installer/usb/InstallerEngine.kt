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
        val dfuDevices = usbHost.allUsbDevices()
            .filter { it.vendorId == UsbIds.APPLE_VID && it.productId == UsbIds.DFU_PID }
            .sortedByDescending { usbHost.hasPermission(it) }

        var permissionNeeded: DeviceInspection? = null
        var unsupportedDevice: DeviceInspection? = null
        for (dfuDev in dfuDevices) {
            val hasPerm = usbHost.hasPermission(dfuDev)
            if (!hasPerm) {
                if (permissionNeeded == null) {
                    permissionNeeded = DeviceInspection(
                        stateLabel = "Apple DFU device detected (USB permission needed)",
                        vidPid = "05ac:1227",
                        serial = null,
                        isPwned = false,
                        hasPermission = false,
                    )
                }
                continue
            }

            val serial = runCatching {
                usbHost.openDevice(dfuDev).use { it.readLiveSerial() }
            }.getOrNull().orEmpty()
            val supportedTarget = runCatching {
                ShatterExploit.checkDevice(serial)
                ShatterExploit.stableDeviceMatch(serial)
            }.isSuccess
            if (!supportedTarget) {
                if (unsupportedDevice == null) {
                    unsupportedDevice = DeviceInspection(
                        stateLabel = "Unsupported DFU hardware (not AppleTV2,1)",
                        vidPid = "05ac:1227",
                        serial = serial.ifBlank { null },
                        isPwned = false,
                        hasPermission = true,
                    )
                }
                continue
            }

            val pwned = ShatterExploit.isPwned(serial)
            val foreignPwned = ShatterExploit.hasForeignPwnedMarker(serial)
            val stateLabel = when {
                pwned -> "Pwned DFU (ready for openiBoot)"
                foreignPwned -> "DFU pwned by another exploit (re-enter DFU)"
                else -> "DFU Mode (unpwned)"
            }
            return DeviceInspection(
                stateLabel = stateLabel,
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

        permissionNeeded?.let { return it }
        unsupportedDevice?.let { return it }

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
        val result = ShatterExploit.exploit(usbHost, shellcode, log = log)
        return DfuTransport.acquireDfu(
            usbHost,
            timeoutMs = 10_000L,
            serialMatch = result.serialMatch,
        ).use { session ->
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

        // Check if openiBoot is already running; if so, skip straight to kernel push.
        val alreadyOpeniBoot =
            usbHost.findDevice(UsbIds.OPENIBOOT_VID, UsbIds.OPENIBOOT_PID) != null
        var targetSerialMatch: String? = null
        if (alreadyOpeniBoot) {
            log("openiBoot console (0525:1280) is already connected; skipping DFU/SHAtter")
        } else if (options.skipExploit) {
            log("skipping SHAtter exploit (--no-exploit)")
            targetSerialMatch = DfuTransport.acquireAppleTvDfu(
                usbHost,
                timeoutMs = options.dfuWaitTimeoutMs,
            ).use { session ->
                val serial = session.readLiveSerial()
                ShatterExploit.checkDevice(serial)
                ShatterExploit.stableDeviceMatch(serial)
            }
            log("selected DFU target by ECID: $targetSerialMatch")
        } else {
            onStep(InstallStep.PWN_DFU)
            log("waiting up to ${options.dfuWaitTimeoutMs / 1000}s for Apple TV in DFU mode")
            val result = ShatterExploit.exploit(
                usbHost = usbHost,
                shellcode = shellcodeProvider(),
                waitTimeoutMs = options.dfuWaitTimeoutMs,
                log = log,
            )
            targetSerialMatch = result.serialMatch
            log("SHAtter target locked to $targetSerialMatch")
        }

        val oibSession = if (alreadyOpeniBoot) {
            onStep(InstallStep.WAIT_OPENIBOOT)
            DfuTransport.waitForOpeniBoot(usbHost, timeoutMs = options.bootTimeoutMs)
        } else {
            uploadOpeniBootWithRetries(
                loaderName = loaderFile.name,
                bootloaderBytes = bootloaderBytes,
                serialMatch = targetSerialMatch
                    ?: throw CodimaException("No Apple TV ECID was selected for the DFU upload"),
                options = options,
                onStep = onStep,
                onProgress = onProgress,
                log = log,
            )
        }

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

    private suspend fun uploadOpeniBootWithRetries(
        loaderName: String,
        bootloaderBytes: ByteArray,
        serialMatch: String,
        options: InstallOptions,
        onStep: (InstallStep) -> Unit,
        onProgress: (sent: Int, total: Int) -> Unit,
        log: (String) -> Unit,
    ): UsbSession {
        var lastFailure: Throwable? = null
        val attempts = 2

        for (attempt in 1..attempts) {
            if (attempt > 1) {
                if (usbHost.findDevice(UsbIds.OPENIBOOT_VID, UsbIds.OPENIBOOT_PID) != null) {
                    log("openiBoot appeared during the previous transfer; attaching to its console")
                    onStep(InstallStep.WAIT_OPENIBOOT)
                    return DfuTransport.waitForOpeniBoot(
                        usbHost,
                        timeoutMs = options.bootTimeoutMs,
                    )
                }
                log("openiBoot did not enumerate; retrying the upload (attempt $attempt/$attempts)")
                delay(1_500L)
            }

            onStep(InstallStep.UPLOAD_OPENIBOOT)
            var validationFailure: Throwable? = null
            var uploadCompleted = false
            try {
                DfuTransport.acquireDfu(
                    usbHost,
                    timeoutMs = 15_000L,
                    serialMatch = serialMatch,
                ).use { session ->
                    val serial = session.readLiveSerial()
                    // Never send an openiBoot image to an arbitrary DFU device.
                    // Validate CPID + SecureROM version even when SHAtter was
                    // skipped or the device already carries a PWND marker.
                    try {
                        ShatterExploit.checkDevice(serial)
                        if (!ShatterExploit.isPwned(serial)) {
                            throw CodimaException(
                                "DFU device is not SHAtter-pwned (serial: $serial). " +
                                    "Disable 'Skip SHAtter' so SHAtter can prepare it."
                            )
                        }
                    } catch (t: Throwable) {
                        validationFailure = t
                        throw t
                    }
                    log("verified pwned DFU serial: $serial")
                    log("openiBoot: $loaderName")
                    DfuTransport.uploadBootloader(session, bootloaderBytes, log) { sent, total ->
                        onProgress(sent, total)
                    }
                    uploadCompleted = true
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                // A failed device check cannot be fixed by retrying the upload.
                validationFailure?.let { throw it }
                lastFailure = t
                log("openiBoot upload attempt $attempt failed: ${t.message}")
                val openiBootPresent =
                    usbHost.findDevice(UsbIds.OPENIBOOT_VID, UsbIds.OPENIBOOT_PID) != null
                val dfuPresent =
                    usbHost.findDevice(UsbIds.APPLE_VID, UsbIds.DFU_PID) != null
                if (!openiBootPresent && !dfuPresent) {
                    // A successful Apple A4 boot request can make the DFU
                    // device disappear before Android reports the new OiBC
                    // device. Do not treat that short USB re-enumeration gap
                    // as proof that the handoff failed.
                    log("Apple TV temporarily disappeared after the DFU transfer; waiting for openiBoot to re-enumerate")
                    onStep(InstallStep.WAIT_OPENIBOOT)
                    try {
                        return DfuTransport.waitForOpeniBoot(
                            usbHost,
                            timeoutMs = 15_000L,
                        )
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (handoffFailure: Throwable) {
                        val lateOpeniBoot =
                            usbHost.findDevice(UsbIds.OPENIBOOT_VID, UsbIds.OPENIBOOT_PID) != null
                        val dfuReturned =
                            usbHost.findDevice(UsbIds.APPLE_VID, UsbIds.DFU_PID) != null
                        if (lateOpeniBoot) {
                            return DfuTransport.waitForOpeniBoot(
                                usbHost,
                                timeoutMs = options.bootTimeoutMs,
                            )
                        }
                        if (!dfuReturned) {
                            throw CodimaException(
                                "The Apple TV disappeared after the openiBoot upload error, " +
                                    "and neither DFU nor the openiBoot console re-enumerated. " +
                                    "Transfer error: ${t.message ?: t.javaClass.simpleName}. " +
                                    (handoffFailure.message ?: ""),
                                handoffFailure,
                            )
                        }
                        log("Apple TV returned to DFU after the handoff wait; a controlled retry is possible")
                    }
                }
            }

            // No boot request was sent, so there is nothing to wait for;
            // retry the upload immediately instead of burning the timeout.
            if (!uploadCompleted) {
                if (attempt == attempts) {
                    throw CodimaException(
                        "openiBoot upload failed after $attempts attempts: " +
                            (lastFailure?.message ?: "unknown USB error"),
                        lastFailure,
                    )
                }
                continue
            }

            onStep(InstallStep.WAIT_OPENIBOOT)
            try {
                return DfuTransport.waitForOpeniBoot(
                    usbHost,
                    timeoutMs = if (attempt == 1) 30_000L else options.bootTimeoutMs,
                )
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                lastFailure = t
                log(t.message ?: "openiBoot did not enumerate")
                // The A4 boot request was accepted. Re-sending the same image
                // while the device remains in DFU is not a meaningful retry:
                // it repeats the handoff without changing the device state.
                // Give a short grace period for a delayed USB re-enumeration,
                // then stop with the original handoff diagnostics.
                try {
                    return DfuTransport.waitForOpeniBoot(usbHost, timeoutMs = 10_000L)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (late: Throwable) {
                    lastFailure = late
                }
                throw CodimaException(
                    "The Apple A4 boot request was accepted, but openiBoot did not " +
                        "enumerate as 0525:1280. The Apple TV is still in DFU; " +
                        "the installer stopped instead of blindly uploading the same image again. " +
                        (lastFailure?.message ?: ""),
                    lastFailure,
                )
            }
        }

        throw CodimaException(
            "openiBoot upload failed before a successful boot handoff after $attempts attempts. " +
                (lastFailure?.message ?: "The Apple TV stayed in DFU mode."),
            lastFailure,
        )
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
