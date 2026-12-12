package io.codima.installer.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

class CodimaException(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

object UsbIds {
    const val APPLE_VID = 0x05AC
    const val DFU_PID = 0x1227

    const val OPENIBOOT_VID = 0x0525
    const val OPENIBOOT_PID = 0x1280
}

class UsbSession(
    val device: UsbDevice,
    val connection: UsbDeviceConnection,
) : AutoCloseable {

    fun controlOut(
        requestType: Int,
        request: Int,
        value: Int,
        index: Int,
        data: ByteArray? = null,
        timeoutMs: Int = 5000,
    ): Int {
        val len = data?.size ?: 0
        val ret = connection.controlTransfer(requestType, request, value, index, data, len, timeoutMs)
        if (ret < 0) {
            throw CodimaException(
                "USB control OUT failed (reqType=0x${requestType.toString(16)}, req=$request, len=$len)"
            )
        }
        return ret
    }

    fun controlIn(
        requestType: Int,
        request: Int,
        value: Int,
        index: Int,
        length: Int,
        timeoutMs: Int = 5000,
    ): ByteArray {
        val buf = ByteArray(length)
        val ret = connection.controlTransfer(requestType, request, value, index, buf, length, timeoutMs)
        if (ret < 0) {
            throw CodimaException(
                "USB control IN failed (reqType=0x${requestType.toString(16)}, req=$request, len=$length)"
            )
        }
        return if (ret == length) buf else buf.copyOf(ret)
    }

    /**
     * Reads the live USB iSerialNumber string descriptor directly from the device
     * via EP0 GET_DESCRIPTOR, avoiding Android's cached UsbDevice.serialNumber.
     */
    fun readLiveSerial(): String {
        val iSerial = runCatching {
            val devDesc = ByteArray(18)
            val n = connection.controlTransfer(0x80, 0x06, 0x0100, 0, devDesc, 18, 1000)
            if (n >= 17) {
                devDesc[16].toInt() and 0xFF
            } else {
                val raw = connection.rawDescriptors
                if (raw != null && raw.size >= 17) raw[16].toInt() and 0xFF else 0
            }
        }.getOrDefault(0)

        if (iSerial > 0) {
            val langId = runCatching {
                val langBuf = ByteArray(4)
                val n = connection.controlTransfer(
                    0x80, 0x06, 0x0300, 0, langBuf, langBuf.size, 1000
                )
                if (n >= 4) {
                    (langBuf[2].toInt() and 0xFF) or ((langBuf[3].toInt() and 0xFF) shl 8)
                } else {
                    0x0409
                }
            }.getOrDefault(0x0409)

            val str = runCatching {
                val strBuf = ByteArray(255)
                val n = connection.controlTransfer(
                    0x80,
                    0x06,
                    0x0300 or iSerial,
                    langId,
                    strBuf,
                    strBuf.size,
                    1000,
                )
                if (n >= 2 && strBuf[1] == 0x03.toByte()) {
                    val descLen = minOf(n, strBuf[0].toInt() and 0xFF)
                    if (descLen > 2) {
                        String(strBuf, 2, descLen - 2, StandardCharsets.UTF_16LE)
                    } else {
                        ""
                    }
                } else {
                    null
                }
            }.getOrNull()
            if (!str.isNullOrEmpty()) {
                return str
            }
        }

        return runCatching { connection.serial }.getOrNull()
            ?: runCatching { device.serialNumber }.getOrNull()
            ?: ""
    }

    fun resetPort(log: (String) -> Unit = {}): Boolean {
        val fd = connection.fileDescriptor
        if (NativeUsb.isLoaded && fd >= 0) {
            val rc = NativeUsb.nativeResetDevice(fd)
            if (rc == 0) {
                return true
            }
            log("native USBDEVFS_RESET returned $rc, trying framework reset fallback")
        }
        return runCatching {
            val method = UsbDeviceConnection::class.java.getDeclaredMethod("resetDevice")
            method.isAccessible = true
            (method.invoke(connection) as? Boolean) == true
        }.getOrDefault(false)
    }

    override fun close() {
        runCatching { connection.close() }
    }
}

class UsbHostController(
    context: Context,
    private val autoGranter: (suspend (UsbDevice) -> Boolean)? = null,
    private val requireAutoGrantWhenAvailable: (() -> Boolean)? = null,
) {
    private val appContext = context.applicationContext
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as UsbManager

    companion object {
        private const val ACTION_USB_PERMISSION = "io.codima.installer.USB_PERMISSION"
    }

    // A device can be discovered by both the attach receiver and the install
    // polling loop. Share one permission request per USB device to avoid
    // racing PendingIntents and losing the user's grant.
    private val pendingPermissions = ConcurrentHashMap<Int, CompletableDeferred<Boolean>>()
    private var receiverRegistered = false

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_USB_PERMISSION) return
            val dev = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            }
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            if (dev != null) {
                pendingPermissions[dev.deviceId]?.complete(granted)
            } else if (pendingPermissions.size == 1) {
                pendingPermissions.values.firstOrNull()?.complete(granted)
            }
        }
    }

    fun register() {
        if (receiverRegistered) return
        val filter = IntentFilter(ACTION_USB_PERMISSION)
        ContextCompat.registerReceiver(
            appContext,
            usbReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        receiverRegistered = true
    }

    fun unregister() {
        if (!receiverRegistered) return
        runCatching { appContext.unregisterReceiver(usbReceiver) }
        receiverRegistered = false
    }

    fun findDevice(vid: Int, pid: Int): UsbDevice? {
        return usbManager.deviceList.values.firstOrNull {
            it.vendorId == vid && it.productId == pid
        }
    }

    fun hasPermission(device: UsbDevice): Boolean = usbManager.hasPermission(device)

    fun allUsbDevices(): List<UsbDevice> = usbManager.deviceList.values.toList()

    suspend fun requestPermission(device: UsbDevice, timeoutMs: Long = 60_000L): Boolean {
        if (usbManager.hasPermission(device)) return true
        val granter = autoGranter
        if (granter != null) {
            val grantedByShell = try {
                granter.invoke(device)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                false
            }
            if (grantedByShell) {
                // The framework can pick up a shell-side grant a few
                // milliseconds late; do not pop the system dialog meanwhile.
                repeat(20) {
                    if (usbManager.hasPermission(device)) return true
                    delay(100L)
                }
                throw CodimaException(
                    "Shizuku reported a USB grant for " +
                        "%04x:%04x".format(device.vendorId, device.productId) +
                        " but Android still reports hasPermission=false. " +
                        "Refusing to show a second USB permission dialog."
                )
            }
            if (requireAutoGrantWhenAvailable?.invoke() == true) {
                throw CodimaException(
                    "Shizuku is connected but could not grant USB access for " +
                        "%04x:%04x".format(device.vendorId, device.productId) +
                        ". Check Shizuku API permission and its USB grant diagnostics. " +
                        "No Android USB dialog was opened."
                )
            }
        }
        register()

        val created = CompletableDeferred<Boolean>()
        val existing = pendingPermissions.putIfAbsent(device.deviceId, created)
        val deferred = existing ?: created

        if (existing == null) {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val intent = Intent(ACTION_USB_PERMISSION).setPackage(appContext.packageName)
            val pi = PendingIntent.getBroadcast(appContext, device.deviceId, intent, flags)
            try {
                usbManager.requestPermission(device, pi)
            } catch (t: Throwable) {
                pendingPermissions.remove(device.deviceId, deferred)
                throw CodimaException("Could not request USB permission: ${t.message}", t)
            }
        }

        return try {
            val granted = withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
            granted || usbManager.hasPermission(device)
        } finally {
            if (existing == null) {
                pendingPermissions.remove(device.deviceId, deferred)
            }
        }
    }

    suspend fun openDevice(
        device: UsbDevice,
        selectConfiguration: Boolean = false,
    ): UsbSession {
        if (!usbManager.hasPermission(device)) {
            val granted = requestPermission(device)
            if (!granted) {
                throw CodimaException(
                    "USB permission denied for ${device.vendorId.toString(16)}:${device.productId.toString(16)}. " +
                        "Please accept the Android USB permission prompt."
                )
            }
        }
        val conn = usbManager.openDevice(device)
            ?: throw CodimaException("Failed to open USB device ${device.deviceName}")

        // Match the reference PyUSB lifecycle: select the initial DFU
        // configuration once, but do not issue SET_CONFIGURATION on every
        // SHAtter reacquisition after USB resets/re-enumeration. PyUSB also
        // tolerates configuration-selection errors on these Apple devices.
        if (selectConfiguration && device.configurationCount > 0) {
            val configuration = device.getConfiguration(0)
            runCatching { conn.setConfiguration(configuration) }
        }
        return UsbSession(device, conn)
    }

    suspend fun acquire(
        vid: Int,
        pid: Int,
        serialMatch: String? = null,
        serialPredicate: ((String) -> Boolean)? = null,
        timeoutMs: Long = 8_000L,
        pollIntervalMs: Long = 100L,
        permissionTimeoutMs: Long = 60_000L,
        selectConfiguration: Boolean = false,
        notFoundMessage: String,
    ): UsbSession {
        val deadline = System.currentTimeMillis() + timeoutMs
        var permissionDenied = false
        while (true) {
            // Prefer devices the app can already inspect. When identity
            // filtering is requested, this avoids prompting for an unrelated
            // Apple DFU device before checking a permitted Apple TV.
            val candidates = usbManager.deviceList.values
                .filter { it.vendorId == vid && it.productId == pid }
                .sortedByDescending { usbManager.hasPermission(it) }
            for (dev in candidates) {
                if (!usbManager.hasPermission(dev)) {
                    val granted = requestPermission(dev, timeoutMs = permissionTimeoutMs)
                    if (!granted) {
                        permissionDenied = true
                        continue
                    }
                }
                val session = try {
                    openDevice(dev, selectConfiguration = selectConfiguration)
                } catch (e: CodimaException) {
                    // A transient detach during DFU -> openiBoot re-enumeration
                    // is normal. Keep polling until the requested VID:PID appears.
                    if (usbManager.deviceList[dev.deviceName] == null) continue
                    throw e
                }
                if (serialMatch == null && serialPredicate == null) {
                    return session
                }
                val serial = try {
                    session.readLiveSerial()
                } catch (t: Throwable) {
                    session.close()
                    throw CodimaException(
                        "Could not read the Apple USB serial descriptor while selecting a target: ${t.message}",
                        t,
                    )
                }
                val matchesSerial = serialMatch == null ||
                    serial.trim().split(Regex("\\s+")).contains(serialMatch)
                val matchesPredicate = try {
                    serialPredicate?.invoke(serial) ?: true
                } catch (t: Throwable) {
                    session.close()
                    throw t
                }
                if (matchesSerial && matchesPredicate) {
                    return session
                }
                session.close()
            }
            if (System.currentTimeMillis() >= deadline) {
                if (permissionDenied) {
                    throw CodimaException(
                        "USB permission was not granted for ${vid.toString(16).padStart(4, '0')}:" +
                            "${pid.toString(16).padStart(4, '0')}."
                    )
                }
                throw CodimaException(notFoundMessage)
            }
            delay(pollIntervalMs)
        }
    }
}
