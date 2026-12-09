package dev.duo.taskbarallicons;

import android.view.View;

import java.util.Collections;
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
    private static final int EDGE_PADDING_DP = 8;

    private static final Map<Object, Integer> sOriginalItemMargins =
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
                        if (!(taskbarView instanceof View)) {
                            return;
                        }
                        View view = (View) taskbarView;
                        int left = (Integer) param.args[1];
                        int right = (Integer) param.args[3];
                        int width = right - left;
                        if (width <= 0) {
                            return;
                        }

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

                        int visibleIcons = (Integer) XposedHelpers.callMethod(taskbarView, "getNumberOfVisibleIcons");
                        // In TaskbarView.getIconLayoutWidth(), mItemMarginLeftRight contributes (2 * visibleIcons - 4).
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
                });
    }
}
