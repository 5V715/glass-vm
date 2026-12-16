# Glass VM design

**Intent:** plug display glasses into an Android phone and get a full Linux desktop on them. The
phone is the touchpad, keyboard and mouse hub. The glasses show the VM and nothing else.

## Goals (milestone 1)

- Boot a Debian 13 ARM64 VM with the Android Virtualization Framework (AVF). No root.
- Render the guest desktop on the phone's GPU, and always show which renderer is really active.
- Show it full-screen on an external display at that display's resolution.
- Phone input as in Glass OS: touchpad (tap = left click, long press = right click, scroll strip),
  captured physical mouse (Right Ctrl releases), physical keyboard, soft keyboard and key row.
- Guest files survive restarts. Unplugging the glasses keeps the VM running.

**Non-goals:** audio, gamepads, x86 apps, several VMs, Play Store, in-app image download.
**Anti-goal:** silently falling back to software rendering.

## Constraints found

- Custom VMs need `MANAGE_VIRTUAL_MACHINE` and `USE_CUSTOM_VIRTUAL_MACHINE` (grantable with
  `adb shell pm grant`) and a hidden-API exemption for the custom image classes.
- An ordinary app **cannot** hand the VM a `Surface`. `ICrosvmAndroidDisplayService` is only
  reachable through a privileged service, and SELinux denies the lookup to `untrusted_app`.
  koiTerminal and Viruasior both document this.
- `VirtualMachine.sendMouseEvent/sendKeyEvent` are hidden too. `connectVsock` is a system API and works.
- gfxstream reached Vulkan submit but never returned results on a Mali device in Viruasior's tests.
  U-AVF runs VirGL on a Mali Samsung tablet. Some crosvm builds exit at once when given VirGL.

## Approaches

| | Trade-off |
| --- | --- |
| **A. Guest renders on GPU, encodes H.264, phone decodes to a Surface (chosen)** | No root. Costs guest CPU for x264, and adds latency. |
| B. Direct Surface via a root helper | Lowest latency, needs root and is fragile across builds. |
| C. Fork Google's Terminal app | Display path still closed to a normal app; much unneeded code. |

Display is behind a small boundary (`VideoSession`), so B can be added for rooted phones later.

## Design

```
phone app                                   guest (Debian 13)
  Presentation > SurfaceView < MediaCodec <== vsock 7001 == wf-recorder/x264 < labwc (GLES, headless)
  touchpad / mouse / keys ==================> vsock 7000 ==> agent > uinput > libinput > labwc
```

- **Wire format:** `u8 type, u32 BE length, payload`.
  Phone to guest: 1 INPUT (n x `u16 type, u16 code, i32 value`), 2 TEXT (UTF-8), 3 SHUTDOWN,
  4 START (`u16 width, u16 height, u16 fps`). Guest to phone: 16 HELLO (JSON), 17 CONFIG (SPS/PPS),
  18 FRAME (`u8 key, u64 pts µs`, Annex B), 19 ERROR (UTF-8). Maximum length 8 MiB.
- **Graphics:** Auto tries VirGL; if the VM dies before the guest answers, it restarts once in
  software mode and says so. gfxstream is a manual, experimental choice.
- **Guest boot parameters:** `glassvm.gpu=virgl|gfxstream|software`, `glassvm.xkb=<layout>`.
- **Image:** `glass-vm-guest.zip` with `vmlinuz`, `initrd.img`, `rootfs.img`, built by CI and imported
  with the file picker. The repo is private, so the app cannot download it itself.
  `rootfs.img` is sparse and grows to 16 GiB on the phone.
- **Security:** the agent accepts only the host (CID 2) on vsock. The guest user `glass` has
  passwordless sudo: the VM is single-user and the boundary is the VM.

## What can't be verified without the phone

Whether VirGL starts in that phone's crosvm, frame rate, latency, battery use, and glasses output.
CI verifies the app build, unit tests, and the guest end to end in QEMU with software rendering.
