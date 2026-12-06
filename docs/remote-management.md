# Remote management

The tracker phones hang near the ceiling, always on power. Everything after mounting goes over
Wi-Fi.

## Setup (once per phone, over USB)

```
./gradlew :app:assembleRelease
ANDROID_SERIAL=<serial> NAME=tracker1 WIFI="SSID=password-file ..." ADB=~/Android/Sdk/platform-tools/adb tools/setup-phone.sh
```

Needs the TrebleDroid `userdebug` GSI (`adb root` works without a toggle). The script:

- turns on adb over Wi-Fi, port 5555 (`persist.adb.tcp.port`, survives reboots),
- installs the tracker and makes it the home app: it starts on boot, and Android brings it back if
  it dies,
- keeps the screen on while powered, turns off the lock screen and battery optimisation for the
  tracker.
- turns off all sounds and vibration (system sounds, charging sound, volumes).
- names the phone (`NAME`: DHCP hostname, HUD, reports) and adds the Wi-Fi networks from `WIFI`
  with the phone's own MAC. The networks must be WPA2 only: with WPA3 the phones receive no
  broadcasts, so nobody can reach them (ARP) until they send something themselves.
- installs the release build and compiles it ahead of time.

## Day to day

```
adb connect <ip>:5555               # IP is on the HUD ("phone" line); reserve it in DHCP
adb -s <ip>:5555 reboot
adb -s <ip>:5555 shell am force-stop com.tfcleipzig.tracker   # home app, comes back
adb -s <ip>:5555 install -r app/build/outputs/apk/release/app-release.apk
adb -s <ip>:5555 shell cmd package compile -m speed -f com.tfcleipzig.tracker
adb -s <ip>:5555 shell am start -n com.tfcleipzig.tracker/.MainActivity --ef zoom 2.3
```

## Hold (away from the table)

At home or on the bench the phone doesn't see its counters. To keep it from recalibrating or
tracking exposure on whatever it sees, turn on **hold**:

- debug page: tap **hold** (red, "held: tap to release")
- over adb: `adb shell am start -n com.tfcleipzig.tracker/.MainActivity --ez hold true`

Hold is saved and survives restarts. It blocks calibration, the lost-counters recalibration and
exposure tracking, and it uses the saved settings. Turn it off again at the table
(`--ez hold false`). After `adb install -r`, start the app with the extra right away, or the old
setting applies.

## Reachable over Wi-Fi

The WP5's Wi-Fi in power save drops broadcast ARP requests: other hosts get "No route to host"
until the phone sends something itself. The app holds a low-latency Wi-Fi lock (`WifiAwake`), so
Android turns power save off while the tracker is in front and the screen is on, which is always
the case on power. On battery `PowerIdle` turns the screen off after a while, power save comes back
and saves battery; the phone may then only be reachable after it has sent something.

```
adb shell iw dev wlan0 get power_save    # "off" on power
```

## Power cuts

On battery the tracker idles instead of running the camera flat (`PowerIdle`): after 60 s
without power the screen may turn off (timeout 15 s), which closes the camera; Wi-Fi stays up.
When power comes back the screen turns on and the tracker carries on with its saved
calibration. So the phone only switches off if power is gone for longer than the idle battery
lasts. Needs `WRITE_SETTINGS` (`setup-phone.sh` grants it; the HUD's `power` line says if it's
missing). Try it without pulling the plug:

```
adb shell dumpsys battery unplug     # power gone
adb shell dumpsys battery reset      # back
```

## Booting when power comes back

Plugged in while off, the bootloader starts charger mode, and without help the phone stays there
until someone holds the power button. The tracker boot image does it in the kernel: MediaTek's
charger driver restarts the phone from charger mode once USB power is there, the battery is at
3.7 V or more and at 5 % or more (two checks in a row, at least 20 s after start). A restart from charger mode boots
Android normally: the bootloader only chooses charger mode when power arrives at a phone that is
off.

- **Switch:** kernel command line `mtk_charger.kpoc_autoboot_mv=3700 mtk_charger.kpoc_autoboot_soc=5`,
  set when the boot image is built (`KPOC_AUTOBOOT_MV=3700 KPOC_AUTOBOOT_SOC=5` in the WP5 port's
  build script). 0 or missing: off, the phone
  waits in charger mode as usual.
- **Nothing on `/system`:** it survives GSI updates and wipes, and the GSI stays as TrebleDroid
  ships it (apart from the TEE fix in docs/flashing.md).
- **Why also 5 %:** while charging the battery voltage reads far above its resting value (4 A
  into an empty battery: 4.0 V after 30 s), so 3.7 V alone started a drained phone at 2 %. A phone
  that comes back on power should start right away, but never with an almost empty battery. Until
  15 % the app keeps the camera off (`BatteryGate`) so the phone charges first; on a wall charger
  that takes minutes. (Until 2026-12-03 the gate was 20 %, the old shutdown limit.)
- **Why 3.7 V:** with a nearly empty battery the bootloader refuses a normal boot (at about
  3.45 V and below it switches the phone off instead). Restarting right away would leave a
  drained phone off for good; waiting in charger mode until 3.7 V lets it charge first.
- **Seen on 2026-11-25:** `reboot -p` while plugged in → charger mode → restart after 22–35 s →
  Android with the tracker in about 2 minutes, Wi-Fi back. The kernel log says
  `wp5: KPOC autoboot: vbus=… vbat=… >= 3700 mV, rebooting to Android`. With a threshold the
  battery can't reach, the phone stays in charger mode and the power button still starts it.
- **Seen on 2026-11-26 (fully drained):** a tracker that ran flat and was off, put on a PD wall
  charger: charger mode, restart at vbat 4021 mV after 34 s, Android about 2 minutes after
  plugging in, camera held off by `BatteryGate` (2 %) while it charges. That was with the voltage gate only;
  since then it waits for 20 % (tested on 2026-11-26: a 99 % gate kept the phone in charger mode,
  20 % at 78 % restarted it with `soc=78 >= 20 %` in the log).

## Battery limits (70–80 %)

The tracker boot image keeps the battery between 70 and 80 %, also in the kernel, so power can
simply be cut. A phone whose power is cut runs on until it drops below 70 % and then switches
off, so it doesn't sit there for days until the battery is empty; when power comes back it starts
again (see above):

- **Charge limit:** charging stops at 80 % and starts again at 75 %. In between the phone runs
  from USB and the battery current is 0. Android shows "not charging" (status 4) while plugged
  in; the app still sees power (`EXTRA_PLUGGED`), so `PowerIdle` doesn't kick in. Kernel log:
  `wp5: charge limit: soc=80 >= 80 %, charging stopped` / `... charging again`.
- **Shutdown on battery:** on battery below 70 % the kernel reports the battery as empty
  (capacity 0, level critical) and Android shuts down cleanly ("Shutting down" on screen). Only
  without power and not in the first 2 minutes after boot; on a weak charger the battery can sink
  below 70 % without a shutdown. Kernel log: `wp5: on battery at 69 % < 70 %: reporting empty`.
  When power comes back the phone restarts by itself (see above). Until 2026-12-03 the limit was
  20 %: on battery the phones took more than a day to get there.
- **Using a phone on battery:** below 70 % a phone switched on without power turns itself off again
  after 2 minutes. To set one up away from power, plug it in or raise the limit until the next boot
  (as root): `echo 0 > /sys/module/mt6357_battery/parameters/shutdown_soc`.
- **Switches:** kernel command line `mtk_charger.charge_stop_soc=80` and
  `mt6357_battery.shutdown_soc=70` (`CHARGE_STOP_SOC=80 SHUTDOWN_SOC=70` in the build script);
  0 or missing: off. Both can be changed until the next boot as root:
  `echo 70 > /sys/module/mtk_charger/parameters/charge_stop_soc`.
- **Seen on 2026-11-25:** limit set to 65 % at 69 % → charging stopped, current 0; back to 80 % →
  charging again. Unplugged at 16 % → shutdown within 2 s; plugged in → Android again after
  about 2 minutes.

### Chargers

At least 5 V / 2 A (10 W) per phone, 5 V / 3 A (15 W) charges at full speed. The phone only takes
more than 0.5 A from a charger it recognises as a wall charger:

```
adb shell cat /sys/class/power_supply/mt6370_pmu_charger/usb_type   # wants [DCP]
```

| detected as | input limit | battery current |
|---|---|---|
| PC port (`SDP`) | 0.5 A | 0.5 A |
| charging port (`CDP`) | 1.5 A | 1.5 A |
| wall charger (`DCP`) | 3.2 A | 2.05 A |

On a PC port a running tracker (screen, camera, Wi-Fi: around 1–1.5 A) drains the battery even
though it is plugged in. A USB-C PD charger is faster: the phone negotiates MediaTek Pump Express 4.0
over PD (6–7 V); seen 2026-11-26 on a PD wall charger: 2.5 A input at 6.2 V, about 4.2 A into the
battery (kernel log `mtk_pe40_pd_request`, `pd:4`).

After a boot on a nearly empty battery the app holds tracking back (`BatteryGate`): the camera
stays off below 15 % and the phone only charges. Try it with
`adb shell dumpsys battery set level 5` (and `reset`).

What didn't work, so nobody tries it again:

- **An init rule in `/system`** (`on charger` → `setprop sys.powerctl reboot`, used until
  2026-11-24): it needs `adb remount` or an offline patch of the GSI, and on kernel 6.12 the
  remount overlay doesn't survive a reboot. It also restarted at any battery level.
- **A rule in `/vendor`** (TrebleDroid's `charger.rc` imports
  `/vendor/etc/init/${ro.bootmode}/init.${ro.bootmode}.rc`, and `/vendor/etc/init/*.rc` is read in
  every mode). Commands from `/vendor` run as `vendor_init`, which SELinux allows neither
  `sys.powerctl` nor `sys.boot_from_charger_mode`, nor writing `/proc/sysrq-trigger`.
- **Continuing the boot inside charger mode** (`class_stop charger` + `trigger late-init`, what
  `sys.boot_from_charger_mode` does): Android hangs at the bootloader's charging picture; it took a
  10–15 s power press (cold reset) to get out.
- **Writing `/vendor` on the phone:** its ext4 image has wrong free-inode counts, so creating a file
  fails ("doubly allocated") and sets the filesystem's error flag; writes through the
  device-mapper device or to `super` from Android are silently dropped. Patch images offline and
  flash them instead.
- **fastboot over USB on macOS** times out on the default 256 MB chunks
  (`usb_read/usb_write failed e00002ed`); 8 or 16 MB chunks (`fastboot -S 8M`) work, sometimes on
  the second attempt in the same fastbootd session. Never cut fastboot's output with `head`: it
  dies on the broken pipe mid-flash.

## Open: adb key check

The GSI sets `ro.adb.secure=0` in `/system/build.prop`: anyone on the network can open a shell
(and `su`). Keep the phones on a network only we use. The fix is `ro.adb.secure=1` in
`build.prop` and `system_ext/etc/build.prop`, patched offline like the TEE fix (docs/flashing.md). The
setup run left the Linux machine's key in `/data/misc/adb/adb_keys`; add every machine's key
before switching it on, or adb is locked out (the phones hang out of reach).

Side effect of the 2026-11-16 attempt: `adb remount` disabled verity (vbmeta flag); harmless on an
unlocked phone, and needed for the patched images anyway.
