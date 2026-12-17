# Glass VM

A Linux desktop in a virtual machine on your Android phone, shown full-screen on display glasses.
The phone is the touchpad, mouse and keyboard.

- **Linux:** Debian 13 (ARM64) with labwc, Firefox, a terminal and a file manager.
- **Picture:** direct. The VM writes raw pixels into memory it shares with the app, which puts them on
  the glasses. No VNC, no video encoding, no network.
- **Sound:** what Linux plays comes out of the phone, headphones or glasses, like any other app.
- **Graphics:** rendered on the phone's GPU (VirGL or gfxstream) where the phone allows it. The app always shows
  which renderer is really in use.
- **No root.** It needs a few ADB commands once.

> **Status:** CI boots the Linux image in QEMU and checks display and input there, with software
> rendering. The app itself, the GPU path and the glasses have not been tested on a phone yet.

## Requirements

Android 16 or newer on an ARM64 phone that supports the Android Virtualization Framework with
non-protected VMs (for example Pixels), USB-C DisplayPort output, and about 5 GB of free storage.
Linux can grow to 16 GB.

## Install

1. Download `glass-vm-apk` from the latest *App* run and `glass-vm-guest` from the latest *Guest image*
   run under **Actions**. Unpack each download once, which gives `app-debug.apk` and
   `glass-vm-guest.zip`. Keep that second file zipped.
2. Install the app: `adb install app-debug.apk`
3. Allow it to run custom VMs:

   ```sh
   adb shell pm grant dev.silas.glassvm android.permission.MANAGE_VIRTUAL_MACHINE
   adb shell pm grant dev.silas.glassvm android.permission.USE_CUSTOM_VIRTUAL_MACHINE
   adb shell settings put global hidden_api_blacklist_exemptions Landroid/system/virtualmachine/VirtualMachineCustomImageConfig,Landroid/system/virtualmachine/VirtualMachineConfig,Landroid/system/virtualmachine/VirtualizationService,Landroid/system/virtualizationservice/
   adb shell am force-stop dev.silas.glassvm
   ```

   The third command lets **every** app on the phone use these internal virtualization interfaces.
   Apps still need the two permissions above to run a VM. Undo it with
   `adb shell settings delete global hidden_api_blacklist_exemptions`.
4. Copy `glass-vm-guest.zip` to the phone, open Glass VM, import the file and tap **Start**.

## Input

| | |
| --- | --- |
| Touchpad | tap = left click, long press or two-finger tap = right click, tap then drag = drag |
| Scrolling | two fingers, or the strip on the right |
| Mouse | connect it, tap **Capture mouse**; Right Ctrl releases it |
| Physical keyboard | works directly while the app is open |
| On screen | soft keyboard, special keys, and Ctrl/Alt/Shift/Super that apply to the next key |

In Linux: right-click the desktop for the menu, Super+Space for all apps, Super+Enter for a terminal.
The user is `glass`, with `sudo` and no password.

## If it doesn't work

Open **Log** and tap **Copy log**. It has the phone model, the Linux boot log and the VM monitor's errors.
On *Automatic*, the first start tries all GPU modes in turn, which can take a few minutes. The app
remembers which ones fail. **Settings** can make it try them again.

## Limits

No microphone, no gamepads, no x86 programs, one VM. The app relies on Android internals, so a system update
can break it. Importing a new image deletes everything stored in Linux.

## Development

- `app/`: the Android app. `./gradlew testDebugUnitTest lintDebug assembleDebug`
- `guest/`: the Linux image. `sudo guest/build.sh`, then `python3 guest/boot_test.py` (ARM64 host)
- [Design](docs/superpowers/specs/2026-12-16-glass-vm-design.md)

The shared-memory display is based on the research and protocol design of
[scion-avf](https://github.com/dylanneve1/scion-avf) (MIT-0).
