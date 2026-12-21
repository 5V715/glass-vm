# Glass VM

A Linux desktop in a virtual machine on your Android phone, shown full-screen on an external display:
a monitor, a TV, a projector or display glasses, connected over USB-C. The phone is the touchpad,
mouse and keyboard, and Bluetooth keyboards, mice and controllers work too.

- **Linux:** Debian 13 (ARM64) with labwc, Chromium, Firefox, a terminal, a file manager and an app store
  (GNOME Software with Debian's packages and Flathub).
- **Picture:** direct. The VM writes raw pixels into memory it shares with the app, which puts them on
  the display. No VNC, no video encoding, no network.
- **Graphics:** on the phone's GPU (gfxstream or VirGL) where the phone allows it. The app shows which
  renderer is really in use. Chromium draws on the GPU; Firefox draws in software.
- **Sound:** what Linux plays comes out of the external display by default, or any output you pick.
  Programs in Linux can use the microphone of the display, the phone, or a headset; the phone only
  records while a program listens.
- **Phone folder:** a folder you pick on the phone is `~/Android` in Linux.
- **Clipboard:** text copied on either side can be pasted on the other.
- **Screenshots:** 📷 in the bar, the menu or the Print key. They go to `Screenshots/` in the phone folder.
- **No root.** It needs a few ADB commands once.

> **Status:** used on a Pixel 9a with Android 17 and display glasses. CI boots every Linux image in
> QEMU and checks the display, input, sound, microphone, phone folder, clipboard and controllers.

## Requirements

Android 16 or newer on an ARM64 phone that supports the Android Virtualization Framework with
non-protected VMs (for example Pixels), a USB-C port with DisplayPort output (or a USB-C to HDMI
adapter), and about 5 GB of free storage. Linux can grow to 16 GB.

## Install

1. Download `glass-vm-apk` from the latest *App* run and `glass-vm-guest` from the latest *Guest image*
   run under **Actions**. Unpack each download once, which gives `app-debug.apk` and
   `glass-vm-guest.zip`. Keep that second file zipped. Use an app and an image from the same commit:
   the app tells you when the image is too old.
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
4. Copy `glass-vm-guest.zip` to the phone, open Glass VM, import the file, connect the display and
   tap **Start**. On the first start Android asks for notifications and the microphone.

## Input

| | |
| --- | --- |
| Touchpad | tap = left click, long press or two-finger tap = right click, tap then drag = drag |
| Scrolling | two fingers, or the strip on the right |
| Mouse | connect it, tap **Capture mouse**; Right Ctrl releases it |
| Physical keyboard | works directly while the app is open |
| Controllers | up to four, Bluetooth or USB; Linux sees Xbox 360 pads |
| On screen | soft keyboard, special keys, and Ctrl/Alt/Shift/Super that apply to the next key |

In Linux: right-click the desktop for the menu, Super+Space for all apps, Super+Enter for a terminal.
The user is `glass`, with `sudo` and no password.

## Settings

- **Graphics:** *Automatic* tries the GPU modes in turn and remembers which ones fail on this phone,
  until the next Android update. `glassvm-gpu-test now` in the Linux terminal checks the GPU mode
  and lets the browsers test again which way of drawing works.
- **Sound output** and **Microphone:** *External display* (the default) uses the display's speakers or
  microphone when it has them and Android's choice otherwise. You can also pick *Android's choice*, a
  specific device such as Bluetooth headphones, or turn the microphone off.
- **Shared folder**, memory, keyboard layout, touchpad and mouse speed.

## If it doesn't work

Open **Log** and tap **Copy log**. It has the phone model, the Linux boot log, the sound devices and
the VM monitor's errors. The first start can take a few minutes while *Automatic* tries the GPU modes.

## Limits

No x86 programs, one VM, no controller rumble, clipboard for text only. Flathub apps bring their own
graphics drivers and probably draw in software. Linux has no hardware video decoding, so streaming
and video use the CPU. The app relies on Android internals, so a system update can break it.
Importing a new image deletes everything stored in Linux; the phone folder is not affected.

## Development

- `app/`: the Android app. `./gradlew testDebugUnitTest lintDebug assembleDebug`
- `guest/`: the Linux image. `sudo guest/build.sh`, then `python3 guest/boot_test.py` (ARM64 host)
- [Design](docs/superpowers/specs/2026-12-16-glass-vm-design.md)

The shared-memory display is based on the research and protocol design of
[scion-avf](https://github.com/dylanneve1/scion-avf) (MIT-0).
