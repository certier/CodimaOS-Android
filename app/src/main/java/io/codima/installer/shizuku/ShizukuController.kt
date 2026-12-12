package io.codima.installer.shizuku

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.os.Parcel
import android.os.Process
import android.os.UserHandle
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.ShizukuRemoteProcess
import rikka.shizuku.SystemServiceHelper

enum class ShizukuState {
    UNAVAILABLE,
    PERMISSION_REQUIRED,
    READY,
}

object ShizukuController {
    const val PERMISSION_REQUEST_CODE = 1001

    private const val GRANT_ATTEMPTS = 2
    private const val GRANT_TIMEOUT_MS = 8_000L
    private const val USB_INTERFACE = "android.hardware.usb.IUsbManager"

    private val grantMutex = Mutex()

    val isAvailable: Boolean
        get() = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    val isGranted: Boolean
        get() = runCatching {
            isAvailable && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

    val state: ShizukuState
        get() = when {
            !isAvailable -> ShizukuState.UNAVAILABLE
            isGranted -> ShizukuState.READY
            else -> ShizukuState.PERMISSION_REQUIRED
        }

    fun requestPermission(): Boolean = runCatching {
        Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
    }.isSuccess

    /**
     * Grants our app's UID access to [device] from a shell-UID process started
     * through Shizuku. Shell (uid 2000) holds MANAGE_USB, so this bypasses the
     * Android USB permission dialog. Requires the Shizuku API permission.
     */
    suspend fun grantUsbPermission(
        context: Context,
        device: UsbDevice,
        log: (String) -> Unit = {},
    ): Boolean = withContext(Dispatchers.IO) {
        grantMutex.withLock {
            if (!isGranted) {
                log("Shizuku permission is not granted")
                return@withLock false
            }

            val encoded = marshalDevice(device, log) ?: return@withLock false
            val command = UsbGrantCommand.build(
                apkPath = context.applicationInfo.sourceDir,
                encodedDevice = encoded,
                uid = Process.myUid(),
                packageName = context.packageName,
            )

            repeat(GRANT_ATTEMPTS) { attempt ->
                val result = runGrantProcess(command)
                if (result.granted) {
                    log("Shizuku USB grant succeeded" + result.detailSuffix())
                    return@withLock true
                }
                log(
                    "Shizuku USB grant attempt ${attempt + 1}/$GRANT_ATTEMPTS failed" +
                        result.detailSuffix()
                )
                if (attempt < GRANT_ATTEMPTS - 1) {
                    delay(250L)
                }
            }

            if (grantUsbPermissionInProcess(device, context.packageName, log)) {
                log("USB permission granted through the Shizuku binder")
                return@withLock true
            }

            false
        }
    }

    private data class GrantResult(
        val granted: Boolean,
        val detail: String,
    ) {
        fun detailSuffix(): String = if (detail.isBlank()) "" else " ($detail)"
    }

    private fun marshalDevice(device: UsbDevice, log: (String) -> Unit): String? {
        return runCatching {
            val parcel = Parcel.obtain()
            try {
                device.writeToParcel(parcel, 0)
                Base64.encodeToString(parcel.marshall(), Base64.NO_WRAP)
            } finally {
                parcel.recycle()
            }
        }.onFailure { t ->
            log("could not marshal USB device: ${describe(t)}")
        }.getOrNull()
    }

    private suspend fun runGrantProcess(command: String): GrantResult {
        val process = try {
            startShellProcess(command)
        } catch (t: Throwable) {
            return GrantResult(false, describe(t))
        }

        val stdout = StringBuilder()
        val stderr = StringBuilder()
        val outReader = Thread {
            runCatching {
                process.inputStream.bufferedReader().forEachLine { stdout.appendLine(it) }
            }
        }.apply { isDaemon = true; start() }
        val errReader = Thread {
            runCatching {
                process.errorStream.bufferedReader().forEachLine { stderr.appendLine(it) }
            }
        }.apply { isDaemon = true; start() }

        val deadline = System.currentTimeMillis() + GRANT_TIMEOUT_MS
        var exited = false
        while (System.currentTimeMillis() < deadline) {
            if (runCatching { process.exitValue() }.isSuccess) {
                exited = true
                break
            }
            delay(50L)
        }
        if (!exited) {
            runCatching { process.destroy() }
            outReader.join(500L)
            errReader.join(500L)
            val output = outputDetail(stdout, stderr)
            return GrantResult(
                false,
                if (output.isBlank()) "helper timed out" else "helper timed out: $output",
            )
        }

        outReader.join(1_000L)
        errReader.join(1_000L)

        val granted = stdout.toString().lineSequence().any { it.trim() == "OK" }
        return GrantResult(granted, outputDetail(stdout, stderr))
    }

    private fun outputDetail(stdout: StringBuilder, stderr: StringBuilder): String {
        val text = (stderr.toString() + "\n" + stdout.toString()).trim()
        return text.replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
    }

    /**
     * Fallback that forwards binder transactions to the usb service through
     * Shizuku (executing as shell) instead of spawning app_process.
     */
    private fun grantUsbPermissionInProcess(
        device: UsbDevice,
        packageName: String,
        log: (String) -> Unit,
    ): Boolean {
        return runCatching {
            val service = SystemServiceHelper.getSystemService("usb")
                ?: error("usb service unavailable")
            val wrapper = ShizukuBinderWrapper(service)
            val uid = Process.myUid()
            val user = UserHandle.getUserHandleForUid(uid)
            val stub = Class.forName("android.hardware.usb.IUsbManager\$Stub")

            fun transactionCode(name: String): Int {
                val field = stub.getDeclaredField("TRANSACTION_$name")
                field.isAccessible = true
                return field.getInt(null)
            }

            fun transact(name: String, writeArguments: (Parcel) -> Unit): Boolean {
                val data = Parcel.obtain()
                val reply = Parcel.obtain()
                try {
                    data.writeInterfaceToken(USB_INTERFACE)
                    writeArguments(data)
                    if (!wrapper.transact(transactionCode(name), data, reply, 0)) {
                        return false
                    }
                    reply.readException()
                    return true
                } finally {
                    data.recycle()
                    reply.recycle()
                }
            }

            // The transaction name is unchanged across Android 16/17, but
            // its parcel layout changed. Detect the actual interface signature
            // before writing Binder data; trying the modern layout against an
            // old service can be misinterpreted as a legacy UID argument.
            val modernApi = runCatching {
                Class.forName(USB_INTERFACE).getMethod(
                    "grantDevicePermission",
                    UsbDevice::class.java,
                    String::class.java,
                    Int::class.javaPrimitiveType!!,
                    Boolean::class.javaPrimitiveType!!,
                )
            }.isSuccess

            if (modernApi) {
                runCatching {
                    transact("grantDevicePermission") { data ->
                        data.writeInt(1)
                        device.writeToParcel(data, 0)
                        data.writeString(packageName)
                        data.writeInt(uid)
                        data.writeInt(1)
                    }
                }.onFailure { t ->
                    log("in-process Android 17 USB grant failed: ${describe(t)}")
                }.getOrDefault(false)
            } else {
                // Android 16 and earlier use separate persistent and transient
                // methods, with the legacy four-argument persistent parcel shape.
                val persistentGranted = runCatching {
                    transact("setDevicePersistentPermission") { data ->
                        data.writeInt(1)
                        device.writeToParcel(data, 0)
                        data.writeInt(uid)
                        data.writeInt(1)
                        user.writeToParcel(data, 0)
                        data.writeInt(1)
                    }
                }.onFailure { t ->
                    log("in-process persistent USB grant unavailable: ${describe(t)}")
                }.getOrDefault(false)

                val transientGranted = runCatching {
                    transact("grantDevicePermission") { data ->
                        data.writeInt(1)
                        device.writeToParcel(data, 0)
                        data.writeInt(uid)
                    }
                }.onFailure { t ->
                    log("in-process legacy USB grant unavailable: ${describe(t)}")
                }.getOrDefault(false)

                persistentGranted || transientGranted
            }
        }.onFailure { t ->
            log("in-process USB grant failed: ${describe(t)}")
        }.getOrDefault(false)
    }

    suspend fun dumpUsbService(): String = withContext(Dispatchers.IO) {
        check(isGranted) { "Shizuku API permission is not granted" }
        val process = startShellProcess("/system/bin/dumpsys usb")
        try {
            val output = kotlinx.coroutines.withTimeout(10_000L) {
                process.inputStream.bufferedReader().use { it.readText() }
            }
            val exitCode = runCatching { process.exitValue() }.getOrDefault(0)
            if (exitCode != 0) {
                val error = runCatching { process.errorStream.bufferedReader().readText() }
                    .getOrDefault("")
                error("dumpsys usb exited with $exitCode: ${error.take(500)}")
            }
            output.take(12_000)
        } finally {
            runCatching { process.destroy() }
        }
    }

    private fun startShellProcess(command: String): ShizukuRemoteProcess {
        val method = try {
            Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java,
            )
        } catch (t: NoSuchMethodException) {
            throw IllegalStateException(
                "installed Shizuku does not expose newProcess; update the app", t
            )
        }
        method.isAccessible = true
        val result = method.invoke(
            null,
            arrayOf("/system/bin/sh", "-c", command),
            null,
            null,
        )
        return result as ShizukuRemoteProcess
    }

    private fun describe(t: Throwable): String {
        val message = (t.message ?: "").replace('\n', ' ').take(300)
        return if (message.isBlank()) t.javaClass.simpleName else "${t.javaClass.simpleName}: $message"
    }
}
