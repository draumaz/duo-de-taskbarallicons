# Duo DE Taskbar All Icons

An LSPosed / Vector Xposed module for AOSP `Launcher3` (`com.android.launcher3`) that ensures the transient tablet navigation dock always shows **all** pinned dock apps regardless of screen size or DPI.

## Why?

On devices like the Surface Duo running Android 17 with tablet layout enabled at lower DPI / smaller widths, AOSP `Launcher3`'s `TaskbarView.calculateMaxNumIcons()` reserves large side margins (e.g., `219.6dp` per side in landscape for the `6×5` grid). This causes `getIgnoreCountForTaskbarIcons()` to hide every pinned dock icon except one.

## What It Does

Hooks `com.android.launcher3.taskbar.TaskbarView`:
1. **`calculateMaxNumIcons()`** — ensures the max icon budget is at least `24` so pinned apps and recents never overflow due to narrow width or excessive side margins.
2. **`getIgnoreCountForTaskbarIcons(int, int, int)`** — always returns `0` so pinned dock apps are never dropped.
3. **`onLayout(boolean, int, int, int, int)`** — when the pinned/recents/handoff icon containers and dividers do not fit the current width (for example a single-panel portrait Duo), computes a uniform scale for those containers so the whole strip stays visible with `12dp` of padding from each screen edge and stays horizontally centred. When everything fits (dual-screen landscape) the stock icon size is used. On Launcher3 builds without `enable_taskbar_icon_container`, the previous horizontal-margin tightening is used instead.

## Building

Requires JDK 17+ and Android SDK tools (`aapt2`, `d8.jar`, `zipalign`, `apksigner.jar`, `android.jar`). Update the tool paths at the top of `build.sh` if your SDK is in a different location:

```bash
./build.sh
```

This produces a signed `taskbar-all-icons.apk`.

## Installing & Enabling

1. Install the APK:
   ```bash
   adb install -r taskbar-all-icons.apk
   ```
2. Enable **Duo Taskbar All Icons** (`dev.duo.taskbarallicons`) in LSPosed / Vector Manager and add **`com.android.launcher3`** to its scope (or via Vector CLI):
   ```bash
   adb shell su -c '/data/adb/lspd/cli modules enable dev.duo.taskbarallicons'
   adb shell su -c '/data/adb/lspd/cli scope add dev.duo.taskbarallicons com.android.launcher3/0'
   ```
3. Restart Launcher3 (no reboot required):
   ```bash
   adb shell am force-stop com.android.launcher3
   ```
