package xyz.wallpanel.app.utils

import timber.log.Timber

/**
 * Talks to root on this specific device through its own adbd, via /system/bin/run-as (patched
 * once via a CVE-2016-5195 / Dirty COW root exploit, run manually over adb - see
 * tools/root-provisioning). The app's own process can't exec run-as directly: it's mode
 * rwxr-x--- root:shell, and the app runs as its own per-app uid (not root, not in group shell).
 * There's no way around that either - /system is the only mount on this device without "nosuid",
 * and it's read-only with remounting blocked by policy even as root, so no setuid helper can be
 * installed anywhere as a workaround.
 *
 * What *is* reachable from the app: this device's own adbd, listening on 127.0.0.1 because
 * persist.adb.tcp.port is set (also done by the provisioning script) with ro.adb.secure=0 (no RSA
 * pairing required). adbd always runs shell commands as uid 2000 (shell) - the exact group
 * run-as's permissions allow - regardless of which local process opened the connection. So the
 * app asks its own adbd to run run-as, instead of trying to run it itself (see LocalAdbClient).
 * Confirmed working end to end on-device: the app's own sandboxed process gets a real root shell
 * through its own loopback adbd this way.
 *
 * Caveat: this device's adbd is old enough that it only seems to service one active TCP client at
 * a time - while a PC is connected to the same adbd (e.g. `adb connect <ip>:5555` for
 * maintenance), the app's own loopback connection can time out with no response. Not an issue in
 * normal unattended operation, only while someone's adb client is also attached.
 *
 * The run-as patch lives in page cache, not the actual block device, so it does NOT survive a
 * reboot/reflash - re-run the provisioning script after any reboot if isRooted() turns false.
 */
object RootHelper {

    private const val ADB_PORT = 5555
    private const val RUN_AS = "//system/bin/run-as"

    @Synchronized
    fun isRooted(): Boolean {
        val output = LocalAdbClient.runShellService(ADB_PORT, RUN_AS, "id\nexit\n")
        if (output == null) {
            Timber.w("isRooted check failed (couldn't reach local adbd)")
            return false
        }
        val rooted = output.contains("uid=0")
        Timber.i("isRooted() -> $rooted")
        return rooted
    }

    /** Runs a shell command as root, via this device's own adbd. Blocking. */
    fun runAsRoot(command: String): Boolean {
        val output = LocalAdbClient.runShellService(ADB_PORT, RUN_AS, "$command\nexit\n")
        if (output == null) {
            Timber.w("runAsRoot failed (couldn't reach local adbd): $command")
            return false
        }
        return true
    }
}
