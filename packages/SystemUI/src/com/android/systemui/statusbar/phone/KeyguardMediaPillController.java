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
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.UserHandle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.View;
import android.widget.ImageView;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.android.systemui.media.controls.domain.pipeline.MediaDataManager;
import com.android.systemui.media.controls.shared.model.MediaData;
import com.android.systemui.media.controls.shared.model.SmartspaceMediaData;
import com.android.systemui.plugins.ActivityStarter;
import com.android.systemui.res.R;

/**
 * Compact expandable bottom lockscreen media pill centered between the left and right
 * shortcut buttons on non-UDFPS devices (such as alioth).
 *
 * - Tap play/pause on the pill to toggle playback directly.
 * - Tap the pill body / album art to expand an inline mini card with seekbar and prev/next.
 * - Tap the expanded header / album art to open the media app.
 * - Zero overhead when disabled or collapsed (seekbar ticker runs only while expanded + playing).
 */
public class KeyguardMediaPillController {

    private static final long ANIM_DURATION_MS = 180L;
    private static final long PROGRESS_UPDATE_MS = 1000L;

    public interface Host {
        boolean isUdfpsEnrolled();
    }

    private final Context mContext;
    private final View mRootView;
    private final View mCollapsedView;
    private final ImageView mArtView;
    private final TextView mTitleView;
    private final TextView mArtistView;
    private final ImageView mToggleView;

    private final View mExpandedCard;
    private final View mExpHeader;
    private final ImageView mExpArtView;
    private final TextView mExpTitleView;
    private final TextView mExpArtistView;
    private final View mExpCollapse;
    private final SeekBar mExpSeekBar;
    private final View mExpPrev;
    private final ImageView mExpToggle;
    private final View mExpNext;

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
    private boolean mExpanded = false;
    private boolean mUserSeeking = false;

    @Nullable private String mCurrentKey = null;
    @Nullable private MediaData mCurrentData = null;

    private final Runnable mProgressTicker = new Runnable() {
        @Override
        public void run() {
            if (!mExpanded || !isShowingAllowed()) {
                return;
            }
            updateSeekBar();
            if (mCurrentData != null && Boolean.TRUE.equals(mCurrentData.isPlaying())) {
                mMainHandler.postDelayed(this, PROGRESS_UPDATE_MS);
            }
        }
    };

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
                        mExpanded = false;
                        stopTicker();
                        updateVisibility();
                    }
                    return;
                }
                mCurrentKey = key;
                mCurrentData = data;
                bindMedia(data);
                updateVisibility();
                if (mExpanded) {
                    syncTicker();
                }
            });
        }

        @Override
        public void onMediaDataRemoved(@NonNull String key) {
            mMainHandler.post(() -> {
                if (key.equals(mCurrentKey)) {
                    mCurrentKey = null;
                    mCurrentData = null;
                    mExpanded = false;
                    stopTicker();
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
            View rootView,
            MediaDataManager mediaDataManager,
            ActivityStarter activityStarter,
            Host host) {
        mContext = context;
        mRootView = rootView;

        mCollapsedView = rootView != null ? rootView.findViewById(R.id.media_pill_collapsed) : null;
        mArtView = rootView != null ? rootView.findViewById(R.id.media_pill_art) : null;
        mTitleView = rootView != null ? rootView.findViewById(R.id.media_pill_title) : null;
        mArtistView = rootView != null ? rootView.findViewById(R.id.media_pill_artist) : null;
        mToggleView = rootView != null ? rootView.findViewById(R.id.media_pill_toggle) : null;

        mExpandedCard = rootView != null ? rootView.findViewById(R.id.media_pill_expanded_card) : null;
        mExpHeader = rootView != null ? rootView.findViewById(R.id.media_exp_header) : null;
        mExpArtView = rootView != null ? rootView.findViewById(R.id.media_exp_art) : null;
        mExpTitleView = rootView != null ? rootView.findViewById(R.id.media_exp_title) : null;
        mExpArtistView = rootView != null ? rootView.findViewById(R.id.media_exp_artist) : null;
        mExpCollapse = rootView != null ? rootView.findViewById(R.id.media_exp_collapse) : null;
        mExpSeekBar = rootView != null ? rootView.findViewById(R.id.media_exp_seekbar) : null;
        mExpPrev = rootView != null ? rootView.findViewById(R.id.media_exp_prev) : null;
        mExpToggle = rootView != null ? rootView.findViewById(R.id.media_exp_toggle) : null;
        mExpNext = rootView != null ? rootView.findViewById(R.id.media_exp_next) : null;

        mMediaDataManager = mediaDataManager;
        mActivityStarter = activityStarter;
        mHost = host;

        if (mCollapsedView != null) {
            mCollapsedView.setOnClickListener(v -> setExpanded(true));
        }
        if (mToggleView != null) {
            mToggleView.setOnClickListener(v -> onTogglePlayPause());
        }
        if (mExpHeader != null) {
            mExpHeader.setOnClickListener(v -> onOpenApp());
        }
        if (mExpCollapse != null) {
            mExpCollapse.setOnClickListener(v -> setExpanded(false));
        }
        if (mExpPrev != null) {
            mExpPrev.setOnClickListener(v -> onSkipPrevious());
        }
        if (mExpToggle != null) {
            mExpToggle.setOnClickListener(v -> onTogglePlayPause());
        }
        if (mExpNext != null) {
            mExpNext.setOnClickListener(v -> onSkipNext());
        }
        if (mExpSeekBar != null) {
            mExpSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {}

                @Override
                public void onStartTrackingTouch(SeekBar seekBar) {
                    mUserSeeking = true;
                }

                @Override
                public void onStopTrackingTouch(SeekBar seekBar) {
                    mUserSeeking = false;
                    seekTo(seekBar.getProgress());
                }
            });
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
                mExpanded = false;
                stopTicker();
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
        if (!isShowingAllowed() && mExpanded) {
            mExpanded = false;
            stopTicker();
        }
        updateVisibility();
    }

    public boolean collapseIfExpanded() {
        if (!mExpanded) return false;
        setExpanded(false);
        return true;
    }

    private void setExpanded(boolean expanded) {
        if (mExpanded == expanded) return;
        mExpanded = expanded;
        syncTicker();
        if (mExpanded) {
            updateSeekBar();
            animateSwap(mCollapsedView, mExpandedCard);
        } else {
            animateSwap(mExpandedCard, mCollapsedView);
        }
    }

    private boolean isShowingAllowed() {
        return mEnabled
                && mOnKeyguard
                && !mDozing
                && !mQsExpanded
                && mPanelVisible
                && mCurrentData != null
                && mCurrentData.getActive()
                && (mHost == null || !mHost.isUdfpsEnrolled());
    }

    private void bindMedia(@NonNull MediaData data) {
        CharSequence song = data.getSong();
        CharSequence titleText = !TextUtils.isEmpty(song) ? song : data.getApp();
        CharSequence artist = data.getArtist();
        Drawable art = loadIcon(data.getArtwork());
        if (art == null) {
            art = loadIcon(data.getAppIcon());
        }
        boolean playing = Boolean.TRUE.equals(data.isPlaying());
        int toggleIcon = playing ? R.drawable.ic_media_pill_pause : R.drawable.ic_media_pill_play;
        String toggleDesc = mContext.getString(playing
                ? R.string.controls_media_button_pause
                : R.string.controls_media_button_play);

        bindTextPair(mTitleView, mArtistView, titleText, artist);
        bindTextPair(mExpTitleView, mExpArtistView, titleText, artist);

        if (mArtView != null) mArtView.setImageDrawable(art);
        if (mExpArtView != null) mExpArtView.setImageDrawable(art);

        if (mToggleView != null) {
            mToggleView.setImageResource(toggleIcon);
            mToggleView.setContentDescription(toggleDesc);
        }
        if (mExpToggle != null) {
            mExpToggle.setImageResource(toggleIcon);
            mExpToggle.setContentDescription(toggleDesc);
        }
    }

    private void bindTextPair(
            @Nullable TextView titleView,
            @Nullable TextView artistView,
            @Nullable CharSequence title,
            @Nullable CharSequence artist) {
        if (titleView != null) {
            titleView.setText(title);
            titleView.setSelected(true);
        }
        if (artistView != null) {
            if (!TextUtils.isEmpty(artist)) {
                artistView.setText(artist);
                artistView.setVisibility(View.VISIBLE);
            } else {
                artistView.setVisibility(View.GONE);
            }
        }
    }

    private void updateVisibility() {
        if (mRootView == null) return;
        boolean shouldShow = isShowingAllowed();

        mRootView.animate().cancel();
        if (shouldShow) {
            if (mExpandedCard != null && mCollapsedView != null) {
                mExpandedCard.setVisibility(mExpanded ? View.VISIBLE : View.GONE);
                mExpandedCard.setAlpha(1f);
                mExpandedCard.setScaleX(1f);
                mExpandedCard.setScaleY(1f);
                mCollapsedView.setVisibility(mExpanded ? View.GONE : View.VISIBLE);
                mCollapsedView.setAlpha(1f);
                mCollapsedView.setScaleX(1f);
                mCollapsedView.setScaleY(1f);
            }
            if (mRootView.getVisibility() != View.VISIBLE) {
                mRootView.setVisibility(View.VISIBLE);
                mRootView.setAlpha(0f);
                mRootView.animate().alpha(1f).setDuration(ANIM_DURATION_MS)
                        .withEndAction(null).start();
            }
        } else if (mRootView.getVisibility() == View.VISIBLE) {
            stopTicker();
            mRootView.animate().alpha(0f).setDuration(ANIM_DURATION_MS)
                    .withEndAction(() -> {
                        if (isShowingAllowed()) return;
                        mRootView.setVisibility(View.GONE);
                        mRootView.setAlpha(1f);
                    }).start();
        }
    }

    private void animateSwap(@Nullable View hide, @Nullable View show) {
        if (hide != null) {
            hide.animate().cancel();
            hide.animate()
                    .alpha(0f)
                    .scaleX(0.92f)
                    .scaleY(0.92f)
                    .setDuration(ANIM_DURATION_MS / 2)
                    .withEndAction(() -> {
                        hide.setVisibility(View.GONE);
                        hide.setAlpha(1f);
                        hide.setScaleX(1f);
                        hide.setScaleY(1f);
                    }).start();
        }
        if (show != null) {
            show.animate().cancel();
            show.setVisibility(View.VISIBLE);
            show.setAlpha(0f);
            show.setScaleX(0.92f);
            show.setScaleY(0.92f);
            show.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(ANIM_DURATION_MS)
                    .withEndAction(null)
                    .start();
        }
    }

    private void syncTicker() {
        stopTicker();
        if (mExpanded && isShowingAllowed() && mCurrentData != null
                && Boolean.TRUE.equals(mCurrentData.isPlaying())) {
            mMainHandler.postDelayed(mProgressTicker, PROGRESS_UPDATE_MS);
        }
    }

    private void stopTicker() {
        mMainHandler.removeCallbacks(mProgressTicker);
    }

    private void updateSeekBar() {
        if (mExpSeekBar == null || mUserSeeking) return;
        MediaController controller = getMediaController();
        if (controller == null) {
            mExpSeekBar.setVisibility(View.GONE);
            return;
        }
        MediaMetadata metadata = controller.getMetadata();
        PlaybackState state = controller.getPlaybackState();
        long duration = metadata != null
                ? metadata.getLong(MediaMetadata.METADATA_KEY_DURATION) : 0L;
        if (duration <= 0L || state == null) {
            mExpSeekBar.setVisibility(View.GONE);
            return;
        }
        long pos = state.getPosition();
        if (state.getState() == PlaybackState.STATE_PLAYING && state.getLastPositionUpdateTime() > 0) {
            long elapsed = SystemClock.elapsedRealtime() - state.getLastPositionUpdateTime();
            pos += (long) (elapsed * state.getPlaybackSpeed());
        }
        pos = Math.max(0L, Math.min(duration, pos));
        mExpSeekBar.setVisibility(View.VISIBLE);
        mExpSeekBar.setMax((int) Math.min(Integer.MAX_VALUE, duration));
        mExpSeekBar.setProgress((int) Math.min(Integer.MAX_VALUE, pos));
    }

    private void onOpenApp() {
        MediaData data = mCurrentData;
        setExpanded(false);
        if (data == null || mActivityStarter == null) return;
        PendingIntent intent = data.getClickIntent();
        if (intent != null) {
            mActivityStarter.postStartActivityDismissingKeyguard(intent);
        }
    }

    @Nullable
    private MediaController getMediaController() {
        if (mCurrentData == null) return null;
        MediaSession.Token token = mCurrentData.getToken();
        if (token == null) return null;
        try {
            return new MediaController(mContext, token);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void onTogglePlayPause() {
        MediaController controller = getMediaController();
        if (controller == null || mCurrentData == null) return;
        try {
            if (Boolean.TRUE.equals(mCurrentData.isPlaying())) {
                controller.getTransportControls().pause();
            } else {
                controller.getTransportControls().play();
            }
        } catch (Throwable ignored) {
        }
    }

    private void onSkipPrevious() {
        MediaController controller = getMediaController();
        if (controller == null) return;
        try {
            controller.getTransportControls().skipToPrevious();
        } catch (Throwable ignored) {
        }
    }

    private void onSkipNext() {
        MediaController controller = getMediaController();
        if (controller == null) return;
        try {
            controller.getTransportControls().skipToNext();
        } catch (Throwable ignored) {
        }
    }

    private void seekTo(long positionMs) {
        MediaController controller = getMediaController();
        if (controller == null) return;
        try {
            controller.getTransportControls().seekTo(positionMs);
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
