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
import android.view.View;
import android.widget.ImageView;

import com.android.systemui.res.R;
import com.android.systemui.shared.system.TaskStackChangeListener;
import com.android.systemui.shared.system.TaskStackChangeListeners;
import com.android.systemui.statusbar.policy.Clock;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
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

    private static final long ANIM_DURATION_MS = 180L;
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

    public interface Host {
        boolean canShowBreadcrumb();
        Clock getLeftClockView();
    }

    private final Context mContext;
    private final View mChipView;
    private final ImageView mAppIconView;
    private final Host mHost;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final Set<String> mHomePackages = new HashSet<>();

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

    private String mCachedIconPkg = null;
    private Drawable mCachedIcon = null;

    private final Runnable mHideRunnable = () -> hideChip(/* animate= */ true);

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
        try {
            PackageManager pm = mContext.getPackageManager();
            Intent homeIntent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            List<ResolveInfo> resolvers = pm.queryIntentActivities(homeIntent, 0);
            if (resolvers != null) {
                for (ResolveInfo ri : resolvers) {
                    if (ri != null && ri.activityInfo != null
                            && ri.activityInfo.packageName != null) {
                        mHomePackages.add(ri.activityInfo.packageName);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void scheduleTopTaskCheck() {
        ExecutorService exec = mBgExecutor;
        if (!mRunning || !mEnabled || exec == null || exec.isShutdown()) {
            return;
        }
        exec.execute(this::checkTopTaskBackground);
    }

    private void checkTopTaskBackground() {
        if (!mRunning || !mEnabled) return;
        final ActivityManager.RunningTaskInfo topTask;
        try {
            List<ActivityManager.RunningTaskInfo> tasks =
                    ActivityTaskManager.getInstance().getTasks(1);
            if (tasks == null || tasks.isEmpty()) return;
            topTask = tasks.get(0);
        } catch (Throwable ignored) {
            return;
        }

        if (topTask == null || topTask.topActivity == null) return;
        final int windowingMode = topTask.getWindowingMode();
        if (windowingMode == WindowConfiguration.WINDOWING_MODE_PINNED) {
            return;
        }

        final String topPkg = topTask.topActivity.getPackageName();
        if (topPkg == null) return;
        final int topTaskId = topTask.taskId;

        if (IGNORED_PACKAGES.contains(topPkg)) {
            return;
        }

        if (mHomePackages.contains(topPkg)) {
            // Going Home breaks the app-to-app breadcrumb chain.
            mCurrentTaskId = -1;
            mCurrentPkg = null;
            mPrevTaskId = -1;
            mPrevPkg = null;
            mMainHandler.post(() -> hideChip(/* animate= */ true));
            return;
        }

        if (topTaskId == mCurrentTaskId || topPkg.equals(mCurrentPkg)) {
            return;
        }

        final int oldTaskId = mCurrentTaskId;
        final String oldPkg = mCurrentPkg;
        mCurrentTaskId = topTaskId;
        mCurrentPkg = topPkg;

        if (oldTaskId == -1 || oldPkg == null) {
            return;
        }

        mPrevTaskId = oldTaskId;
        mPrevPkg = oldPkg;

        final Drawable icon = loadAppIcon(oldPkg);
        if (icon == null) return;

        final int expectedPrevTaskId = oldTaskId;
        mMainHandler.post(() -> {
            if (!mRunning || !mEnabled || mPrevTaskId != expectedPrevTaskId) return;
            if (!mHost.canShowBreadcrumb()) return;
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

        Clock leftClock = mHost.getLeftClockView();
        if (leftClock != null && leftClock.getVisibility() == View.VISIBLE) {
            leftClock.animate().cancel();
            leftClock.setVisibility(View.GONE);
            leftClock.setAlpha(1f);
            mHidLeftClock = true;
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
            } catch (Throwable ignored) {
                // Task may have been dismissed or force-stopped; fail quietly.
            }
        });
    }
}
