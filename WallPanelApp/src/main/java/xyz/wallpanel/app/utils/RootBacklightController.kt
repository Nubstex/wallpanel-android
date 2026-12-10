package xyz.wallpanel.app.utils

import android.os.Handler
import android.os.Looper
import timber.log.Timber
import java.util.concurrent.Executors

/**
 * Controls the physical backlight directly via sysfs, bypassing SICP's screen-power command.
 * Unlike SICP screen off, this leaves the touch digitizer (goodix-ts, a separate I2C device on
 * this hardware) fully responsive - verified on-device via getevent while the backlight was
 * powered down. Requires root (see RootHelper) to already be provisioned on this device.
 */
object RootBacklightController {
    private const val BACKLIGHT_POWER_NODE = "/sys/class/backlight/rk28_bl/bl_power"

    private const val POWER_ON = 0
    private const val POWER_OFF = 4 // FB_BLANK_POWERDOWN

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Fire-and-forget: does the root shell call on a background thread. */
    fun setPanelBacklight(on: Boolean, onResult: ((Boolean) -> Unit)? = null) {
        executor.execute {
            val success = setPanelBacklightBlocking(on)
            if (onResult != null) mainHandler.post { onResult(success) }
        }
    }

    private fun setPanelBacklightBlocking(on: Boolean): Boolean {
        if (!RootHelper.isRooted()) {
            Timber.w("Cannot set root backlight power, device isn't rooted (see RootHelper)")
            return false
        }
        val value = if (on) POWER_ON else POWER_OFF
        val ok = RootHelper.runAsRoot("echo $value > $BACKLIGHT_POWER_NODE")
        if (!ok) Timber.w("Failed to write $value to $BACKLIGHT_POWER_NODE")
        return ok
    }
}
