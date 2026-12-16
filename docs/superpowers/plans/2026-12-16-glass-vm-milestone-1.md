# Glass VM Milestone 1 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task.

**Goal:** an installable app plus guest image that boots Linux in AVF, shows it on external glasses, and takes phone input.

**Architecture:** see the spec. The app reaches AVF by reflection; the desktop reaches the app through shared memory; the guest agent injects input.

**Tech Stack:** Kotlin 2.1, Compose, AGP 8.10, Android 16+ (minSdk 36); Debian 13, labwc, a C screencopy client, Python 3.

**Spec:** `docs/superpowers/specs/2026-12-16-glass-vm-design.md`

## Global Constraints

- No root, no privileged APIs. Package `dev.silas.glassvm`.
- Control port 7000, message limit 8 MiB. No encoding and no remote-desktop protocol for the picture.
- The active renderer is always visible; never claim acceleration without the guest's report.

## Review Focus

1. Control link drops while a key is held: the guest must release it (agent test).
2. Glasses unplugged and replugged: a new presenter replaces the old one (agent test).
3. VirGL kills crosvm at start: one software retry, no loop (`FallbackTest`).
4. Importing a wrong or truncated zip: the existing image stays intact (`GuestImageTest`).
5. Slow finger movement: fractions accumulate instead of rounding to zero (`InputTest`).

## Tasks

- [ ] **1. Guest agent** `guest/agent/glassvm_agent.py`, test `guest/agent/test_agent.py`.
  `read_msg/write_msg`, `classify_renderer(str) -> bool`, `ControlSession`, `Display`.
  Verify: `python3 -m unittest`.
- [ ] **2. Guest image** `guest/present/`, `guest/build.sh`, `guest/overlay/`, `guest/boot_test.py`, `.github/workflows/guest.yml`.
  Verify: QEMU boot answers HELLO, writes frames to shared memory, and a click changes the picture.
- [ ] **3. App core** `avf/`, `vm/`, `link/`, `input/`, `cpp/framebuffer.c`, with unit tests for protocol, fallback, import and input.
- [ ] **4. App UI** `display/`, `ui/`, `MainActivity`, `VmService`, `.github/workflows/app.yml`.
  Verify: CI runs unit tests, lint and builds the APK.
- [ ] **5. Review** by one fresh reviewer over the whole branch, then fix findings.
