# XENO KERNELSU MANAGER — ULTIMATE EDITION

Premium black / neon-blue Android root-management companion for KernelSU
devices, by **XENO Technology**. Package `com.xeno.kernelsu.manager`, v1.0.

## Real functionality (nothing faked)

- **Root status dashboard** — KernelSU detected from `/data/adb/ksu` and the
  `ksud` binary; root tested with a real `su -c id`; kernel release from
  `/proc/version` / `uname -r`; SELinux from `getenforce`; device, Android
  version and CPU architecture from the system.
- **Superuser** — grant entries read (best effort) from the binary allowlist
  `/data/adb/ksu/.allowlist` through a root shell. Changing grants has no
  documented ksud CLI (the official Manager uses a kernel interface), so the
  app says so and can open the official KernelSU Manager instead of faking it.
- **Modules** — listed from `/data/adb/modules/*/module.prop` via root shell;
  enable / disable / remove / restore and ZIP install use the documented
  ksud CLI (`ksud module install|enable|disable|uninstall|restore`).
  Install always asks first, with a trust warning, and shows the full log.
- **Kernel info** — release, architecture, SELinux, compatibility notes.
- **Installation center** — official docs link, boot-image patching explained,
  recovery / safe-mode guidance. This app never patches or flashes boot
  images, silently or otherwise.
- **Settings / About** — notification and install-warning preferences.

## Honest limits

- This app cannot root an unsupported device.
- On temporary / jailbreak-mode (LKM) KernelSU, root disappears after reboot
  until loaded again — expected behaviour.
- Superuser allow/deny and boot patching remain with the official KernelSU
  Manager (https://github.com/tiann/KernelSU).

## Build

GitHub Actions builds a debug APK on every push to `main`
(`.github/workflows/android.yml`): JDK 17, Android SDK 34, Gradle 8.7,
Kotlin 2.0.20, AGP 8.5.2. minSdk 26, targetSdk 34.
