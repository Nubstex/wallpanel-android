# Disables vendor/AOSP bloat on a rooted Philips 10BDL3051T signage tablet that this app never
# uses - pure demo apps, unused system apps, and a couple of risk-reduction removals (an open FTP
# server, telephony stack with no SIM ever installed). Needs root (see root-tablet.ps1) - `pm
# disable-user` run as the plain `shell` user is silently a no-op on this device's firmware, so
# this goes through //system/bin/run-as like everything else here.
#
# Uses `pm disable-user`, not `pm uninstall`: the APKs and their data stay in place and nothing
# is removed from the filesystem, so this is trivially reversible (re-run with -Undo) and safe to
# re-run.
#
# A couple of these packages may be mid-restart when disabled (if they were running at the time),
# which briefly spams logcat with restart-loop crash reports until the next reboot cleanly skips
# starting them at all - this is expected and harmless, but reboot once after running this to
# settle it immediately instead of waiting for it to happen on its own.
#
# Left alone deliberately (don't add these without checking first - see README.md "What not to
# touch"): com.tpv.ScalarService (likely backs this app's own SICP screen control), com.tpv.
# apkmonitor (probable crash watchdog), com.tpv.RemoteControlService / tpvmailservice (remote
# management), com.tpv.app.tpvlauncher / defaulthome (kiosk launcher fallback),
# com.tpv.CheckAndUpdateSignageSettingsService (firmware update mechanism), android:
# userExpericenceService (not a separate package - it's baked into framework-res.apk itself).

param(
    [string]$AdbPath = "C:\Users\Kacper\Desktop\scrcpy-win64-v5.0\adb.exe",
    [string]$Serial = "",
    [switch]$Undo,
    [switch]$IncludeTelephonyAndRemote
)

$ErrorActionPreference = "Continue"

function Invoke-Adb {
    param([string[]]$Cmd)
    if ($Serial) { & $AdbPath -s $Serial @Cmd }
    else { & $AdbPath @Cmd }
}

function Invoke-AdbShellStdin {
    param([string]$StdinText, [string[]]$Cmd)
    if ($Serial) { $StdinText | & $AdbPath -s $Serial @Cmd }
    else { $StdinText | & $AdbPath @Cmd }
}

if (-not $Serial) {
    $deviceLines = (Invoke-Adb @("devices")) | Select-String "\tdevice$"
    if ($deviceLines.Count -eq 0) {
        throw "No device found. Connect over USB or `"$AdbPath`" connect <tablet-ip>:5555 first."
    }
    $serials = @($deviceLines | ForEach-Object { ($_ -split "\t")[0] })
    if ($serials.Count -gt 1) {
        Write-Host "Multiple devices connected:" -ForegroundColor Yellow
        $serials | ForEach-Object { Write-Host "  $_" }
        throw "Re-run with -Serial <serial> to pick one."
    }
    $Serial = $serials[0]
}
Write-Host "Using device: $Serial"

# Pure demo/unused apps - zero functional risk to the kiosk.
$safePackages = @(
    "org.chromium.chrome",
    "org.chromium.content_shell_apk",
    "com.android.music",
    "com.android.musicfx",
    "com.android.musicvis",
    "com.android.gallery3d",
    "com.svox.pico",
    "com.android.printspooler",
    "com.android.bluetooth",
    "com.android.wallpaper.holospiral",
    "com.android.wallpaper.livepicker",
    "com.android.wallpapercropper",
    "com.android.magicsmoke",
    "com.android.noisefield",
    "com.android.galaxy4",
    "com.android.phasebeam",
    "com.android.dreams.basic",
    "com.android.dreams.phototable",
    "org.swiftp",
    "com.product.test",
    "com.tpv.app.pdf",
    "com.tpv.app.filemanager",
    "com.tpv.app.browserbookmark",
    "com.tpv.app.mediaplayer",
    "com.tpv.smartcms",
    "com.tpv.oobe"
)

# Only disable these if you're sure you don't use anything telephony/SMS related (no SIM is
# ever installed in this tablet, so this is normally safe too, but it's a deeper framework
# dependency than the list above). Does NOT include com.iqt.iqqijni.tp.international.rc: despite
# the name (an IR remote control package), it also provides this device's only on-screen
# keyboard (.IMEService) - disabling it leaves no way to type anywhere on the device at all.
$riskierPackages = @(
    "com.android.phone",
    "com.android.providers.telephony",
    "com.android.providers.contacts",
    "com.android.providers.calendar",
    "com.android.smspush"
)

$packages = $safePackages
if ($IncludeTelephonyAndRemote) { $packages += $riskierPackages }

$action = if ($Undo) { "enable" } else { "disable-user --user 0" }
$verb = if ($Undo) { "Re-enabling" } else { "Disabling" }

Write-Host "`n=== $verb $($packages.Count) packages on the tablet ===" -ForegroundColor Cyan
foreach ($pkg in $packages) {
    Write-Host -NoNewline "$pkg : "
    $result = (Invoke-AdbShellStdin "pm $action $pkg`nexit`n" @("shell", "//system/bin/run-as")) |
        Select-String "new state|Unknown package"
    if ($result) { Write-Host $result } else { Write-Host "(no response - check adb connection)" -ForegroundColor Yellow }
}

if (-not $Undo) {
    Write-Host "`nReboot the tablet now to cleanly stop anything that was still running:" -ForegroundColor Cyan
    Write-Host "  & `"$AdbPath`" -s $Serial shell reboot"
}
