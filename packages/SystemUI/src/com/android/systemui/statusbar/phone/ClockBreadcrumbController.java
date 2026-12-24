/*
 * Copyright (C) 2026 IzumiYouka / OneirAeon
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.statusbar.phone;

import android.app.ActivityManager;
import android.app.ActivityTaskManager;
import android.app.WindowConfiguration;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.widget.ImageView;

import com.android.systemui.res.R;
import com.android.systemui.shared.system.TaskStackChangeListener;
import com.android.systemui.shared.system.TaskStackChangeListeners;
import com.android.systemui.statusbar.policy.Clock;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Displays a temporary back-breadcrumb pill (chevron + previous app icon) in the status bar
 * clock slot when switching directly between foreground apps.
 *
 * Zero overhead when disabled: TaskStackChangeListener, screen-off receiver, and background
 * executor are only active while the setting is enabled and the status bar fragment is resumed.
 */
public class ClockBreadcrumbController {

    private static final String TAG = "ClockBreadcrumb";
    private static final long ANIM_DURATION_MS = 180L;
    private static final long HOME_RESET_DELAY_MS = 1500L;
    private static final long PENDING_SHOW_WINDOW_MS = 1500L;
    private static final int MIN_CHIP_WIDTH_DP = 40;
    private static final int MAX_CHIP_WIDTH_DP = 68;
    private static final int MIN_TIMEOUT_SEC = 3;
    private static final int MAX_TIMEOUT_SEC = 15;
    public static final int DEFAULT_TIMEOUT_SEC = 6;

    private static final Set<String> IGNORED_PACKAGES = Set.of(
            "com.android.systemui",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller"
    );

    // Explicit fallback blacklist so home launchers (homescreen/app drawer) never trigger
    // breadcrumbs even during early boot before PackageManager resolves CATEGORY_HOME.
    private static final Set<String> HOME_PACKAGE_BLACKLIST = Set.of(
            "com.android.launcher3",
            "com.android.launcher",
            "org.lineageos.trebuchet",
            "com.google.android.apps.nexuslauncher"
    );

    public interface Host {
        boolean canShowBreadcrumb();
        Clock getLeftClockView();
        boolean isLeftClockActive();
    }

    private final Context mContext;
    private final View mChipView;
    private final View mChipBgView;
    private final ImageView mAppIconView;
    private final Host mHost;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final Set<String> mHomePackages = ConcurrentHashMap.newKeySet();

    private ExecutorService mBgExecutor;
    private boolean mEnabled = false;
    private boolean mRunning = false;
    private boolean mListenerRegistered = false;
    private boolean mReceiverRegistered = false;
    private boolean mChipShowing = false;
    private boolean mHidLeftClock = false;
    private int mTimeoutSec = DEFAULT_TIMEOUT_SEC;

    private volatile int mCurrentTaskId = -1;
    private volatile String mCurrentPkg = null;
    private volatile int mPrevTaskId = -1;
    private volatile String mPrevPkg = null;

    private int mPendingShowTaskId = -1;
    private Drawable mPendingShowIcon = null;
    private long mPendingShowDeadlineMs = 0L;

    private String mCachedIconPkg = null;
    private Drawable mCachedIcon = null;

    private final Runnable mHideRunnable = () -> hideChip(/* animate= */ true);
    private final Runnable mHomeResetRunnable = () -> {
        mCurrentTaskId = -1;
        mCurrentPkg = null;
        mPrevTaskId = -1;
        mPrevPkg = null;
        clearPendingShow();
    };

    private final BroadcastReceiver mScreenOffReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                hideChip(/* animate= */ false);
            }
        }
    };

    private final TaskStackChangeListener mTaskStackListener = new TaskStackChangeListener() {
        @Override
        public void onTaskStackChanged() {
            scheduleTopTaskCheck();
        }

        @Override
        public void onTaskMovedToFront(ActivityManager.RunningTaskInfo taskInfo) {
            scheduleTopTaskCheck();
        }
    };

    public ClockBreadcrumbController(Context context, View chipView, Host host) {
        mContext = context.getApplicationContext();
        mChipView = chipView;
        mChipBgView = chipView != null
                ? chipView.findViewById(R.id.clock_breadcrumb_chip_bg) : null;
        mAppIconView = chipView != null
                ? chipView.findViewById(R.id.clock_breadcrumb_app_icon) : null;
        mHost = host;

        if (mChipView != null) {
            mChipView.setOnClickListener(v -> onChipClicked());
        }
    }

    public void setEnabled(boolean enabled) {
        if (mEnabled == enabled) return;
        mEnabled = enabled;
        syncRegistration();
    }

    public void setTimeoutSeconds(int seconds) {
        mTimeoutSec = Math.max(MIN_TIMEOUT_SEC, Math.min(MAX_TIMEOUT_SEC, seconds));
    }

    public void start() {
        mRunning = true;
        refreshHomePackages();
        // Sync directly from Settings as a safeguard in case TunerService delivery lags.
        mEnabled = Settings.System.getIntForUser(
                mContext.getContentResolver(),
                Settings.System.STATUSBAR_CLOCK_BREADCRUMB,
                0,
                UserHandle.USER_CURRENT) == 1;
        setTimeoutSeconds(Settings.System.getIntForUser(
                mContext.getContentResolver(),
                Settings.System.STATUSBAR_CLOCK_BREADCRUMB_TIMEOUT,
                DEFAULT_TIMEOUT_SEC,
                UserHandle.USER_CURRENT));
        syncRegistration();
    }

    public void stop() {
        mRunning = false;
        syncRegistration();
        hideChip(/* animate= */ false);
    }

    public void onVisibilityConditionsChanged() {
        if (mChipShowing && !mHost.canShowBreadcrumb()) {
            hideChip(/* animate= */ false);
            return;
        }
        if (!mChipShowing && mPendingShowIcon != null && mRunning && mEnabled) {
            if (SystemClock.uptimeMillis() > mPendingShowDeadlineMs
                    || mPendingShowTaskId != mPrevTaskId) {
                clearPendingShow();
            } else if (mHost.canShowBreadcrumb()) {
                Drawable icon = mPendingShowIcon;
                clearPendingShow();
                showChip(icon);
            }
        }
    }

    public boolean isShowing() {
        return mChipShowing;
    }

    private void syncRegistration() {
        final boolean active = mRunning && mEnabled && mChipView != null && mAppIconView != null;
        if (active) {
            if (mBgExecutor == null || mBgExecutor.isShutdown()) {
                mBgExecutor = Executors.newSingleThreadExecutor();
            }
            if (!mListenerRegistered) {
                TaskStackChangeListeners.getInstance()
                        .registerTaskStackListener(mTaskStackListener);
                mListenerRegistered = true;
                scheduleTopTaskCheck();
            }
            if (!mReceiverRegistered) {
                IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
                mContext.registerReceiver(mScreenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
                mReceiverRegistered = true;
            }
        } else {
            if (mListenerRegistered) {
                TaskStackChangeListeners.getInstance()
                        .unregisterTaskStackListener(mTaskStackListener);
                mListenerRegistered = false;
            }
            if (mReceiverRegistered) {
                try {
                    mContext.unregisterReceiver(mScreenOffReceiver);
                } catch (IllegalArgumentException ignored) {
                }
                mReceiverRegistered = false;
            }
            mMainHandler.removeCallbacks(mHomeResetRunnable);
            clearPendingShow();
            hideChip(/* animate= */ false);
            mCurrentTaskId = -1;
            mCurrentPkg = null;
            mPrevTaskId = -1;
            mPrevPkg = null;
            if (mBgExecutor != null) {
                mBgExecutor.shutdownNow();
                mBgExecutor = null;
            }
        }
    }

    private void refreshHomePackages() {
        mHomePackages.clear();
        mHomePackages.addAll(HOME_PACKAGE_BLACKLIST);
        try {
            PackageManager pm = mContext.getPackageManager();
            Intent homeIntent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            ResolveInfo defaultHome = pm.resolveActivity(
                    homeIntent, PackageManager.MATCH_DEFAULT_ONLY);
            if (defaultHome != null && defaultHome.activityInfo != null
                    && defaultHome.activityInfo.packageName != null
                    && !isFallbackHomeActivity(defaultHome.activityInfo.name)
                    && !"com.android.settings".equals(defaultHome.activityInfo.packageName)) {
                mHomePackages.add(defaultHome.activityInfo.packageName);
            }
            List<ResolveInfo> resolvers = pm.queryIntentActivities(
                    homeIntent, PackageManager.MATCH_ALL);
            if (resolvers != null) {
                for (ResolveInfo ri : resolvers) {
                    if (ri != null && ri.activityInfo != null
                            && ri.activityInfo.packageName != null
                            && !isFallbackHomeActivity(ri.activityInfo.name)
                            && !"com.android.settings".equals(ri.activityInfo.packageName)) {
                        mHomePackages.add(ri.activityInfo.packageName);
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed to resolve home launcher packages", t);
        }
    }

    private boolean isFallbackHomeActivity(String className) {
        return className != null && className.endsWith(".FallbackHome");
    }

    private boolean isHomePackage(String pkg) {
        return pkg != null && (HOME_PACKAGE_BLACKLIST.contains(pkg) || mHomePackages.contains(pkg));
    }

    private boolean isHomeOrLauncherTask(ActivityManager.RunningTaskInfo task, String pkg) {
        if (isHomePackage(pkg)) {
            return true;
        }
        if (task.configuration != null && task.configuration.windowConfiguration != null) {
            int activityType = task.configuration.windowConfiguration.getActivityType();
            if (activityType == WindowConfiguration.ACTIVITY_TYPE_HOME
                    || activityType == WindowConfiguration.ACTIVITY_TYPE_RECENTS) {
                return true;
            }
        }
        return false;
    }

    private void scheduleTopTaskCheck() {
        ExecutorService exec = mBgExecutor;
        if (!mRunning || !mEnabled || exec == null || exec.isShutdown()) {
            return;
        }
        exec.execute(this::checkTopTaskBackground);
    }

    private void clearPendingShow() {
        mPendingShowTaskId = -1;
        mPendingShowIcon = null;
        mPendingShowDeadlineMs = 0L;
    }

    private void checkTopTaskBackground() {
        if (!mRunning || !mEnabled) return;
        final List<ActivityManager.RunningTaskInfo> tasks;
        try {
            tasks = ActivityTaskManager.getInstance().getTasks(5);
        } catch (Throwable t) {
            Log.w(TAG, "Failed to query running tasks", t);
            return;
        }
        if (tasks == null || tasks.isEmpty()) return;

        ActivityManager.RunningTaskInfo topTask = null;
        String topPkg = null;
        for (ActivityManager.RunningTaskInfo candidate : tasks) {
            if (candidate == null || candidate.topActivity == null) continue;
            if (candidate.getWindowingMode() == WindowConfiguration.WINDOWING_MODE_PINNED) {
                continue;
            }
            String pkg = candidate.topActivity.getPackageName();
            if (pkg == null || IGNORED_PACKAGES.contains(pkg)) continue;
            if (isFallbackHomeActivity(candidate.topActivity.getClassName())) continue;
            topTask = candidate;
            topPkg = pkg;
            break;
        }
        if (topTask == null || topPkg == null) return;
        final int topTaskId = topTask.taskId;

        if (isHomeOrLauncherTask(topTask, topPkg)) {
            // Defer clearing the chain so transient Quickstep/Recents transitions stay intact.
            mMainHandler.removeCallbacks(mHomeResetRunnable);
            mMainHandler.post(() -> {
                clearPendingShow();
                hideChip(/* animate= */ true);
            });
            mMainHandler.postDelayed(mHomeResetRunnable, HOME_RESET_DELAY_MS);
            return;
        }

        mMainHandler.removeCallbacks(mHomeResetRunnable);

        if (topTaskId == mCurrentTaskId || topPkg.equals(mCurrentPkg)) {
            return;
        }

        final int oldTaskId = mCurrentTaskId;
        final String oldPkg = mCurrentPkg;
        mCurrentTaskId = topTaskId;
        mCurrentPkg = topPkg;

        if (oldTaskId == -1 || oldPkg == null || isHomePackage(oldPkg)) {
            return;
        }

        mPrevTaskId = oldTaskId;
        mPrevPkg = oldPkg;

        final Drawable icon = loadAppIcon(oldPkg);
        if (icon == null) return;

        final int expectedPrevTaskId = oldTaskId;
        mMainHandler.post(() -> {
            if (!mRunning || !mEnabled || mPrevTaskId != expectedPrevTaskId) return;
            if (!mHost.canShowBreadcrumb()) {
                // Defer briefly (e.g., shade still animating closed after tapping a notification).
                mPendingShowTaskId = expectedPrevTaskId;
                mPendingShowIcon = icon;
                mPendingShowDeadlineMs = SystemClock.uptimeMillis() + PENDING_SHOW_WINDOW_MS;
                return;
            }
            clearPendingShow();
            showChip(icon);
        });
    }

    private Drawable loadAppIcon(String pkg) {
        if (pkg.equals(mCachedIconPkg) && mCachedIcon != null) {
            return mCachedIcon;
        }
        try {
            Drawable icon = mContext.getPackageManager().getApplicationIcon(pkg);
            mCachedIconPkg = pkg;
            mCachedIcon = icon;
            return icon;
        } catch (PackageManager.NameNotFoundException ignored) {
            return null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void showChip(Drawable icon) {
        if (mChipView == null || mAppIconView == null) return;
        mMainHandler.removeCallbacks(mHideRunnable);
        mAppIconView.setImageDrawable(icon);

        final float density = mContext.getResources().getDisplayMetrics().density;
        final int minPx = Math.round(MIN_CHIP_WIDTH_DP * density);
        final int maxPx = Math.round(MAX_CHIP_WIDTH_DP * density);
        int targetMinWidth = minPx;

        if (mHost.isLeftClockActive()) {
            Clock leftClock = mHost.getLeftClockView();
            if (leftClock != null && leftClock.getVisibility() == View.VISIBLE) {
                int clockWidth = leftClock.getWidth();
                if (clockWidth > 0) {
                    targetMinWidth = Math.max(minPx, Math.min(maxPx, clockWidth));
                }
                leftClock.animate().cancel();
                leftClock.setVisibility(View.GONE);
                leftClock.setAlpha(1f);
                mHidLeftClock = true;
            }
        }
        if (mChipBgView != null) {
            mChipBgView.setMinimumWidth(targetMinWidth);
        }

        mChipShowing = true;
        mChipView.animate().cancel();
        mChipView.setVisibility(View.VISIBLE);
        mChipView.setAlpha(0f);
        mChipView.setScaleX(0.86f);
        mChipView.setScaleY(0.86f);
        mChipView.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(ANIM_DURATION_MS)
                .withEndAction(null)
                .start();

        mMainHandler.postDelayed(mHideRunnable, mTimeoutSec * 1000L);
    }

    private void hideChip(boolean animate) {
        mMainHandler.removeCallbacks(mHideRunnable);
        if (mChipView == null) return;

        final boolean restoreLeftClock = mHidLeftClock;
        mHidLeftClock = false;
        mChipShowing = false;

        mChipView.animate().cancel();
        if (!animate || mChipView.getVisibility() != View.VISIBLE) {
            mChipView.setVisibility(View.GONE);
            mChipView.setAlpha(1f);
            mChipView.setScaleX(1f);
            mChipView.setScaleY(1f);
            restoreClock(restoreLeftClock, /* animate= */ false);
            return;
        }

        mChipView.animate()
                .alpha(0f)
                .scaleX(0.86f)
                .scaleY(0.86f)
                .setDuration(ANIM_DURATION_MS)
                .withEndAction(() -> {
                    if (mChipShowing) return;
                    mChipView.setVisibility(View.GONE);
                    mChipView.setScaleX(1f);
                    mChipView.setScaleY(1f);
                    restoreClock(restoreLeftClock, /* animate= */ true);
                })
                .start();
    }

    private void restoreClock(boolean shouldRestore, boolean animate) {
        if (!shouldRestore) return;
        if (!mHost.isLeftClockActive()) return;
        Clock leftClock = mHost.getLeftClockView();
        if (leftClock == null) return;
        if (!mHost.canShowBreadcrumb()) return;
        leftClock.animate().cancel();
        leftClock.setVisibility(View.VISIBLE);
        if (!animate) {
            leftClock.setAlpha(1f);
            return;
        }
        leftClock.setAlpha(0f);
        leftClock.animate()
                .alpha(1f)
                .setDuration(ANIM_DURATION_MS)
                .withEndAction(null)
                .start();
    }

    private void onChipClicked() {
        final int targetTaskId = mPrevTaskId;
        hideChip(/* animate= */ false);
        if (targetTaskId < 0) return;

        ExecutorService exec = mBgExecutor;
        if (exec == null || exec.isShutdown()) return;
        exec.execute(() -> {
            try {
                ActivityManager am = mContext.getSystemService(ActivityManager.class);
                if (am != null) {
                    am.moveTaskToFront(targetTaskId, 0);
                }
            } catch (Throwable t) {
                Log.w(TAG, "Failed to move task " + targetTaskId + " to front", t);
            }
        });
    }
}
