package dev.duo.taskbarallicons;

import android.view.View;
import android.view.ViewGroup;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public final class TaskbarAllIconsHook implements IXposedHookLoadPackage {

    private static final String TAG = "TaskbarAllIcons";
    private static final String TARGET_PKG = "com.android.launcher3";
    private static final String TASKBAR_VIEW_CLASS = "com.android.launcher3.taskbar.TaskbarView";

    // High enough to accommodate All Apps + divider + all pinned dock apps + recents without overflow.
    private static final int MIN_MAX_NUM_ICONS = 24;
    // Preferred gap between the taskbar content and each screen edge, in dp.
    private static final int EDGE_PADDING_DP = 12;
    // Hard floor for the uniform icon scale. 0.25 keeps the content fitting up to ~30 icons on the
    // 675dp single-panel width; the max-icon hook caps the real count well below that.
    private static final float MIN_ICON_SCALE = 0.25f;

    // TaskbarContainer implementations that are safe to scale uniformly. The All Apps and Remote
    // Apps buttons are deliberately excluded: their tinted background is sized from the view
    // bounds, so scaling the view would scale the background twice (s^2) and it would disappear
    // behind the icon. They keep their stock slot width.
    private static final String[] SCALABLE_CONTAINER_CLASSES = {
            "com.android.launcher3.taskbar.customization.TaskbarDividerContainer",
            "com.android.launcher3.taskbar.customization.containers.TaskbarPinnedAppIconContainer",
            "com.android.launcher3.taskbar.customization.containers.TaskbarRecentsAppsIconContainer",
            "com.android.launcher3.taskbar.customization.containers.TaskbarHandoffSuggestionContainer",
    };
    private static final String DIVIDER_CLASS_SUFFIX = "TaskbarDividerContainer";

    private static final Map<Object, Integer> sOriginalItemMargins =
            Collections.synchronizedMap(new WeakHashMap<>());
    /** Uniform scale per TaskbarContainer view. */
    private static final Map<Object, Float> sContainerScales =
            Collections.synchronizedMap(new WeakHashMap<>());
    /** Exact scaled content width per TaskbarView, returned by getIconLayoutWidth(). */
    private static final Map<Object, Integer> sScaledContentWidths =
            Collections.synchronizedMap(new WeakHashMap<>());

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PKG.equals(lpparam.packageName)) {
            return;
        }

        XposedBridge.log(TAG + ": hooking " + TASKBAR_VIEW_CLASS + " in " + lpparam.packageName);

        try {
            hookCalculateMaxNumIcons(lpparam.classLoader);
            hookGetIgnoreCountForTaskbarIcons(lpparam.classLoader);
            hookIconContainerSpaceNeeded(lpparam.classLoader);
            hookGetIconLayoutWidth(lpparam.classLoader);
            hookOnLayout(lpparam.classLoader);
            XposedBridge.log(TAG + ": all hooks installed successfully");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": failed to install hooks");
            XposedBridge.log(t);
        }
    }

    private static void hookCalculateMaxNumIcons(ClassLoader classLoader) {
        XposedHelpers.findAndHookMethod(
                TASKBAR_VIEW_CLASS,
                classLoader,
                "calculateMaxNumIcons",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        Object result = param.getResult();
                        int orig = (result instanceof Integer) ? (Integer) result : 0;
                        if (orig < MIN_MAX_NUM_ICONS) {
                            param.setResult(MIN_MAX_NUM_ICONS);
                        }
                    }
                });
    }

    private static void hookGetIgnoreCountForTaskbarIcons(ClassLoader classLoader) {
        XposedHelpers.findAndHookMethod(
                TASKBAR_VIEW_CLASS,
                classLoader,
                "getIgnoreCountForTaskbarIcons",
                int.class,
                int.class,
                int.class,
                XC_MethodReplacement.returnConstant(0));
    }

    /**
     * Scales each scalable TaskbarContainer's reported slot width by the current generation's
     * scale. The value is recomputed from the raw getter on every call, so it never drifts.
     */
    private static void hookIconContainerSpaceNeeded(ClassLoader classLoader) {
        for (final String className : SCALABLE_CONTAINER_CLASSES) {
            try {
                XposedHelpers.findAndHookMethod(
                        className, classLoader, "getSpaceNeeded",
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                Float scale = sContainerScales.get(param.thisObject);
                                Object result = param.getResult();
                                if (scale == null || scale >= 1f
                                        || !(result instanceof Integer)) {
                                    return;
                                }
                                param.setResult(Math.round((Integer) result * scale));
                            }
                        });
            } catch (Throwable t) {
                XposedBridge.log(TAG + ": container hook unavailable for " + className);
            }
        }
    }

    /**
     * Replaces TaskbarView's per-icon width estimate with the exact width computed in onLayout,
     * so the strip is centred precisely and the transient taskbar background matches the
     * (possibly scaled) content.
     */
    private static void hookGetIconLayoutWidth(ClassLoader classLoader) {
        XposedHelpers.findAndHookMethod(
                TASKBAR_VIEW_CLASS, classLoader, "getIconLayoutWidth",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        Integer scaledWidth = sScaledContentWidths.get(param.thisObject);
                        if (scaledWidth != null) {
                            param.setResult(scaledWidth);
                        }
                    }
                });
    }

    private static boolean isGroupContainer(List<?> groupContainers, View child) {
        for (int i = 0; i < groupContainers.size(); i++) {
            if (groupContainers.get(i) == child) {
                return true;
            }
        }
        return false;
    }

    /** Returns the container's raw slot width, or -1 when the view is not a TaskbarContainer. */
    private static int tryGetSpaceNeeded(View view) {
        try {
            Object result = XposedHelpers.callMethod(view, "getSpaceNeeded");
            return (result instanceof Integer) ? (Integer) result : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * Legacy fallback for Launcher3 builds where enable_taskbar_icon_container is off: there are
     * no containers to scale, so tighten the horizontal icon margin as before.
     */
    private static void applyLegacyMarginFit(Object taskbarView, View view, int width) {
        Integer origMargin = sOriginalItemMargins.get(taskbarView);
        if (origMargin == null) {
            origMargin = XposedHelpers.getIntField(taskbarView, "mItemMarginLeftRight");
            sOriginalItemMargins.put(taskbarView, origMargin);
        }

        // Always start from stock margin so landscape/dual-screen keeps stock spacing.
        XposedHelpers.setIntField(taskbarView, "mItemMarginLeftRight", origMargin);

        float density = view.getResources().getDisplayMetrics().density;
        int edgePaddingPx = Math.round(EDGE_PADDING_DP * density);
        int maxWidth = width - (2 * edgePaddingPx);
        if (maxWidth <= 0) {
            return;
        }

        int spaceNeeded = (Integer) XposedHelpers.callMethod(taskbarView, "getIconLayoutWidth");
        if (spaceNeeded <= maxWidth) {
            return;
        }

        int visibleIcons = (Integer) XposedHelpers.callMethod(
                taskbarView, "getNumberOfVisibleIcons");
        // In TaskbarView.getIconLayoutWidth(), mItemMarginLeftRight contributes
        // (2 * visibleIcons - 4).
        int marginMultiplier = (visibleIcons * 2) - 4;
        if (marginMultiplier <= 0) {
            return;
        }

        int overflow = spaceNeeded - maxWidth;
        int reduction = (overflow + marginMultiplier - 1) / marginMultiplier;
        int minMargin = Math.min(0, origMargin);
        int adjustedMargin = Math.max(minMargin, origMargin - reduction);
        XposedHelpers.setIntField(taskbarView, "mItemMarginLeftRight", adjustedMargin);
    }

    /** A container that will be scaled this layout pass. */
    private static final class ScalableContainer {
        final View view;
        final int rawSpace;
        final boolean group;

        ScalableContainer(View view, int rawSpace, boolean group) {
            this.view = view;
            this.rawSpace = rawSpace;
            this.group = group;
        }
    }

    private static void hookOnLayout(ClassLoader classLoader) {
        XposedHelpers.findAndHookMethod(
                TASKBAR_VIEW_CLASS,
                classLoader,
                "onLayout",
                boolean.class,
                int.class,
                int.class,
                int.class,
                int.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        Object taskbarView = param.thisObject;
                        if (!(taskbarView instanceof ViewGroup)) {
                            return;
                        }
                        ViewGroup taskbarGroup = (ViewGroup) taskbarView;
                        int width = (Integer) param.args[3] - (Integer) param.args[1];
                        if (width <= 0) {
                            return;
                        }

                        List<?> groupContainers;
                        try {
                            groupContainers = (List<?>) XposedHelpers.callMethod(
                                    taskbarView, "getGroupIconContainers");
                        } catch (Throwable t) {
                            groupContainers = null;
                        }
                        if (groupContainers == null || groupContainers.isEmpty()) {
                            sScaledContentWidths.remove(taskbarView);
                            applyLegacyMarginFit(taskbarView, taskbarGroup, width);
                            return;
                        }

                        float density = taskbarGroup.getResources()
                                .getDisplayMetrics().density;
                        int edgePaddingPx = Math.round(EDGE_PADDING_DP * density);
                        int availableWidth = width - (2 * edgePaddingPx);
                        if (availableWidth <= 0) {
                            return;
                        }

                        int itemMargin = XposedHelpers.getIntField(
                                taskbarView, "mItemMarginLeftRight");
                        int iconTouchSize = XposedHelpers.getIntField(
                                taskbarView, "mIconTouchSize");
                        int allAppsOffset = XposedHelpers.getIntField(
                                taskbarView, "mAllAppsButtonTranslationOffset");

                        long fixedWidth = 0;
                        long scalableWidth = 0;
                        ArrayList<ScalableContainer> scalableContainers = new ArrayList<>();

                        // Mirror TaskbarView#onLayout's per-child width accounting:
                        // group container: slot + 2*m, divider: slot - 2*m,
                        // all-apps/remote button: slot + 2*m (stock size), plain icon: touch + 2*m.
                        for (int i = 0; i < taskbarGroup.getChildCount(); i++) {
                            View child = taskbarGroup.getChildAt(i);
                            if (child.getVisibility() == View.GONE) {
                                continue;
                            }
                            boolean isGroup = isGroupContainer(groupContainers, child);
                            boolean isDivider = child.getClass().getName()
                                    .endsWith(DIVIDER_CLASS_SUFFIX);
                            // Drop the previous pass's scale so the getter reports the raw slot.
                            sContainerScales.remove(child);
                            int rawSpace = tryGetSpaceNeeded(child);
                            if (rawSpace == 0 && isGroup) {
                                // TaskbarView lays out an empty group container with zero width
                                // and no side margins, so it contributes nothing to the strip.
                                continue;
                            }
                            if (rawSpace >= 0) {
                                if (isGroup || isDivider) {
                                    fixedWidth += isDivider
                                            ? -2L * itemMargin
                                            : 2L * itemMargin;
                                    scalableWidth += rawSpace;
                                    scalableContainers.add(
                                            new ScalableContainer(child, rawSpace, isGroup));
                                } else {
                                    // All Apps / Remote Apps keep their stock size.
                                    fixedWidth += rawSpace + 2L * itemMargin;
                                }
                            } else {
                                // Plain icon laid out directly by TaskbarView.
                                fixedWidth += (long) iconTouchSize + 2L * itemMargin;
                            }
                        }

                        float scale = 1f;
                        if (fixedWidth + scalableWidth - allAppsOffset > availableWidth
                                && scalableWidth > 0) {
                            scale = (float) (availableWidth
                                    + (long) allAppsOffset - fixedWidth)
                                    / scalableWidth;
                        }
                        if (scale > 1f) {
                            scale = 1f;
                        }
                        if (scale < MIN_ICON_SCALE) {
                            scale = MIN_ICON_SCALE;
                        }

                        int contentWidth = (int) Math.round(fixedWidth
                                + (double) scalableWidth * scale
                                - allAppsOffset);
                        Integer previousWidth = sScaledContentWidths.put(
                                taskbarView, contentWidth);
                        if (previousWidth == null || previousWidth != contentWidth) {
                            XposedBridge.log(TAG + ": icon scale=" + scale
                                    + " contentWidth=" + contentWidth
                                    + " availableWidth=" + availableWidth);
                        }

                        float pivotY = iconTouchSize / 2f;
                        for (int i = 0; i < scalableContainers.size(); i++) {
                            ScalableContainer container = scalableContainers.get(i);
                            int slotWidth = Math.round(container.rawSpace * scale);
                            sContainerScales.put(container.view, scale);
                            // Group containers place children at raw x from 0 (LTR and RTL both
                            // start at 0 in LinearLayout), so pivot 0 maps [0, raw] onto
                            // [0, slot]. IconButtonView containers centre their drawable on the
                            // (already shrunk) view bounds, so they pivot on the slot centre.
                            container.view.setPivotX(
                                    container.group ? 0f : slotWidth / 2f);
                            container.view.setPivotY(pivotY);
                            container.view.setScaleX(scale);
                            container.view.setScaleY(scale);
                        }
                    }
                });
    }
}
