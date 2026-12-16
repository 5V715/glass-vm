# Glass VM Milestone 1 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task.

**Goal:** an installable app plus guest image that boots Linux in AVF, shows it on external glasses, and takes phone input.

**Architecture:** see the spec. The app reaches AVF by reflection; the guest agent owns video and input.

**Tech Stack:** Kotlin 2.1, Compose, AGP 8.10, Android 16+ (minSdk 36); Debian 13, labwc, wf-recorder, Python 3.

**Spec:** `docs/superpowers/specs/2026-12-16-glass-vm-design.md`

## Global Constraints

- No root, no privileged APIs. Package `dev.silas.glassvm`.
- Ports: control 7000, video 7001. Message limit 8 MiB.
- The active renderer is always visible; never claim acceleration without the guest's report.

## Review Focus

1. Control link drops while a key is held: the guest must release it (agent test).
2. Glasses unplugged and replugged: a new video connection replaces the old one (agent test).
3. VirGL kills crosvm at start: one software retry, no loop (`FallbackTest`).
4. Importing a wrong or truncated zip: the existing image stays intact (`GuestImageTest`).
5. Slow finger movement: fractions accumulate instead of rounding to zero (`InputTest`).

## Tasks

- [ ] **1. Guest agent** `guest/agent/glassvm_agent.py`, test `guest/agent/test_agent.py`.
  `read_msg/write_msg`, `FlvDemuxer.feed(bytes) -> [(type, payload)]`, `classify_renderer(str) -> bool`,
  `ControlSession`, `VideoServer`. Verify: `python3 -m unittest` including a real x264 stream.
- [ ] **2. Guest image** `guest/build.sh`, `guest/overlay/`, `guest/boot_test.py`, `.github/workflows/guest.yml`.
  Verify: QEMU boot answers HELLO, streams a decodable frame, and a click changes the picture.
- [ ] **3. App core** `avf/`, `vm/`, `link/`, `input/` with unit tests for protocol, fallback, import and input.
- [ ] **4. App UI** `display/`, `ui/`, `MainActivity`, `VmService`, `.github/workflows/app.yml`.
  Verify: CI runs unit tests, lint and builds the APK.
- [ ] **5. Review** by one fresh reviewer over the whole branch, then fix findings.
