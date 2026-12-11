package xyz.wallpanel.app.utils

import android.content.Context
import timber.log.Timber
import java.io.File
import java.io.IOException

/**
 * Talks to root on this specific device through its own adbd, via /system/bin/run-as (patched
 * via a CVE-2016-5195 / Dirty COW root exploit - originally run manually over adb, see
 * tools/root-provisioning, but now also repeatable by the app itself, see [selfRoot]). The app's
 * own process can't exec run-as directly: it's mode rwxr-x--- root:shell, and the app runs as its
 * own per-app uid (not root, not in group shell). There's no way around that either - /system is
 * the only mount on this device without "nosuid", and it's read-only with remounting blocked by
 * policy even as root, so no setuid helper can be installed anywhere as a workaround.
 *
 * What *is* reachable from the app: this device's own adbd, listening on 127.0.0.1 because
 * persist.adb.tcp.port is set (also done once by the provisioning script - a real persisted
 * system property, unlike the run-as patch below) with ro.adb.secure=0 (no RSA pairing required).
 * adbd always runs shell commands as uid 2000 (shell) - the exact group run-as's permissions
 * allow, and also the uid needed to re-run the root exploit itself (see [selfRoot]) - regardless
 * of which local process opened the connection. So the app asks its own adbd to do things, instead
 * of trying to do them itself (see LocalAdbClient). Confirmed working end to end on-device: the
 * app's own sandboxed process gets a real root shell through its own loopback adbd this way.
 *
 * Caveat: this device's adbd is old enough that it only seems to service one active TCP client at
 * a time - while a PC is connected to the same adbd (e.g. `adb connect <ip>:5555` for
 * maintenance), the app's own loopback connection can time out with no response. Not an issue in
 * normal unattended operation, only while someone's adb client is also attached.
 *
 * Related caveat, confirmed on-device: this adbd also needs a brief pause between one connection
 * closing and the next opening, even back-to-back from the same source with nothing else
 * attached - without it the next connection's handshake can time out. This bit
 * [RootBacklightController]'s own call pattern specifically: it calls [selfRoot] (which ends with
 * its own connection, an [isRooted] check) and then immediately [runAsRoot] right after, with no
 * gap - exactly the back-to-back pattern that times out. [retrying] below covers both.
 */
object RootHelper {

    private const val ADB_PORT = 5555
    private const val RUN_AS = "//system/bin/run-as"
    private const val TMP_DIR = "/data/local/tmp"
    // Bounded deliberately low: selfRoot() alone chains two retrying isRooted() checks around
    // the (non-retried) exploit run, and RootBacklightController retries runAsRoot() again right
    // after that - all on top of each other on the path from a single touch-wake. With a short
    // configured inactivityTime (e.g. 15s), too generous a worst case here lets the *next* dim
    // cycle's sleepPanel() queue up and run right behind a wake that's still catching up,
    // undoing it. Each retrying{} call's own worst case is RETRY_ATTEMPTS * LocalAdbClient's
    // socket timeout, plus backoff - keep that well under a typical short inactivityTime.
    private const val RETRY_ATTEMPTS = 3
    private const val RETRY_DELAY_MS = 200L

    @Synchronized
    fun isRooted(): Boolean {
        val output = retrying { LocalAdbClient.runShellService(ADB_PORT, RUN_AS, "id\nexit\n") }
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
        val output = retrying { LocalAdbClient.runShellService(ADB_PORT, RUN_AS, "$command\nexit\n") }
        if (output == null) {
            Timber.w("runAsRoot failed (couldn't reach local adbd): $command")
            return false
        }
        return true
    }

    /** Retries [step] a few times with a growing pause before each attempt after the first. */
    private inline fun retrying(step: () -> String?): String? {
        for (attempt in 1..RETRY_ATTEMPTS) {
            if (attempt > 1) Thread.sleep(RETRY_DELAY_MS * (attempt - 1))
            step()?.let { return it }
        }
        return null
    }

    /**
     * The run-as patch lives in page cache, not the actual block device, so it does NOT survive a
     * reboot/reflash - [isRooted] turns false again. Re-applies it from the app's own bundled
     * copy of the exploit, with no adb/PC needed. The exploit bytes never travel over the adbd
     * connection itself: adbd's "sync:" (file push) fails over loopback on this device, and its
     * "shell:" service allocates a pty that mangles binary stdin - both confirmed on-device. So
     * the app writes the exploit to its own external files dir with plain file I/O instead (shell,
     * uid 2000, is in the sdcard_r/sdcard_rw groups and can read/copy from there - confirmed), and
     * only asks adbd to `cp` and run it, which is a short text command exactly like the ones
     * [isRooted] already sends successfully. Blocking - call off the main thread. Safe to call
     * unconditionally; it's a no-op (just confirms [isRooted]) when root is already present.
     */
    @Synchronized
    fun selfRoot(context: Context): Boolean {
        if (isRooted()) return true
        Timber.i("selfRoot: not rooted, re-applying the exploit via local adbd")

        val extDir = context.getExternalFilesDir(null)
        if (extDir == null) {
            Timber.w("selfRoot: no external files dir available")
            return false
        }
        if (!copyAsset(context, "root/dcow_exploit", File(extDir, "dcow")) ||
            !copyAsset(context, "root/run-as_payload", File(extDir, "run-as-payload"))
        ) {
            Timber.w("selfRoot: failed to stage exploit files for adbd to pick up")
            return false
        }

        // extDir.absolutePath is /storage/emulated/0/... from the app's own uid, but this
        // device's shell-visible alias for that same path is /sdcard/... (confirmed on-device:
        // /storage/emulated/0 doesn't exist from adbd's shell, only /storage/emulated/legacy,
        // which /sdcard also points to) - so address it the way any adb shell command would.
        val extDcow = "/sdcard/Android/data/${context.packageName}/files/dcow"
        val extPayload = "/sdcard/Android/data/${context.packageName}/files/run-as-payload"
        val dcowPath = "$TMP_DIR/dcow"
        val payloadPath = "$TMP_DIR/run-as-payload"
        val exploitCommand = "cp '$extDcow' $dcowPath && cp '$extPayload' $payloadPath && " +
            "chmod 755 $dcowPath $payloadPath && $dcowPath $payloadPath //system/bin/run-as ; sync"

        val output = LocalAdbClient.runShellService(ADB_PORT, exploitCommand)
        if (output == null) {
            Timber.w("selfRoot: couldn't reach local adbd to run the exploit")
            return false
        }
        Timber.i("selfRoot: exploit output: $output")

        val rooted = isRooted()
        Timber.i("selfRoot: result -> $rooted")
        return rooted
    }

    private fun copyAsset(context: Context, assetPath: String, dest: File): Boolean {
        return try {
            context.assets.open(assetPath).use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            true
        } catch (e: IOException) {
            Timber.w(e, "selfRoot: couldn't stage bundled asset $assetPath")
            false
        }
    }
}
