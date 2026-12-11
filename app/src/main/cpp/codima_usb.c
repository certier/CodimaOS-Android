#include <errno.h>
#include <jni.h>
#include <linux/usbdevice_fs.h>
#include <sys/ioctl.h>

JNIEXPORT jint JNICALL
Java_io_codima_installer_usb_NativeUsb_nativeResetDevice(
    JNIEnv *env,
    jclass clazz,
    jint fd
) {
    (void)env;
    (void)clazz;
    if (fd < 0) {
        return -EBADF;
    }
    if (ioctl(fd, USBDEVFS_RESET, 0) < 0) {
        return -errno;
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_io_codima_installer_usb_NativeUsb_nativeClearHalt(
    JNIEnv *env,
    jclass clazz,
    jint fd,
    jint endpoint
) {
    (void)env;
    (void)clazz;
    if (fd < 0) {
        return -EBADF;
    }
    unsigned int ep = (unsigned int)endpoint;
    if (ioctl(fd, USBDEVFS_CLEAR_HALT, &ep) < 0) {
        return -errno;
    }
    return 0;
}
