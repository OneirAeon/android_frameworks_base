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

import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.os.Handler;
import android.os.Looper;
import android.os.UserHandle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.android.systemui.media.controls.domain.pipeline.MediaDataManager;
import com.android.systemui.media.controls.shared.model.MediaData;
import com.android.systemui.media.controls.shared.model.SmartspaceMediaData;
import com.android.systemui.plugins.ActivityStarter;
import com.android.systemui.res.R;

/**
 * Compact bottom lockscreen media pill centered between the left and right shortcut buttons
 * on non-UDFPS devices (such as alioth). Automatically stays hidden on UDFPS devices or
 * when disabled, with zero listener overhead when turned off.
 */
public class KeyguardMediaPillController {

    private static final long ANIM_DURATION_MS = 180L;

    public interface Host {
        boolean isUdfpsEnrolled();
    }

    private final Context mContext;
    private final View mPillView;
    private final ImageView mArtView;
    private final TextView mTitleView;
    private final TextView mArtistView;
    private final ImageView mToggleView;
    private final MediaDataManager mMediaDataManager;
    private final ActivityStarter mActivityStarter;
    private final Host mHost;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());

    private boolean mEnabled = false;
    private boolean mListenerRegistered = false;
    private boolean mOnKeyguard = false;
    private boolean mDozing = false;
    private boolean mQsExpanded = false;
    private boolean mPanelVisible = false;

    @Nullable private String mCurrentKey = null;
    @Nullable private MediaData mCurrentData = null;

    private final ContentObserver mSettingsObserver = new ContentObserver(mMainHandler) {
        @Override
        public void onChange(boolean selfChange) {
            reloadSetting();
        }
    };

    private final MediaDataManager.Listener mMediaListener = new MediaDataManager.Listener() {
        @Override
        public void onMediaDataLoaded(
                @NonNull String key,
                @Nullable String oldKey,
                @NonNull MediaData data,
                boolean immediately,
                int receivedSmartspaceCardLatency,
                boolean isSsReactivated) {
            mMainHandler.post(() -> {
                if (!data.getActive()) {
                    if (key.equals(mCurrentKey) || (oldKey != null && oldKey.equals(mCurrentKey))) {
                        mCurrentKey = null;
                        mCurrentData = null;
                        updateVisibility();
                    }
                    return;
                }
                mCurrentKey = key;
                mCurrentData = data;
                bindMedia(data);
                updateVisibility();
            });
        }

        @Override
        public void onMediaDataRemoved(@NonNull String key) {
            mMainHandler.post(() -> {
                if (key.equals(mCurrentKey)) {
                    mCurrentKey = null;
                    mCurrentData = null;
                    updateVisibility();
                }
            });
        }

        @Override
        public void onSmartspaceMediaDataLoaded(
                @NonNull String key,
                @NonNull SmartspaceMediaData data,
                boolean shouldPrioritize) {}

        @Override
        public void onSmartspaceMediaDataRemoved(@NonNull String key, boolean immediately) {}
    };

    public KeyguardMediaPillController(
            Context context,
            View pillView,
            MediaDataManager mediaDataManager,
            ActivityStarter activityStarter,
            Host host) {
        mContext = context;
        mPillView = pillView;
        mArtView = pillView != null ? pillView.findViewById(R.id.media_pill_art) : null;
        mTitleView = pillView != null ? pillView.findViewById(R.id.media_pill_title) : null;
        mArtistView = pillView != null ? pillView.findViewById(R.id.media_pill_artist) : null;
        mToggleView = pillView != null ? pillView.findViewById(R.id.media_pill_toggle) : null;
        mMediaDataManager = mediaDataManager;
        mActivityStarter = activityStarter;
        mHost = host;

        if (mPillView != null) {
            mPillView.setOnClickListener(v -> onPillClicked());
        }
        if (mToggleView != null) {
            mToggleView.setOnClickListener(v -> onTogglePlayPause());
        }

        ContentResolver resolver = mContext.getContentResolver();
        resolver.registerContentObserver(
                Settings.System.getUriFor(Settings.System.LOCKSCREEN_MEDIA_PILL),
                false, mSettingsObserver, UserHandle.USER_ALL);
        reloadSetting();
    }

    private void reloadSetting() {
        boolean newEnabled = Settings.System.getIntForUser(
                mContext.getContentResolver(),
                Settings.System.LOCKSCREEN_MEDIA_PILL,
                0, UserHandle.USER_CURRENT) == 1;
        if (mEnabled != newEnabled) {
            mEnabled = newEnabled;
            syncListener();
            if (!mEnabled) {
                mCurrentKey = null;
                mCurrentData = null;
            }
        }
        updateVisibility();
    }

    private void syncListener() {
        if (mMediaDataManager == null) return;
        if (mEnabled && !mListenerRegistered) {
            mMediaDataManager.addListener(mMediaListener);
            mListenerRegistered = true;
        } else if (!mEnabled && mListenerRegistered) {
            mMediaDataManager.removeListener(mMediaListener);
            mListenerRegistered = false;
        }
    }

    public void updateVisibilityState(
            boolean onKeyguard, boolean dozing, boolean qsExpanded, boolean panelVisible) {
        mOnKeyguard = onKeyguard;
        mDozing = dozing;
        mQsExpanded = qsExpanded;
        mPanelVisible = panelVisible;
        updateVisibility();
    }

    private void bindMedia(@NonNull MediaData data) {
        if (mTitleView != null) {
            CharSequence song = data.getSong();
            mTitleView.setText(!TextUtils.isEmpty(song) ? song : data.getApp());
            mTitleView.setSelected(true);
        }
        if (mArtistView != null) {
            CharSequence artist = data.getArtist();
            if (!TextUtils.isEmpty(artist)) {
                mArtistView.setText(artist);
                mArtistView.setVisibility(View.VISIBLE);
            } else {
                mArtistView.setVisibility(View.GONE);
            }
        }
        if (mArtView != null) {
            Drawable art = loadIcon(data.getArtwork());
            if (art == null) {
                art = loadIcon(data.getAppIcon());
            }
            mArtView.setImageDrawable(art);
        }
        if (mToggleView != null) {
            boolean playing = Boolean.TRUE.equals(data.isPlaying());
            mToggleView.setImageResource(playing
                    ? R.drawable.ic_media_pill_pause
                    : R.drawable.ic_media_pill_play);
            mToggleView.setContentDescription(mContext.getString(playing
                    ? R.string.controls_media_button_pause
                    : R.string.controls_media_button_play));
        }
    }

    private void updateVisibility() {
        if (mPillView == null) return;
        boolean shouldShow = mEnabled
                && mOnKeyguard
                && !mDozing
                && !mQsExpanded
                && mPanelVisible
                && mCurrentData != null
                && mCurrentData.getActive()
                && (mHost == null || !mHost.isUdfpsEnrolled());

        mPillView.animate().cancel();
        if (shouldShow) {
            if (mPillView.getVisibility() != View.VISIBLE) {
                mPillView.setVisibility(View.VISIBLE);
                mPillView.setAlpha(0f);
                mPillView.setScaleX(0.92f);
                mPillView.setScaleY(0.92f);
                mPillView.animate()
                        .alpha(1f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(ANIM_DURATION_MS)
                        .withEndAction(null)
                        .start();
            }
        } else if (mPillView.getVisibility() == View.VISIBLE) {
            mPillView.animate()
                    .alpha(0f)
                    .scaleX(0.92f)
                    .scaleY(0.92f)
                    .setDuration(ANIM_DURATION_MS)
                    .withEndAction(() -> {
                        mPillView.setVisibility(View.GONE);
                        mPillView.setAlpha(1f);
                        mPillView.setScaleX(1f);
                        mPillView.setScaleY(1f);
                    })
                    .start();
        }
    }

    private void onPillClicked() {
        if (mCurrentData == null || mActivityStarter == null) return;
        PendingIntent intent = mCurrentData.getClickIntent();
        if (intent != null) {
            mActivityStarter.postStartActivityDismissingKeyguard(intent);
        }
    }

    private void onTogglePlayPause() {
        if (mCurrentData == null) return;
        MediaSession.Token token = mCurrentData.getToken();
        if (token == null) return;
        try {
            MediaController controller = new MediaController(mContext, token);
            if (Boolean.TRUE.equals(mCurrentData.isPlaying())) {
                controller.getTransportControls().pause();
            } else {
                controller.getTransportControls().play();
            }
        } catch (Throwable ignored) {
        }
    }

    @Nullable
    private Drawable loadIcon(@Nullable Icon icon) {
        if (icon == null) return null;
        try {
            return icon.loadDrawable(mContext);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
