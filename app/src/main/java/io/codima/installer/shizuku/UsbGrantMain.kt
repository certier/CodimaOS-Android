package io.codima.installer.shizuku

import android.hardware.usb.UsbDevice
import android.os.IBinder
import android.os.Parcel
import android.os.UserHandle
import android.util.Base64
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * Runs inside an `app_process` started as the shell user (uid 2000) by
 * [ShizukuController]. Shell holds MANAGE_USB, so the hidden IUsbManager grant
 * calls succeed without any Android permission dialog.
 *
 * Do not invoke IUsbManager methods through the concrete `Stub$Proxy` class:
 * it is package-private, so `Method.invoke` throws IllegalAccessException and
 * the caller silently falls back to the system USB permission dialog. Looking
 * the methods up on the public IUsbManager interface avoids that trap.
 */
object UsbGrantMain {
    private const val USB_INTERFACE = "android.hardware.usb.IUsbManager"

    @JvmStatic
    fun main(args: Array<String>) {
        try {
            exemptHiddenApis()

            if (args.size < 2) {
                println("ERR missing arguments")
                return
            }

            val device = decodeDevice(args[0]) ?: return
            val uid = args[1].toIntOrNull()
            if (uid == null) {
                println("ERR invalid uid ${args[1]}")
                return
            }
            val user = UserHandle.getUserHandleForUid(uid)

            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, "usb") as? IBinder
                ?: error("usb service unavailable")
            val manager = Class.forName("android.hardware.usb.IUsbManager\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)
                ?: error("IUsbManager unavailable")

            var persistentOk = false
            var transientOk = false

            try {
                invokeGrant(
                    manager,
                    "setDevicePersistentPermission",
                    arrayOf<Class<*>>(
                        UsbDevice::class.java,
                        Int::class.javaPrimitiveType!!,
                        UserHandle::class.java,
                        Boolean::class.javaPrimitiveType!!,
                    ),
                    arrayOf<Any?>(device, uid, user, true),
                )
                persistentOk = true
            } catch (t: Throwable) {
                println("ERR persistent: ${describe(t)}")
            }

            try {
                invokeGrant(
                    manager,
                    "grantDevicePermission",
                    arrayOf<Class<*>>(UsbDevice::class.java, Int::class.javaPrimitiveType!!),
                    arrayOf<Any?>(device, uid),
                )
                transientOk = true
            } catch (t: Throwable) {
                println("ERR transient: ${describe(t)}")
            }

            println(if (persistentOk || transientOk) "OK" else "FAIL")
        } catch (t: Throwable) {
            println("ERR ${describe(t)}")
        }
    }

    private fun decodeDevice(encoded: String): UsbDevice? {
        return try {
            val raw = Base64.decode(encoded, Base64.DEFAULT)
            val parcel = Parcel.obtain()
            try {
                parcel.unmarshall(raw, 0, raw.size)
                parcel.setDataPosition(0)
                UsbDevice.CREATOR.createFromParcel(parcel)
            } finally {
                parcel.recycle()
            }
        } catch (t: Throwable) {
            println("ERR device: ${describe(t)}")
            null
        }
    }

    private fun invokeGrant(
        manager: Any,
        name: String,
        parameterTypes: Array<Class<*>>,
        arguments: Array<Any?>,
    ) {
        val method = findMethod(manager, name, parameterTypes)
        try {
            method.invoke(manager, *arguments)
        } catch (e: InvocationTargetException) {
            throw e.targetException ?: e
        }
    }

    private fun findMethod(
        manager: Any,
        name: String,
        parameterTypes: Array<Class<*>>,
    ): Method {
        val interfaceMethod = runCatching {
            Class.forName(USB_INTERFACE).getMethod(name, *parameterTypes)
        }.getOrNull()
        if (interfaceMethod != null) {
            return interfaceMethod
        }

        val method = manager.javaClass.getMethod(name, *parameterTypes)
        method.isAccessible = true
        return method
    }

    private fun describe(t: Throwable): String {
        val root = if (t is InvocationTargetException) t.targetException ?: t else t
        val message = root.message?.replace('\n', ' ')?.take(500)
        return if (message.isNullOrBlank()) {
            root.javaClass.name
        } else {
            "${root.javaClass.name}: $message"
        }
    }

    private fun exemptHiddenApis() {
        runCatching {
            val vmRuntime = Class.forName("dalvik.system.VMRuntime")
            val runtime = vmRuntime.getMethod("getRuntime").invoke(null)
            val setExemptions = vmRuntime.getMethod(
                "setHiddenApiExemptions",
                Array<String>::class.java,
            )
            setExemptions.invoke(runtime, arrayOf("L"))
        }
    }
}
