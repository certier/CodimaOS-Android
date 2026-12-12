package io.codima.installer.usb

object DfuTransport {
    const val MAX_PACKET = 0x800

    suspend fun acquireDfu(
        usbHost: UsbHostController,
        timeoutMs: Long = 60_000L,
        serialMatch: String? = null,
    ): UsbSession = usbHost.acquire(
        vid = UsbIds.APPLE_VID,
        pid = UsbIds.DFU_PID,
        serialMatch = serialMatch,
        timeoutMs = timeoutMs,
        pollIntervalMs = 250L,
        selectConfiguration = true,
        notFoundMessage = "No Apple TV in DFU mode (05ac:1227) found.\n" +
            "Put the Apple TV in DFU mode: unplug power, hold Menu + Play/Pause on the remote, " +
            "reconnect power, and keep holding for ~7 seconds until the LED flashes rapidly.",
    )

    suspend fun acquireAppleTvDfu(
        usbHost: UsbHostController,
        timeoutMs: Long = 60_000L,
    ): UsbSession = usbHost.acquire(
        vid = UsbIds.APPLE_VID,
        pid = UsbIds.DFU_PID,
        timeoutMs = timeoutMs,
        pollIntervalMs = 250L,
        permissionTimeoutMs = timeoutMs,
        selectConfiguration = true,
        serialPredicate = { serial ->
            runCatching {
                ShatterExploit.checkDevice(serial)
                ShatterExploit.stableDeviceMatch(serial)
            }.isSuccess
        },
        notFoundMessage = "No supported AppleTV2,1 in DFU mode was found. " +
            "Expected CPID:8930, BDID:10 and SRTG:[iBoot-574.4].",
    )

    suspend fun waitForOpeniBoot(
        usbHost: UsbHostController,
        timeoutMs: Long = 60_000L,
    ): UsbSession {
        return try {
            usbHost.acquire(
                vid = UsbIds.OPENIBOOT_VID,
                pid = UsbIds.OPENIBOOT_PID,
                timeoutMs = timeoutMs,
                pollIntervalMs = 50L,
                permissionTimeoutMs = timeoutMs,
                notFoundMessage = "openiBoot did not enumerate (0525:1280). " +
                    "The Apple A4 SHAtter boot request may have failed.",
            )
        } catch (e: CodimaException) {
            val dfu = usbHost.findDevice(UsbIds.APPLE_VID, UsbIds.DFU_PID)
            val dfuState = if (dfu == null) {
                "Apple DFU device is no longer present."
            } else if (!usbHost.hasPermission(dfu)) {
                "Apple DFU device (05ac:1227) is still present, but Android permission is unavailable."
            } else {
                val serial = runCatching {
                    usbHost.openDevice(dfu).use { it.readLiveSerial() }
                }.getOrDefault("serial unavailable")
                "Apple DFU device (05ac:1227) is still present after the boot request; serial: $serial"
            }
            val otherDevices = usbHost.allUsbDevices()
                .filterNot { it.vendorId == UsbIds.APPLE_VID && it.productId == UsbIds.DFU_PID }
                .joinToString { "%04x:%04x".format(it.vendorId, it.productId) }
                .ifBlank { "none" }
            throw CodimaException(
                "${e.message}\nUSB handoff diagnostics: $dfuState Other attached devices: $otherDevices",
                e,
            )
        }
    }

    /**
     * Reset DFU transfer counters before SHAtter stages.
     *
     * Both ipwndfu's reference implementation (asserting a zero-length
     * response) and primepwn (checking the libirecovery result) treat this
     * request as required. Only the final DFU_ABORT after the Apple A4 boot
     * request is best-effort.
     */
    internal fun resetCountersProtocol(
        controlOut: (
            requestType: Int,
            request: Int,
            value: Int,
            index: Int,
            data: ByteArray?,
            timeoutMs: Int,
        ) -> Int,
    ) {
        val result = try {
            controlOut(0x21, 4, 0, 0, null, 1000)
        } catch (t: Throwable) {
            throw CodimaException(
                "DFU counter reset (0x21/4) failed; stopping SHAtter before continuing.",
                t,
            )
        }
        if (result != 0) {
            throw CodimaException(
                "DFU counter reset (0x21/4) returned unexpected length $result (expected 0)."
            )
        }
    }

    fun resetCounters(session: UsbSession) {
        resetCountersProtocol { requestType, request, value, index, data, timeoutMs ->
            session.controlOut(requestType, request, value, index, data, timeoutMs)
        }
    }

    /** Raw DFU upload used by SHAtter; block number is intentionally zero. */
    fun sendData(
        session: UsbSession,
        data: ByteArray,
        onProgress: ((sent: Int, total: Int) -> Unit)? = null,
    ) {
        var offset = 0
        while (offset < data.size) {
            val amount = minOf(data.size - offset, MAX_PACKET)
            val chunk = data.copyOfRange(offset, offset + amount)
            val sent = session.controlOut(0x21, 1, 0, 0, chunk, 5000)
            if (sent != amount) {
                throw CodimaException("short DFU write at offset $offset: $sent != $amount")
            }
            offset += amount
            onProgress?.invoke(offset, data.size)
        }
    }

    /** Raw DFU upload used by SHAtter; block number is intentionally zero. */
    fun getData(session: UsbSession, amount: Int): ByteArray {
        require(amount >= 0) { "DFU read length cannot be negative" }
        val output = ByteArray(amount)
        var offset = 0
        while (offset < amount) {
            val part = minOf(amount - offset, MAX_PACKET)
            val chunk = session.controlIn(0xA1, 2, 0, 0, part, 5000)
            if (chunk.size != part) {
                throw CodimaException("short DFU read at offset $offset: ${chunk.size} != $part")
            }
            System.arraycopy(chunk, 0, output, offset, part)
            offset += part
        }
        return output
    }

    fun requestImageValidation(session: UsbSession, log: (String) -> Unit = {}) {
        session.controlOut(0x21, 1, 0, 0, null, 1000)
        repeat(3) {
            val status = session.controlIn(0xA1, 3, 0, 0, 6, 1000)
            if (status.size != 6) {
                throw CodimaException("Short DFU GETSTATUS response during image validation")
            }
        }
        session.resetPort(log)
    }

    /**
     * Apple A4 SHAtter openiBoot boot sequence, matching CodimaOS' Python
     * upload_bootloader() and primepwn's boot_iboot(): data DNLOAD blocks
     * (wValue=0), zero-length DNLOAD, custom request 0x21/8, then CLRSTATUS.
     * Do not substitute generic modern DFU image-download framing here.
     */
    internal fun uploadOpeniBootProtocol(
        image: ByteArray,
        controlOut: (requestType: Int, request: Int, value: Int, index: Int, data: ByteArray?, timeoutMs: Int) -> Int,
        onProgress: ((sent: Int, total: Int) -> Unit)? = null,
        onProtocolStep: ((String) -> Unit)? = null,
    ) {
        require(image.isNotEmpty()) { "openiBoot image is empty" }
        var offset = 0
        while (offset < image.size) {
            val amount = minOf(image.size - offset, MAX_PACKET)
            val chunk = image.copyOfRange(offset, offset + amount)
            val sent = controlOut(0x21, 1, 0, 0, chunk, 5000)
            if (sent != amount) {
                throw CodimaException("short openiBoot DFU write at offset $offset: $sent != $amount")
            }
            offset += amount
            onProgress?.invoke(offset, image.size)
        }

        // Match primepwn::boot_iboot() exactly: data DNLOAD blocks, mandatory
        // zero-length DNLOAD finalization, mandatory Apple A4 custom boot request,
        // then best-effort DFU_ABORT. A failed finalize or boot request is fatal;
        // never continue to polling/retry as if the image had been launched.
        onProtocolStep?.invoke("openiBoot image data transferred; finalizing DFU download")
        try {
            val finalizeResult = controlOut(0x21, 1, 0, 0, null, 100)
            if (finalizeResult != 0) {
                throw CodimaException(
                    "DFU finalize returned unexpected length $finalizeResult (expected 0)"
                )
            }
        } catch (t: Throwable) {
            onProtocolStep?.invoke("DFU finalize FAILED: ${t.message}")
            throw CodimaException(
                "openiBoot DFU download finalization (0x21/1, zero length) failed; " +
                    "the image was not handed off to the A4 boot routine.",
                t,
            )
        }

        onProtocolStep?.invoke("DFU download finalized; sending Apple A4 boot request (0x21/8)")
        try {
            val bootResult = controlOut(0x21, 8, 0, 0, null, 100)
            if (bootResult != 0) {
                throw CodimaException(
                    "Apple A4 boot request returned unexpected length $bootResult (expected 0)"
                )
            }
        } catch (t: Throwable) {
            onProtocolStep?.invoke("Apple A4 boot request FAILED: ${t.message}")
            throw CodimaException(
                "Apple A4 boot request (0x21/8) failed; openiBoot was not launched. " +
                    "DFU_ABORT was intentionally not sent.",
                t,
            )
        }

        onProtocolStep?.invoke("Apple A4 boot request accepted; clearing DFU state (0x21/4)")
        // primepwn ignores only this final abort result.
        runCatching { controlOut(0x21, 4, 0, 0, null, 100) }
            .onFailure { onProtocolStep?.invoke("DFU abort request failed (best effort): ${it.message}") }
        onProtocolStep?.invoke("Boot request accepted; waiting for USB re-enumeration")
    }

    private fun sendOpeniBootImage(
        session: UsbSession,
        image: ByteArray,
        onProgress: ((sent: Int, total: Int) -> Unit)? = null,
        onProtocolStep: ((String) -> Unit)? = null,
    ) {
        uploadOpeniBootProtocol(image, { requestType, request, value, index, data, timeout ->
            session.controlOut(requestType, request, value, index, data, timeout)
        }, onProgress, onProtocolStep)
    }

    fun uploadBootloader(
        session: UsbSession,
        imageBytes: ByteArray,
        log: (String) -> Unit,
        onProgress: ((sent: Int, total: Int) -> Unit)? = null,
    ) {
        log("uploading openiBoot (${imageBytes.size} bytes) using Apple A4 SHAtter boot sequence")
        sendOpeniBootImage(session, imageBytes, onProgress, log)
        log("openiBoot upload requests sent; waiting for openiBoot USB re-enumeration (0525:1280)")
    }
}
