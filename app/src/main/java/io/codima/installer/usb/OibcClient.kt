package io.codima.installer.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import kotlinx.coroutines.delay
import java.nio.charset.StandardCharsets

/**
 * openiBoot USB console (OiBC) transport.
 * Ported from CodimaOS/installer/codima_install/oibc.py.
 */
class OibcClient private constructor(
    private val session: UsbSession,
    private val usbInterface: UsbInterface,
    private val epOut: UsbEndpoint,
    private val epIn: UsbEndpoint,
    private val timeoutMs: Int = 20_000,
) : AutoCloseable {

    companion object {
        const val SEND_EP = 0x02
        const val RECV_EP = 0x81
        const val FILE_ADDR = 0x09000000L
        const val CHUNK = 512

        fun open(session: UsbSession): OibcClient {
            if (session.device.interfaceCount < 1) {
                session.close()
                throw CodimaException("openiBoot device exposes no USB interfaces")
            }

            // The reference OiBC client selects configuration here, separately
            // from the DFU acquisition path. Match its best-effort behavior.
            if (session.device.configurationCount > 0) {
                runCatching {
                    session.connection.setConfiguration(session.device.getConfiguration(0))
                }
            }

            val intf = session.device.getInterface(0)
            if (!session.connection.claimInterface(intf, true)) {
                session.close()
                throw CodimaException(
                    "Could not claim the openiBoot USB interface. Reconnect the cable and retry."
                )
            }

            try {
                var outEp: UsbEndpoint? = null
                var inEp: UsbEndpoint? = null
                for (i in 0 until intf.endpointCount) {
                    val ep = intf.getEndpoint(i)
                    if (ep.address == SEND_EP &&
                        ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                        ep.direction == UsbConstants.USB_DIR_OUT
                    ) outEp = ep
                    if (ep.address == RECV_EP &&
                        ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                        ep.direction == UsbConstants.USB_DIR_IN
                    ) inEp = ep
                }
                // Preserve compatibility with descriptor variants, but prefer
                // the protocol's documented 0x02 OUT / 0x81 IN endpoints.
                if (outEp == null || inEp == null) {
                    for (i in 0 until intf.endpointCount) {
                        val ep = intf.getEndpoint(i)
                        if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                            if (ep.direction == UsbConstants.USB_DIR_OUT && outEp == null) outEp = ep
                            if (ep.direction == UsbConstants.USB_DIR_IN && inEp == null) inEp = ep
                        }
                    }
                }

                if (outEp == null || inEp == null) {
                    throw CodimaException("openiBoot bulk endpoints (0x02 / 0x81) not found")
                }
                return OibcClient(session, intf, outEp, inEp)
            } catch (t: Throwable) {
                runCatching { session.connection.releaseInterface(intf) }
                session.close()
                throw t
            }
        }
    }

    val logs = mutableListOf<String>()

    fun drain(
        quiet: Boolean = false,
        limit: Int = 100,
        firstTimeoutMs: Int = timeoutMs,
        log: (String) -> Unit = {},
    ): String {
        val sb = StringBuilder()
        val buf = ByteArray(512)
        for (i in 0 until limit) {
            val tmo = if (sb.isEmpty()) firstTimeoutMs else 50
            val n = session.connection.bulkTransfer(epIn, buf, buf.size, tmo)
            if (n <= 0) break
            sb.append(String(buf, 0, n, StandardCharsets.UTF_8))
        }
        val joined = sb.toString()
        if (joined.isNotEmpty()) {
            logs.add(joined)
            if (!quiet) {
                log(joined.trimEnd())
            }
        }
        return joined
    }

    fun write(data: ByteArray) {
        if (data.isEmpty()) {
            val ret = session.connection.bulkTransfer(epOut, ByteArray(0), 0, timeoutMs)
            if (ret < 0) {
                throw CodimaException("USB bulk ZLP write failed")
            }
            return
        }
        val ret = session.connection.bulkTransfer(epOut, data, data.size, timeoutMs)
        if (ret < 0 || ret != data.size) {
            throw CodimaException("USB bulk write failed ($ret != ${data.size})")
        }
    }

    suspend fun initialize(log: (String) -> Unit = {}) {
        runCatching {
            session.connection.bulkTransfer(epOut, ByteArray(0), 0, 1000)
        }
        delay(200L)
        drain(quiet = true, firstTimeoutMs = 1500, log = log)
    }

    suspend fun command(text: String, settleMs: Long = 350L, log: (String) -> Unit): String {
        log("oib> $text")
        write((text + "\n").toByteArray(StandardCharsets.US_ASCII))
        delay(settleMs)
        return drain(quiet = true, firstTimeoutMs = 2000, log = log)
    }

    suspend fun sendFile(
        data: ByteArray,
        addr: Long = FILE_ADDR,
        log: (String) -> Unit,
        onProgress: ((sent: Int, total: Int) -> Unit)? = null,
    ) {
        log("pushing ${data.size} bytes to 0x${addr.toString(16).padStart(8, '0')}")
        val header = "sendfile 0x${addr.toString(16).padStart(8, '0')} ${data.size}\n"
            .toByteArray(StandardCharsets.US_ASCII)
        write(header)
        delay(200L)

        var offset = 0
        val total = data.size
        while (offset < total) {
            val len = minOf(CHUNK, total - offset)
            val ret = session.connection.bulkTransfer(epOut, data, offset, len, timeoutMs)
            if (ret < 0 || ret != len) {
                throw CodimaException("USB bulk chunk write failed at offset $offset ($ret != $len)")
            }
            offset += len
            onProgress?.invoke(offset, total)
        }

        delay(600L)
        drain(quiet = true, firstTimeoutMs = 2500, log = log)
    }

    suspend fun boot(
        kernel: ByteArray,
        initrd: ByteArray? = null,
        boot: Boolean = true,
        log: (String) -> Unit,
        onProgress: ((sent: Int, total: Int) -> Unit)? = null,
    ) {
        sendFile(kernel, FILE_ADDR, log, onProgress)
        // This same staging address is intentional. Upstream openiBoot's
        // actions.c cmd_setup_kernel() copies received_file_size bytes from
        // 0x09000000 into a separately allocated buffer when it handles
        // "kernel". Only after that command completes do we send the initrd
        // to the same staging address; cmd_setup_initrd() makes its own copy.
        // Reference: iDroid-Project/openiBoot, actions.c:
        // https://github.com/iDroid-Project/openiBoot/blob/866562fdb1cfd019bcd77885c80fbf0af65d5c15/actions.c
        // The matching sendfile receiver is acm/acm.c in that revision.
        val reply = command(
            "kernel \"console=tty0 loglevel=6 vt.global_cursor_default=0 consoleblank=0\"",
            log = log,
        )
        if (reply.lowercase().contains("error")) {
            log("warning: openiBoot reported an error setting the kernel")
        }

        if (initrd != null) {
            sendFile(initrd, FILE_ADDR, log, onProgress)
            command("initrd", log = log)
        }

        if (boot) {
            log("booting CodimaOS")
            write("boot\n".toByteArray(StandardCharsets.US_ASCII))
            delay(1000L)
        } else {
            log("kernel staged; run `boot` in the console to start")
        }
    }

    override fun close() {
        runCatching { session.connection.releaseInterface(usbInterface) }
        session.close()
    }
}
