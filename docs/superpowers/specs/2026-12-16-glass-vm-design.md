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

- The picture is direct: no VNC, no remote desktop, no video encoding.

## Constraints found

- Custom VMs need `MANAGE_VIRTUAL_MACHINE` and `USE_CUSTOM_VIRTUAL_MACHINE` (grantable with
  `adb shell pm grant`) and a hidden-API exemption.
- An ordinary app **cannot** hand the VM a `Surface`. `ICrosvmAndroidDisplayService` is only reachable
  through a service that SELinux hides from apps and from `adb shell` (so Shizuku doesn't help), and
  scion-avf found a Pixel 10 build whose crosvm has no Android display backend at all.
- What does work without root: `VirtualMachineRawConfig.customMemoryBackingFiles`. crosvm maps an
  ashmem region of the app as a piece of guest RAM. scion-avf measured 120 fps at 1080x2424 and
  1.4 ms per frame for the app's copy on a Pixel 10.
- gfxstream reached Vulkan submit but never returned results on a Mali device in Viruasior's tests.
  U-AVF runs VirGL on a Mali Samsung tablet. Some crosvm builds exit at once when given VirGL.

## Approaches

| | Trade-off |
| --- | --- |
| **A. Shared memory (chosen)** | Raw pixels, no root. Three memory copies per changed area: GPU to guest RAM, guest RAM to shared memory, shared memory to the Surface. Depends on framework internals. |
| B. Surface handed to crosvm by a root helper | No copies, but needs root. |
| C. H.264 over vsock | Uses only system APIs, but adds encoding, latency and compression. Rejected: the display must be direct. |
| D. Fork Google's Terminal app | Its display path is closed to a normal app. |

## Design

```
guest: labwc (GLES on the phone's GPU, off screen) > screencopy > glassvm-present > shared memory
phone: shared memory > ANativeWindow (SurfaceView in a Presentation on the glasses)
phone: touchpad / mouse / keys > vsock 7000 > agent > uinput > libinput > labwc
```

- **Shared memory:** 72 MiB, 4 MiB below the top of guest RAM (crosvm keeps the device tree in the last
  2 MiB). The guest kernel gets `mem=` so that it leaves the region alone, plus `glassvm.fb=<address>` and
  `glassvm.fbsize=<bytes>`. Layout and flip protocol: `guest/present/scfb.h`.
- **Untrusted guest:** the app copies each header field once and checks it against the region size.
- **Hook:** the app wraps the framework's `IVirtualizationService` binder to add the region in `createVm`.
  If that fails, the VM does not start and the app says which step failed.
- **Control messages:** `u8 type, u32 BE length, payload`. Phone to guest: 1 INPUT (n x `u16 type,
  u16 code, i32 value`), 2 TEXT (UTF-8), 3 SHUTDOWN, 4 START (`u16 width, u16 height, u16 fps`), 5 STOP.
  Guest to phone: 16 HELLO (JSON), 17 ERROR (UTF-8). Maximum length 8 MiB.
- **Sound:** PulseAudio with one virtual speaker. The agent records it (48 kHz, 16-bit stereo) and sends
  18 AUDIO messages over vsock 7001. An empty one means silence. The app plays them with an AudioTrack.
  AVF's own sound device was not used: it needs a second crosvm process, and if that fails the VM
  does not start.
- **Shared folder:** the person picks a phone folder with Android's folder picker; the app keeps the
  permission. Linux shows it at `/home/glass/Android` through a FUSE file system (`glassvm_files.py`,
  root service, `allow_other`, files owned by glass). The app connects to vsock 7002 and answers
  19 FILE_REQUEST with 20 FILE_REPLY, one at a time: `u8 op, path, u64 offset, u32 size, path, data`
  (paths as `u16 length` + UTF-8) and `u8 errno` + result. Ops: stat, list, read, write, create, mkdir,
  delete, rename (replaces), truncate. Android keeps no permissions, so chmod/chown/utimens succeed
  silently. Without the app the folder is empty and changes fail with ENOTCONN. Chosen over virtiofs
  and 9p because AVF offers no file sharing for custom VMs, and over SMB/SFTP because those need
  network setup in the guest.
- **Clipboard:** text only, both ways over the control link: 6 CLIPBOARD (phone to guest) and
  21 GUEST_CLIPBOARD. The agent watches with `wl-paste --watch` and sets with `wl-copy`. Both sides
  remember the last text, so nothing goes back and forth. Android lets only the focused app read
  the clipboard and shows a message when it does, so the app reads it only when the clip's timestamp
  changed, and on focus. Limit 1 MiB.
- **Sound devices and microphone:** the settings pick the output and the microphone: automatic
  (the external display's, i.e. HDMI or USB audio, else Android's choice), Android's choice, a device
  (kept by type, name and address, falling back to automatic while it is away), or off for the
  microphone. Linux has a `microphone` source (remap of the `mic_in` null sink's monitor). The agent
  watches `pactl subscribe` and sends 22 MIC_ON / 23 MIC_OFF on the audio port when programs start or
  stop recording from it; only then the app records (AudioRecord, VOICE_COMMUNICATION for echo
  cancellation, 48 kHz mono) and sends 8 MIC with 20 ms pieces, which the agent plays into `mic_in`.
  The service runs with the microphone type when the permission is granted, so it also works with the
  app in the background.
- **Controllers:** up to four Bluetooth or USB controllers. The app takes Android's standard
  buttons and axes (so each controller's own layout is already sorted out) and sends 7 GAMEPAD:
  `u8 pad` + events like INPUT, with EV_KEY and EV_ABS. Linux gets one uinput pad per controller,
  made when it is first used, that looks like an Xbox 360 pad (045e:028e, xpad's codes and ranges),
  because games, SDL and browsers' Gamepad API know that one. Held buttons are released when the
  phone disconnects or the controller goes away. No rumble.
- **Screenshots:** `glassvm-screenshot` (menu, bar button, Apps, Print) saves into
  `~/Android/Screenshots` when the phone folder is connected, else `~/Pictures/Screenshots`.
- **Apps:** GNOME Software with Debian's packages (PackageKit) and Flathub; a polkit rule lets glass
  install without a password, like sudo already does. Flatpak apps bring their own Mesa, so they
  likely draw in software.
- **Graphics:** Auto goes through VirGL, four gfxstream modes and software until one works. A GPU mode
  counts only if Linux reports the GPU as its renderer and the VM survives. Failures are remembered per
  Android build and app version. Found on a Pixel 9a with Android 17 (December 2026):
  - No VirGL in its crosvm ("invalid rutabaga build parameters").
  - Without a GPU device Android starts a reduced crosvm that rejects `--net`.
  - gfxstream with Terminal's settings creates a Vulkan device on the Mali-G715. Then
    `ResourceUnmapBlob` fails, the next `ResourceMapBlob` gets EEXIST for the KVM slot, and crosvm
    aborts. The same is reported for a Pixel 8 (franticplant/koiTerminal#4). `fixed-blob-mapping=true`
    uses a single slot, so nothing can collide.
  - Then one GPU program worked and every later one hung. Cause, from Android's 6.1 kernel source: pKVM
    pins a page on first access, ignores unmaps and refuses to delete memory slots. A reused address
    still shows the guest the old page. The guest's `virtio_gpu` is therefore patched (`guest/kernel`)
    to give pages back with the `MEM_RELINQUISH` hypercall when GPU memory is freed.
  - With that, GPU programs start, but crosvm dies with SIGSEGV when one draws for the first time, the
    desktop as well as a test program without shared GPU buffers. A Vulkan layer
    (`guest/vulkan-layer`) records the calls: shaders and pipelines are fine, the crash comes with the
    first `vkQueueSubmit`. Likely cause, from gfxstream's source: the app had set
    `VulkanDisableCoherentMemoryAndEmulate`, which flushes all GPU memory on each submission. With
    external blobs the host never maps that memory, so the flush is invalid. The option is gone now.
    Flushes by programs end in the same invalid call on the host, so the layer does them in the guest.
    Confirmed on the phone: "GPU for apps" works since then, with 54 FPS in a first test.
  - Then windows flickered and showed old content. KVM forces the guest to use the CPU caches for all
    normal memory (`stage2_has_fwb` in Android's 6.1 kernel), but the Mali GPU reads and writes past
    them. So the guest has to clean the caches itself. `guest/vulkan-layer/memory.c` does that for
    OpenGL programs, and a patched Mesa driver (`guest/mesa`) for finished frames. Tests simulate such
    caches with `GLASSVM_VK_SHADOW=1`.
  - Then Firefox drew an empty page. The GPU lacks `VK_EXT_vertex_attribute_divisor`, and Mesa turns off all
    OpenGL instancing without it. `guest/vulkan-layer/divisor.c` offers the extension for a divisor of 1.
    The tests with lavapipe now have only the extensions and features that the phone has.
    Since then Firefox draws images but not colours, gradients or text (phone log of 18 December).
    The phone offers desktop OpenGL 3.2 only, without dual-source blending; the tests now do too.
    Without PBO uploads more appears, but gradients and letters are wrong. Suspected: drawing into
    textures with 128-bit pixels. Not the cause: the phone reads zeros from texel buffers with 128-bit
    integers, which Mesa uses to upload integer textures from a buffer. Hiding that ability broke
    Firefox entirely, and Firefox's own setting "no-pbo" avoids the path, so the layer leaves it.
    Gradients, letters and rounded corners are still wrong without that path, although direct uploads in
    small pieces work on the phone. Copies, swizzles and batching are ruled out too, and shader precision
    (Mesa computes mediump in 16 bits on every GPU, also in the working simulation). Next: Firefox's
    debug views of its textures and render targets, compared with software rendering.
    Result: the letter atlas arrives intact, but letters are drawn as solid blocks. Suspected now:
    content marked "don't care", which Mali discards and lavapipe keeps. `keep.c` (GLASSVM_VK_KEEP=1)
    turns that off for a test; the recording shows load/store ops and layout changes.
    Not the cause: Firefox stores everything, and keeping changed nothing. Next suspect: gfxstream reports
    work as done too early, so Mesa reuses upload memory the GPU still reads. GLASSVM_VK_SYNC=1 waits
    for the queue after each submission.
    Not the cause either. Chromium is offered as a second browser: it draws through ANGLE (desktop GL,
    GLES or Vulkan), and `glassvm-chromium --test` chooses its way like Firefox's, via `browsertest.py`.
  - Single allocations over 16 MB can fail. `udmabuf` needs a contiguous page list of more than 32 KB
    for them (`kmalloc_array`), and memory on a phone is fragmented. The layer tries up to 25 times.
  - "GPU for everything" still crashes when the desktop exports its first buffer.
  - "GPU for apps" is the cautious mode: the desktop is drawn by the CPU, apps render on the GPU and
    pass frames as shared memory.
- **Guest boot parameters:** also `glassvm.gpu=virgl|gfxstream|software`, `glassvm.xkb=<layout>`.
- **Image:** `glass-vm-guest.zip` with `vmlinuz`, `initrd.img`, `rootfs.img`, built by CI and imported
  with the file picker. The repo is private, so the app cannot download it itself.
  `rootfs.img` is sparse and grows to 16 GiB on the phone.
- **Security:** the agent accepts only the host (CID 2) on vsock. The guest user `glass` has
  passwordless sudo: the VM is single-user and the boundary is the VM.

## What can't be verified without the phone

Whether VirGL starts in that phone's crosvm, frame rate, latency, battery use, and glasses output.
CI verifies the app build, unit tests, and the guest end to end in QEMU with software rendering.
