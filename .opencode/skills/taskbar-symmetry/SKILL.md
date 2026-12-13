---
name: taskbar-symmetry
description: Diagnose and fix AOSP Launcher3 tablet taskbar problems (icons clipped off-screen, the strip off-center, dock not fitting single-panel portrait) with Xposed/LSPosed hooks such as this Duo Taskbar All Icons module. Use when changing taskbar icon size/spacing, `TaskbarView` layout hooks, `TaskbarContainer`/`getSpaceNeeded`, or when a taskbar looks visibly shifted inside its background pill.
---

# Taskbar Symmetry and Dynamic Icon Sizing

How to make Launcher3's taskbar always fit the screen and stay centered — learned fixing the Surface Duo single-panel portrait clipping bug. The taskbar is a `FrameLayout` full of icon containers. Centering is a width-arithmetic problem, not a visual nudge: fix the width the view *thinks* it has and everything else falls into place.

## When to use this skill

- Taskbar icons are clipped at the left/right screen edges on narrow widths (folded phone, portrait).
- The taskbar content or background pill looks shifted (usually right) inside the pill.
- You need the dock to shrink icon size dynamically with item count.
- You are touching `TaskbarView`, `TaskbarContainer`, `getSpaceNeeded`, `getIconLayoutWidth`, `onLayout`, or pinning/recents containers.

## Ground truth: read the running build, not guesses

1. **Confirm the runtime code path.** Launcher3 has two taskbar layouts. Older builds lay icons directly in `TaskbarView`; newer builds put them in `TaskbarContainer`s behind a flag.
   ```bash
   adb shell device_config list launcher | grep -i taskbar
   adb shell device_config get launcher com.android.launcher3.enable_taskbar_icon_container
   adb shell settings get secure navigation_mode   # 2 = gesture (start-align off)
   ```
   `enable_taskbar_icon_container=true` means the container path is live; the flat-icon margin logic does nothing useful there.
2. **Read the exact AOSP sources** (adjust the tree root):
   - `packages/apps/Launcher3/quickstep/src/com/android/launcher3/taskbar/TaskbarView.java`
     - `calculateMaxNumIcons()` (budget), `onLayout()` (positioning math), `getIconLayoutWidth()` (the width estimate used for centering), `getNumberOfVisibleIcons()`, fields `mIconTouchSize`, `mItemMarginLeftRight`, `mAllAppsButtonTranslationOffset`, `mIconLayoutBounds`.
   - `quickstep/src/com/android/launcher3/taskbar/customization/TaskbarContainer.kt` (interface: `spaceNeeded`, `isGroupIconContainer`).
   - `TaskbarPinnedAppIconContainer.kt`, `TaskbarRecentsAppsIconContainer.kt`, `TaskbarHandoffSuggestionContainer.kt` in `customization/containers/` — the scalable groups.
   - `TaskbarAllAppsButtonContainer.kt`, `TaskbarDividerContainer.kt`, `remoteapps/TaskbarRemoteAppsButtonContainer.kt`.
   - `TaskbarViewController.java` — **`updateTaskbarIconsScale()` calls `setScaleX/Y` on individual icon children**; never put your scale there.
   - `TaskbarLayoutTransitionFactory.kt` — appearing/disappearing children animate their own scale.
3. **Ballpark the numbers** before coding. On the Duo at density 320 (2x): icon touch = 52dp = 104px, item margin = 12dp = 24px, All Apps slot = 57dp = 114px, `mAllAppsButtonTranslationOffset` = 8dp = 16px.
4. **Measure what is actually on screen.** Screenshot and analyze pixels; don't eyeball.
   ```bash
   adb exec-out screencap -p > /tmp/opencode/taskbar.png
   ```
   ```python
   from PIL import Image
   import numpy as np
   im = np.asarray(Image.open('/tmp/opencode/taskbar.png').convert('RGB')).astype(int)
   g  = np.asarray(Image.open('/tmp/opencode/taskbar.png').convert('L')).astype(int)
   # background pill commonly a flat color; find its widest span in the taskbar band
   pill = (np.abs(im[:,:,0]-19)<=2)&(np.abs(im[:,:,1]-19)<=2)&(np.abs(im[:,:,2]-24)<=2)
   for y in range(pill.shape[0]-200, pill.shape[0]):
       xs = np.where(pill[y])[0]
       if len(xs) > 10:
           print(y, xs.min(), xs.max(), 'center', (xs.min()+xs.max())/2)
   # glyph columns -> icon centers
   band = g[-220:]
   col = (band > 90).sum(axis=0)
   cols = [x for x in range(band.shape[1]) if col[x] >= 2]
   runs = []
   for x in cols:
       if runs and x-runs[-1][-1] <= 9: runs[-1].append(x)
       else: runs.append([x])
   for r in runs:
       xs = np.arange(r[0], r[-1]+1); w = col[r[0]:r[-1]+1]
       print('glyph center', (xs*w).sum()/w.sum(), 'span', r[0], r[-1])
   ```
   Notes: the pill is drawn *inset* from `mIconLayoutBounds` (rounded corner padding), so compare centers, not absolute edges. The All Apps glyph is narrower than its 114px slot and is translated by the stock offset — left visual whitespace is larger by design; center the **bounds/slots**, not the glyph extents.
5. **When in doubt, instrument for one build.** Add a temporary `afterHookedMethod` on `TaskbarView.onLayout` logging:
   `taskbar width/height`, `getTransientTaskbarIconLayoutBounds()`, and every child's `class[Left,Right|Top,Bottom|sx=scale]`. Rebuild, reproduce, read `logcat -s VectorLegacyBridge`. **Remove the instrumentation before shipping.** This is what exposed the phantom-margin bug below.

## The layout contract you must mirror exactly

`TaskbarView.onLayout` walks children **from last to first**, starting at `iconEnd = (left + right + spaceNeeded) / 2`, and subtracts each child's consumed width:

| Child | Width consumed |
|---|---|
| QSB | `qsbWidth + m` (container path usually has none) |
| All Apps / Remote Apps | `spaceNeeded + 2*m` |
| Divider (`TaskbarDividerContainer`) | `spaceNeeded - 2*m` |
| Group container with `getShownItemCount() > 0` | `spaceNeeded + 2*m` |
| **Group container with 0 items** | **0** — stock lays it out at zero width with no margins |
| Plain icon / other view | `mIconTouchSize + 2*m` |

Then `mIconLayoutBounds.left = iconEnd`, and for LTR `left += mAllAppsButtonTranslationOffset`; the background pill is derived from this rect. `getIconLayoutWidth()` (stock) is a flat per-icon estimate that does **not** match container layouts and is used only for centering — replace it with the exact width above.

## Implementation playbook (known-good shape)

1. **Scale containers, not icons.** `TaskbarViewController.updateTaskbarIconsScale()` owns icon child scale; container-level `setScaleX/Y` multiplies cleanly and survives pinning animations.
2. **Hook `getSpaceNeeded()`** on the *scalable* classes only: pinned, recents, handoff, divider. In the after-hook read a per-container `WeakHashMap<Object, Float>` and return `round(raw * scale)`. Recomputed getters mean no drift.
3. **Hook `getIconLayoutWidth()`** on `TaskbarView`; return the exact content width stored per TaskbarView in a `WeakHashMap` (computed in step 4). This gives precise centering and a background pill that matches the scaled content.
4. **In `onLayout` before-hook**:
   - `available = width - 2 * EDGE_PADDING_DP * density` (12dp is a good comfortable value).
   - Determine the container path: `getGroupIconContainers()` via `XposedHelpers.callMethod`; empty/null ⇒ fall back to the legacy margin-tightening code.
   - For each non-GONE child, **remove its scale entry first**, then `getSpaceNeeded()` to read the raw slot; classify by class-name suffix / membership in the group-container list.
   - Skip zero-width group containers entirely (see the table above).
   - Solve: `scale = (available + allAppsOffset - fixedWidth) / scalableWidth`, clamp `[MIN_ICON_SCALE, 1]`. **Do not enlarge** (`>1 ⇒ 1`).
   - Store `contentWidth = round(fixedWidth + scalableWidth*scale - allAppsOffset)` for `getIconLayoutWidth`.
   - Apply scale with pivots:
     - group containers: `pivotX = 0` (LinearLayout lays children from x=0 in **both** LTR and RTL; only order reverses), `pivotY = iconTouchSize/2`.
     - dividers: `pivotX = slotWidth/2` (their drawable is centered on the already-shrunk bounds), `pivotY = iconTouchSize/2`.
     - `slotWidth = round(rawSpace * scale)`.
   - Keep All Apps / Remote Apps **unscaled** (fixed `spaceNeeded + 2m` in the budget). Scaling them shrinks their view-sized background by `s²` while the icon shrinks by `s` — the circle disappears behind the glyph.
5. **Never** mutate `mIconTouchSize`/`mItemMarginLeftRight` in the container path, and never call `requestLayout`/`invalidate` loops from `onLayout`. Set scale/pivot only; `setScaleX` is a no-op when unchanged.
6. Keep the old flat-icon margin code as the fallback when `getGroupIconContainers()` is empty (flag off / older builds).
7. Log scale changes only (compare the stored content width) — never per frame.
8. Use **per-view** weak maps, not one static scale: Launcher3 can have a `TaskbarView` per display.

### The bug that made it look off-center

The exact-width formula added `2*m` for every group container, including **empty** handoff/recents containers. Stock gives an empty group container zero width and no margins, so the estimate was 48px too wide per empty container; centering used the inflated width and pushed the entire strip ~24px to the right. Symptom after the first fix: child bounds `Rect(409..941)` on a 1350px view, pill center ~693 instead of 675. After adding the `rawSpace == 0 && isGroup ⇒ skip` branch, bounds became `Rect(24..1326)` — exactly symmetric with 12dp per side. If the taskbar is off-center, **diff your per-child margin math against the table above**, especially empty containers.

## Pitfalls checklist

- **Scale on children is overwritten** by `updateTaskbarIconsScale` during transitions → scale containers.
- **All Apps / Remote double-scale** → exclude from scaling; keep fixed width in the budget.
- **Divider margin sign is inverted** (`space - 2m`, not `+`); it can make widening look useful but it shrinks the strip.
- **RTL**: LinearLayout horizontal lays children from x=0 and only reverses order, so group `pivotX=0` is correct for both directions. Duo builds are LTR anyway.
- **Measure before layout**: container `getSpaceNeeded` may run with the previous frame's scale during measure; measured width comes from children (raw), so harmless. Do the scale computation in the `onLayout` before-hook, not in measure.
- **LayoutTransition**: a container animated as *appearing* gets its own scale forced 0→1; the next layout restores yours. Containers are normally added before transitions enable.
- **`getIconLayoutWidth` staleness**: it may be consulted between icon updates and layout; a one-frame stale value is acceptable — don't try to force layout from the hook.
- **Final fields**: `mIconTouchSize`, `mItemMarginLeftRight`, `mAllAppsButtonTranslationOffset` are `final`; reading via `XposedHelpers.getIntField` is fine, writing them in the container path is not needed (legacy path only writes the margin).
- **Hard floor**: clamp minimum scale (0.25 is safe) so a runaway item count can't produce invisible icons; with the existing `calculateMaxNumIcons ≥ 24` hook real counts stay well above the floor's limit.

## Verification protocol

```bash
cd <repo>
./build.sh
DUO=$(adb devices -l | awk '/model:Surface_Duo/{print $1}')
adb -s "$DUO" install -r taskbar-all-icons.apk
adb -s "$DUO" shell su -c '/data/adb/lspd/cli modules enable dev.duo.taskbarallicons'
adb -s "$DUO" shell su -c '/data/adb/lspd/cli scope add dev.duo.taskbarallicons com.android.launcher3/0'
adb -s "$DUO" logcat -c
adb -s "$DUO" shell am force-stop com.android.launcher3
# show the taskbar (home / app drawer / recents), then:
adb -s "$DUO" logcat -d | grep -E "TaskbarAllIcons|AndroidRuntime|FATAL" | tail -20
adb -s "$DUO" exec-out screencap -p > /tmp/opencode/taskbar-after.png
```

Pass criteria:

- `Built and signed`; install `Success`.
- Log: `hooking ... TaskbarView`, `all hooks installed successfully`, then `icon scale=<1` with `contentWidth == availableWidth` (±2) when the dock is too wide; `scale=1.0` on landscape/dual-panel.
- Instrumented bounds (if you added them) are symmetric: `left ≈ width - right` and equal side padding.
- Screenshot: first and last icons fully inside the pill with equal comfortable gaps; no clipped circle at either edge.
- `AndroidRuntime`/`FATAL EXCEPTION` grep is empty.
- Unfold/rotate: stock-sized icons (scale 1) remain, proving no regression when there is room.

Gotchas while verifying:

- **Install can fail with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`** if a previous APK was signed by a different debug keystore. `adb uninstall dev.duo.taskbarallicons`, install, then re-enable the module and re-add the `com.android.launcher3` scope (reinstalling loses nothing else).
- The taskbar auto-hides after a few seconds; capture immediately after waking/flinging it up, or open the app drawer where it stays visible.
- If you disabled auto-rotate (`settings put system accelerometer_rotation 0; user_rotation 0`) to force a portrait check, restore `accelerometer_rotation 1` afterwards.
- Screenshot sizes flip between `1350x1800` and `1800x1350` depending on the app's requested orientation; use `wm size` + the screenshot to know the logical width the taskbar sees (window `dumpsys window windows | grep -A6 "Window{.*Taskbar}"`).

## Quick reference: Duo single-panel (1350×1800, density 2.0)

- Available width with 12dp edges: `1350 - 2*24 = 1302px`.
- Stock transient touch/margin: 104px + 24px; All Apps 114px; offset 16px.
- A 7-icon dock plus All Apps and one divider is already ~1418px wide → stock clips; the scaled result was `scale≈0.887`, `contentWidth=1302`, bounds `Rect(24..1326)`.
- Expected log on success: `icon scale=0.8867624 contentWidth=1302 availableWidth=1302`.
