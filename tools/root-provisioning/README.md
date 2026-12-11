# Rooting the Philips 10BDL3051T signage tablet

This device (Philips 10BDL3051T, Rockchip RK3188, kernel 3.0.36 built Nov 2016, Android 4.4.4,
fingerprint `Philips/rpa184/rpa184:4.4.4/KTU84Q/FB01.03.48`) predates the Dirty COW fix
(CVE-2016-5195), `/system` is read-only, and there's no OEM unlock / custom recovery available for
it - so this is the only practical way to get root. Everything here is driven from a PC over adb;
nothing needs to be installed on the tablet beyond the app itself.

## One-time setup (per tablet)

```powershell
.\root-tablet.ps1
```

Plug the tablet in over USB first (enable USB debugging in Settings if this is a fresh unit) and
just run the script - it auto-detects the device, pushes the exploit, patches
`/system/bin/run-as` into a root shell, and turns on `adb` over the network on port 5555
(`persist.adb.tcp.port`), so you don't need USB again afterwards:

```powershell
& "C:\Users\Kacper\Desktop\scrcpy-win64-v5.0\adb.exe" connect <tablet-ip>:5555
```

Run it again any time `id | adb shell //system/bin/run-as` stops showing `uid=0` - most commonly
right after a reboot, since the patch lives in page cache and doesn't survive one. **The app does
this itself automatically now** (`RootHelper.selfRoot`, see below) - this manual script is for
first-time setup on a new tablet, or if you ever need a root shell from a PC directly.

Get a root shell any time with:

```powershell
"id" | & "C:\Users\Kacper\Desktop\scrcpy-win64-v5.0\adb.exe" shell //system/bin/run-as
```

## How the app stays rooted on its own

`RootHelper.selfRoot()` re-applies the same exploit automatically, from inside the app, with no
PC involved - it runs on every screen wake attempt (and once the setting is enabled), so a reboot
costs at most one touch-wake cycle before root (and this app's own root-backed backlight control)
comes back on its own. See the kdoc on `RootHelper`, `LocalAdbClient`, and
`RootBacklightController` in `WallPanelApp/.../utils/` for exactly how and why - in short: the
app's own adbd (`127.0.0.1:5555`, `ro.adb.secure=0`) always runs shell commands as uid 2000
(shell), the same uid `/system/bin/run-as`'s permissions (`750 root:shell`) allow, and the app
writes the bundled exploit bytes to its own external files dir (plain file I/O, no ADB protocol
involved) so adbd only ever has to run a short, reliable text command (`cp` + `chmod` + run it).

This means **you never need to run `root-tablet.ps1` again after the very first time**, on any
tablet that already has it from the one-time setup above - reboots, power cuts, and firmware
resets of the root patch all self-heal. The only thing that doesn't survive a full factory
reset / reflash is the exploit binaries bundled in the app itself, which get reinstalled with any
new APK build.

## What root actually unlocks here

- **Direct backlight control** (`RootBacklightController`, `/sys/class/backlight/rk28_bl/bl_power`)
  instead of going through SICP screen-power - the touch digitizer stays responsive while the
  screen is "off" on this hardware, which SICP's screen-off does not allow.
- **System property changes that need root** (`setprop persist.adb.tcp.port`, etc.) - most
  `persist.*` properties can't be set from the `shell` uid alone.
- **Disabling bloat / unused system apps** (`pm disable-user`, see `debloat-tablet.ps1`) - plain
  `adb shell pm disable-user` is silently a no-op on this firmware (unlike most stock Android
  devices where `shell` can do this directly); it only works run through `run-as` as root.
- **Reading/writing anything under `/data/data/<pkg>` for other packages**, `/system` (still
  read-only even as root - SELinux policy blocks remounting it, so this doesn't unlock system
  file modification), and arbitrary `/sys` and `/proc` nodes the `shell` uid can't touch.
- **A real root shell for ad-hoc debugging** any time, from a PC or from the app itself.

## What *not* to touch (debloat caveats)

See the top of `debloat-tablet.ps1` for the exact list this was checked against. In short: leave
`com.tpv.ScalarService`, `com.tpv.apkmonitor`, `com.tpv.RemoteControlService` /
`tpvmailservice`, `com.tpv.app.tpvlauncher` / `defaulthome`, and
`com.tpv.CheckAndUpdateSignageSettingsService` alone unless you've confirmed you don't need
SICP screen control, crash auto-recovery, remote management, the kiosk launcher fallback, or
firmware updates, respectively - they're vendor services this app or the kiosk setup may still
depend on, unlike the demo apps and dead weight `debloat-tablet.ps1` disables by default.

## Known device quirks (if you're extending any of this)

- adbd on this device only reliably serves **one TCP client at a time** - a PC's `adb connect`
  and the app's own loopback connection (`127.0.0.1:5555`) compete for the same slot. Not an
  issue in normal unattended operation, only while a PC is also attached.
- adbd also needs a brief pause between one connection closing and the next opening, even
  back-to-back from the same source - `RootHelper`'s retry loop exists because of this.
  `LocalAdbClient`'s socket timeouts are deliberately short (a few seconds, not adb's usual much
  longer default) so a stalled attempt fails fast enough for that retry loop to actually help,
  rather than stalling for most of a minute on one stuck attempt.
- adbd's `sync:` service (file push) fails specifically over loopback on this device (works fine
  over LAN), and its `shell:` service allocates a pty that corrupts raw binary stdin - neither is
  usable for pushing the exploit binaries from inside the app. That's why `RootHelper.selfRoot`
  stages them via the app's own external files directory (plain file I/O) instead of over adb.
- `exec:` isn't supported by this adbd at all (immediate connection close).
