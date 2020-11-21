/*
 * Copyright (C) 2020 The Android Open Source Project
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

package com.android.internal.policy;

import static com.android.internal.config.sysui.SystemUiDeviceConfigFlags.BACK_GESTURE_EDGE_WIDTH;

import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Resources;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.UserHandle;
import android.provider.DeviceConfig;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.TypedValue;

import com.android.internal.util.crdroid.Utils;

/**
 * @hide
 */
public class GestureNavigationSettingsObserver extends ContentObserver {
    private Context mContext;
    private Runnable mOnChangeRunnable;
    private Handler mMainHandler;
    private IntentFilter mIntentFilter;
    private boolean mReceiverRegistered;

    public GestureNavigationSettingsObserver(Handler handler, Context context,
            Runnable onChangeRunnable) {
        super(handler);
        mMainHandler = handler;
        mContext = context;
        mOnChangeRunnable = onChangeRunnable;
        mIntentFilter = new IntentFilter();
        mIntentFilter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        mIntentFilter.addDataScheme("package");
    }

    private final DeviceConfig.OnPropertiesChangedListener mOnPropertiesChangedListener =
            new DeviceConfig.OnPropertiesChangedListener() {
        @Override
        public void onPropertiesChanged(DeviceConfig.Properties properties) {
            if (DeviceConfig.NAMESPACE_SYSTEMUI.equals(properties.getNamespace())
                            && mOnChangeRunnable != null) {
                mOnChangeRunnable.run();
            }
        }
    };

    private final BroadcastReceiver mBroadcastReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (Intent.ACTION_PACKAGE_REMOVED.equals(action) && intent.getData() != null) {
                String packageName = intent.getData().getSchemeSpecificPart();
                if (packageName == null || Utils.isPackageInstalled(context, packageName)) {
                    return;
                }
                ContentResolver cr = context.getContentResolver();
                String leftPackageName = Settings.System.getStringForUser(cr,
                        Settings.System.LEFT_LONG_BACK_SWIPE_APP_ACTION,
                        UserHandle.USER_CURRENT);
                String rightPackageName = Settings.System.getStringForUser(cr,
                        Settings.System.RIGHT_LONG_BACK_SWIPE_APP_ACTION,
                        UserHandle.USER_CURRENT);
                String verticalLeftPackageName = Settings.System.getStringForUser(cr,
                        Settings.System.LEFT_VERTICAL_BACK_SWIPE_APP_ACTION,
                        UserHandle.USER_CURRENT);
                String verticalRightPackageName = Settings.System.getStringForUser(cr,
                        Settings.System.RIGHT_VERTICAL_BACK_SWIPE_APP_ACTION,
                        UserHandle.USER_CURRENT);
                if (packageName.equals(leftPackageName)) {
                    resetApplicationAction(true, false);
                }
                if (packageName.equals(rightPackageName)) {
                    resetApplicationAction(false, false);
                }
                if (packageName.equals(verticalLeftPackageName)) {
                    resetApplicationAction(true, true);
                }
                if (packageName.equals(verticalRightPackageName)) {
                    resetApplicationAction(false, true);
                }
            }
        }
    };

    private void resetApplicationAction(boolean isLeftAction, boolean isVertical) {
        ContentResolver cr = mContext.getContentResolver();
        if (isLeftAction) {
            Settings.System.putIntForUser(cr,
                    isVertical ? Settings.System.LEFT_VERTICAL_BACK_SWIPE_ACTION
                            : Settings.System.LEFT_LONG_BACK_SWIPE_ACTION,
                    0, UserHandle.USER_CURRENT);
            Settings.System.putStringForUser(cr,
                    isVertical ? Settings.System.LEFT_VERTICAL_BACK_SWIPE_APP_FR_ACTION
                            : Settings.System.LEFT_LONG_BACK_SWIPE_APP_FR_ACTION,
                    "", UserHandle.USER_CURRENT);
        } else {
            Settings.System.putIntForUser(cr,
                    isVertical ? Settings.System.RIGHT_VERTICAL_BACK_SWIPE_ACTION
                            : Settings.System.RIGHT_LONG_BACK_SWIPE_ACTION,
                    0, UserHandle.USER_CURRENT);
            Settings.System.putStringForUser(cr,
                    isVertical ? Settings.System.RIGHT_VERTICAL_BACK_SWIPE_APP_FR_ACTION
                            : Settings.System.RIGHT_LONG_BACK_SWIPE_APP_FR_ACTION,
                    "", UserHandle.USER_CURRENT);
        }
    }

    /**
     * Registers the observer for all users.
     */
    public void register() {
        if (!mReceiverRegistered) {
            mContext.registerReceiver(mBroadcastReceiver, mIntentFilter);
            mReceiverRegistered = true;
        }
        ContentResolver r = mContext.getContentResolver();
        r.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.BACK_GESTURE_INSET_SCALE_LEFT),
                false, this, UserHandle.USER_ALL);
        r.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.BACK_GESTURE_INSET_SCALE_RIGHT),
                false, this, UserHandle.USER_ALL);
        r.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.USER_SETUP_COMPLETE),
                false, this, UserHandle.USER_ALL);
        r.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.BACK_GESTURE_ARROW),
                false, this, UserHandle.USER_ALL);
        r.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.BACK_GESTURE_HAPTIC),
                false, this, UserHandle.USER_ALL);
        r.registerContentObserver(
                Settings.System.getUriFor(Settings.System.LEFT_LONG_BACK_SWIPE_ACTION),
                false, this, UserHandle.USER_ALL);
        r.registerContentObserver(
                Settings.System.getUriFor(Settings.System.RIGHT_LONG_BACK_SWIPE_ACTION),
                false, this, UserHandle.USER_ALL);
        r.registerContentObserver(
                Settings.System.getUriFor(Settings.System.BACK_SWIPE_EXTENDED),
                false, this, UserHandle.USER_ALL);
        r.registerContentObserver(
                Settings.System.getUriFor(Settings.System.LEFT_VERTICAL_BACK_SWIPE_ACTION),
                false, this, UserHandle.USER_ALL);
        r.registerContentObserver(
                Settings.System.getUriFor(Settings.System.RIGHT_VERTICAL_BACK_SWIPE_ACTION),
                false, this, UserHandle.USER_ALL);
        DeviceConfig.addOnPropertiesChangedListener(
                DeviceConfig.NAMESPACE_SYSTEMUI,
                runnable -> mMainHandler.post(runnable),
                mOnPropertiesChangedListener);
    }

    /**
     * Registers the observer for the calling user.
     */
    public void registerForCallingUser() {
        ContentResolver r = mContext.getContentResolver();
        r.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.BACK_GESTURE_INSET_SCALE_LEFT),
                false, this);
        r.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.BACK_GESTURE_INSET_SCALE_RIGHT),
                false, this);
        r.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.USER_SETUP_COMPLETE),
                false, this);
        DeviceConfig.addOnPropertiesChangedListener(
                DeviceConfig.NAMESPACE_SYSTEMUI,
                runnable -> mMainHandler.post(runnable),
                mOnPropertiesChangedListener);
    }

    public void unregister() {
        if (mReceiverRegistered) {
            try {
                mContext.unregisterReceiver(mBroadcastReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            mReceiverRegistered = false;
        }
        mContext.getContentResolver().unregisterContentObserver(this);
        DeviceConfig.removeOnPropertiesChangedListener(mOnPropertiesChangedListener);
    }

    @Override
    public void onChange(boolean selfChange) {
        super.onChange(selfChange);
        if (mOnChangeRunnable != null) {
            mOnChangeRunnable.run();
        }
    }

    /**
     * Returns the left sensitivity for the current user.  To be used in code that runs primarily
     * in one user's process.
     */
    public int getLeftSensitivity(Resources userRes) {
        final float scale = Settings.Secure.getFloatForUser(mContext.getContentResolver(),
                Settings.Secure.BACK_GESTURE_INSET_SCALE_LEFT, 1.0f, UserHandle.USER_CURRENT);
        return (int) (getUnscaledInset(userRes) * scale);
    }

    /**
     * Returns the left sensitivity for the calling user.  To be used in code that runs in a
     * per-user process.
     */
    @SuppressWarnings("NonUserGetterCalled")
    public int getLeftSensitivityForCallingUser(Resources userRes) {
        final float scale = Settings.Secure.getFloat(mContext.getContentResolver(),
                Settings.Secure.BACK_GESTURE_INSET_SCALE_LEFT, 1.0f);
        return (int) (getUnscaledInset(userRes) * scale);
    }

    /**
     * Returns the right sensitivity for the current user.  To be used in code that runs primarily
     * in one user's process.
     */
    public int getRightSensitivity(Resources userRes) {
        final float scale = Settings.Secure.getFloatForUser(mContext.getContentResolver(),
                Settings.Secure.BACK_GESTURE_INSET_SCALE_RIGHT, 1.0f, UserHandle.USER_CURRENT);
        return (int) (getUnscaledInset(userRes) * scale);
    }

    /**
     * Returns the right sensitivity for the calling user.  To be used in code that runs in a
     * per-user process.
     */
    @SuppressWarnings("NonUserGetterCalled")
    public int getRightSensitivityForCallingUser(Resources userRes) {
        final float scale = Settings.Secure.getFloat(mContext.getContentResolver(),
                Settings.Secure.BACK_GESTURE_INSET_SCALE_RIGHT, 1.0f);
        return (int) (getUnscaledInset(userRes) * scale);
    }

    public boolean getBackArrowGesture() {
        return Settings.Secure.getIntForUser(mContext.getContentResolver(),
                Settings.Secure.BACK_GESTURE_ARROW, 1, UserHandle.USER_CURRENT) != 0;
    }

    public boolean getEdgeHapticEnabled() {
        return Settings.Secure.getIntForUser(mContext.getContentResolver(),
                Settings.Secure.BACK_GESTURE_HAPTIC, 1, UserHandle.USER_CURRENT) != 0;
    }

    public boolean areNavigationButtonForcedVisible() {
        return Settings.Secure.getIntForUser(mContext.getContentResolver(),
                Settings.Secure.USER_SETUP_COMPLETE, 0, UserHandle.USER_CURRENT) == 0;
    }

    private float getUnscaledInset(Resources userRes) {
        final DisplayMetrics dm = userRes.getDisplayMetrics();
        final float defaultInset = userRes.getDimension(
                com.android.internal.R.dimen.config_backGestureInset) / dm.density;
        // Only apply the back gesture config if there is an existing inset
        final float backGestureInset = defaultInset > 0
                ? DeviceConfig.getFloat(DeviceConfig.NAMESPACE_SYSTEMUI,
                        BACK_GESTURE_EDGE_WIDTH, defaultInset)
                : defaultInset;
        final float inset = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, backGestureInset,
                dm);
        return inset;
    }

    public int getLeftLongSwipeAction() {
        return Settings.System.getIntForUser(mContext.getContentResolver(),
                Settings.System.LEFT_LONG_BACK_SWIPE_ACTION, 0,
                UserHandle.USER_CURRENT);
    }

    public int getRightLongSwipeAction() {
        return Settings.System.getIntForUser(mContext.getContentResolver(),
                Settings.System.RIGHT_LONG_BACK_SWIPE_ACTION, 0,
                UserHandle.USER_CURRENT);
    }

    public boolean getIsExtendedSwipe() {
        return Settings.System.getIntForUser(mContext.getContentResolver(),
                Settings.System.BACK_SWIPE_EXTENDED, 0,
                UserHandle.USER_CURRENT) != 0;
    }

    public int getLeftLSwipeAction() {
        return Settings.System.getIntForUser(mContext.getContentResolver(),
                Settings.System.LEFT_VERTICAL_BACK_SWIPE_ACTION, 0,
                UserHandle.USER_CURRENT);
    }

    public int getRightLSwipeAction() {
        return Settings.System.getIntForUser(mContext.getContentResolver(),
                Settings.System.RIGHT_VERTICAL_BACK_SWIPE_ACTION, 0,
                UserHandle.USER_CURRENT);
    }
}
