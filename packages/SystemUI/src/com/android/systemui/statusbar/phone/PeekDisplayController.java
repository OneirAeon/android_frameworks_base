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

import android.app.Notification;
import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.database.ContentObserver;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.UserHandle;
import android.provider.Settings;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;
import android.text.format.DateUtils;
import android.view.MotionEvent;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.android.systemui.plugins.ActivityStarter;
import com.android.systemui.res.R;
import com.android.systemui.statusbar.notification.collection.NotificationEntry;
import com.android.systemui.statusbar.notification.collection.notifcollection.NotifCollectionListener;
import com.android.systemui.statusbar.notification.stack.NotificationStackScrollLayoutController;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Motorola MyUI-style Peek Display (Lockscreen Notification Bubbles) controller (MVP).
 *
 * When enabled on the lockscreen, groups active notifications into monochrome pill icons
 * beneath the large clock. Tapping a pill highlights it with the Monet accent color,
 * shrinks the keyguard clock to SMALL, and expands a single notification preview card.
 *
 * Zero overhead when disabled: collection listener is only registered while enabled.
 */
public class PeekDisplayController {

    private static final int MAX_BUBBLES = 6;
    private static final long ANIM_DURATION_MS = 180L;
    private static final int COLOR_ACTIVE_ICON = 0xFF111318;
    private static final int COLOR_INACTIVE_ICON = 0xF2FFFFFF;

    public interface Host {
        void onPeekClockStateChanged();
    }

    private final Context mContext;
    private final View mContainer;
    private final View mPreviewCard;
    private final ImageView mCardIcon;
    private final TextView mCardMeta;
    private final TextView mCardTitle;
    private final TextView mCardText;
    private final View mCardDismiss;
    private final LinearLayout mPillsRow;
    private final NotificationStackScrollLayoutController mNsslController;
    private final ActivityStarter mActivityStarter;
    private final Host mHost;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());

    private final List<NotificationEntry> mCurrentEntries = new ArrayList<>();
    private final Map<String, List<NotificationEntry>> mGroupedEntries = new LinkedHashMap<>();

    private boolean mEnabled = false;
    private boolean mListenerRegistered = false;
    private boolean mOnKeyguard = false;
    private boolean mDozing = false;
    private boolean mQsExpanded = false;
    private boolean mPanelVisible = false;
    private boolean mAllowPrivateContent = true;

    private String mSelectedPkg = null;
    private NotificationEntry mSelectedEntry = null;
    private float mCardDownX = 0f;
    private boolean mCardDragging = false;

    private final ContentObserver mSettingsObserver = new ContentObserver(mMainHandler) {
        @Override
        public void onChange(boolean selfChange) {
            reloadSettings();
        }
    };

    private final NotifCollectionListener mCollectionListener = new NotifCollectionListener() {
        @Override
        public void onEntryAdded(NotificationEntry entry) {
            scheduleRefresh();
        }

        @Override
        public void onEntryUpdated(NotificationEntry entry) {
            scheduleRefresh();
        }

        @Override
        public void onEntryRemoved(NotificationEntry entry, int reason) {
            scheduleRefresh();
        }
    };

    private final Runnable mRefreshRunnable = this::refresh;

    public PeekDisplayController(
            Context context,
            View container,
            NotificationStackScrollLayoutController nsslController,
            ActivityStarter activityStarter,
            Host host) {
        mContext = context;
        mContainer = container;
        mNsslController = nsslController;
        mActivityStarter = activityStarter;
        mHost = host;

        mPreviewCard = container != null ? container.findViewById(R.id.peek_preview_card) : null;
        mCardIcon = container != null ? container.findViewById(R.id.peek_card_icon) : null;
        mCardMeta = container != null ? container.findViewById(R.id.peek_card_meta) : null;
        mCardTitle = container != null ? container.findViewById(R.id.peek_card_title) : null;
        mCardText = container != null ? container.findViewById(R.id.peek_card_text) : null;
        mCardDismiss = container != null ? container.findViewById(R.id.peek_card_dismiss) : null;
        mPillsRow = container != null ? container.findViewById(R.id.peek_pills_row) : null;

        if (mPreviewCard != null) {
            mPreviewCard.setOnClickListener(v -> onCardClicked());
            mPreviewCard.setOnTouchListener(this::onCardTouch);
        }
        if (mCardDismiss != null) {
            mCardDismiss.setOnClickListener(v -> dismissSelectedEntry());
        }

        ContentResolver resolver = mContext.getContentResolver();
        resolver.registerContentObserver(
                Settings.System.getUriFor(Settings.System.LOCKSCREEN_PEEK_DISPLAY),
                false, mSettingsObserver, UserHandle.USER_ALL);
        resolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.LOCK_SCREEN_ALLOW_PRIVATE_NOTIFICATIONS),
                false, mSettingsObserver, UserHandle.USER_ALL);
        reloadSettings();
    }

    private void reloadSettings() {
        ContentResolver resolver = mContext.getContentResolver();
        boolean newEnabled = Settings.System.getIntForUser(
                resolver, Settings.System.LOCKSCREEN_PEEK_DISPLAY, 0,
                UserHandle.USER_CURRENT) == 1;
        mAllowPrivateContent = Settings.Secure.getIntForUser(
                resolver, Settings.Secure.LOCK_SCREEN_ALLOW_PRIVATE_NOTIFICATIONS, 1,
                UserHandle.USER_CURRENT) == 1;

        if (mEnabled != newEnabled) {
            mEnabled = newEnabled;
            syncListener();
            if (!mEnabled) {
                collapse(/* notifyClock= */ true);
            }
        }
        refresh();
    }

    private void syncListener() {
        if (mEnabled && !mListenerRegistered) {
            mNsslController.addPeekCollectionListener(mCollectionListener);
            mListenerRegistered = true;
        } else if (!mEnabled && mListenerRegistered) {
            mNsslController.removePeekCollectionListener(mCollectionListener);
            mListenerRegistered = false;
        }
    }

    public void updateVisibilityState(
            boolean onKeyguard, boolean dozing, boolean qsExpanded, boolean panelVisible) {
        boolean changed = mOnKeyguard != onKeyguard
                || mDozing != dozing
                || mQsExpanded != qsExpanded
                || mPanelVisible != panelVisible;
        mOnKeyguard = onKeyguard;
        mDozing = dozing;
        mQsExpanded = qsExpanded;
        mPanelVisible = panelVisible;

        if (!isPeekActiveOnKeyguard() && mSelectedPkg != null) {
            mSelectedPkg = null;
            mSelectedEntry = null;
            hidePreviewCard(/* animate= */ false);
        }
        if (changed) {
            refresh();
        }
    }

    public boolean isEnabled() {
        return mEnabled;
    }

    public boolean isPeekActiveOnKeyguard() {
        return mEnabled && mOnKeyguard && !mDozing && !mQsExpanded && mPanelVisible;
    }

    public boolean isExpanded() {
        return isPeekActiveOnKeyguard() && mSelectedPkg != null && mSelectedEntry != null;
    }

    public void collapse(boolean notifyClock) {
        if (mSelectedPkg == null && mSelectedEntry == null) {
            return;
        }
        mSelectedPkg = null;
        mSelectedEntry = null;
        hidePreviewCard(/* animate= */ true);
        rebuildPills();
        if (notifyClock && mHost != null) {
            mHost.onPeekClockStateChanged();
        }
    }

    private void scheduleRefresh() {
        if (!mEnabled) return;
        mMainHandler.removeCallbacks(mRefreshRunnable);
        mMainHandler.post(mRefreshRunnable);
    }

    private void refresh() {
        if (mContainer == null || mPillsRow == null) return;

        final boolean active = isPeekActiveOnKeyguard();

        if (!active) {
            mNsslController.setPeekHideRows(false);
            mContainer.setVisibility(View.GONE);
            hidePreviewCard(/* animate= */ false);
            return;
        }

        mCurrentEntries.clear();
        mCurrentEntries.addAll(mNsslController.getPeekVisibleEntries());
        mCurrentEntries.sort(Comparator.comparingLong(
                (NotificationEntry e) -> e.getSbn().getPostTime()).reversed());

        mGroupedEntries.clear();
        for (NotificationEntry entry : mCurrentEntries) {
            String pkg = entry.getSbn().getPackageName();
            if (TextUtils.isEmpty(pkg)) continue;
            List<NotificationEntry> list = mGroupedEntries.get(pkg);
            if (list == null) {
                if (mGroupedEntries.size() >= MAX_BUBBLES) continue;
                list = new ArrayList<>();
                mGroupedEntries.put(pkg, list);
            }
            list.add(entry);
        }

        if (mGroupedEntries.isEmpty()) {
            mNsslController.setPeekHideRows(false);
            boolean wasExpanded = mSelectedPkg != null;
            mSelectedPkg = null;
            mSelectedEntry = null;
            hidePreviewCard(/* animate= */ false);
            mContainer.setVisibility(View.GONE);
            if (wasExpanded && mHost != null) {
                mHost.onPeekClockStateChanged();
            }
            return;
        }

        mNsslController.setPeekHideRows(true);
        mContainer.setVisibility(View.VISIBLE);

        if (mSelectedPkg != null) {
            List<NotificationEntry> group = mGroupedEntries.get(mSelectedPkg);
            if (group == null || group.isEmpty()) {
                mSelectedPkg = null;
                mSelectedEntry = null;
                hidePreviewCard(/* animate= */ true);
                if (mHost != null) {
                    mHost.onPeekClockStateChanged();
                }
            } else {
                mSelectedEntry = group.get(0);
                bindPreviewCard(mSelectedPkg, group, /* animate= */ false);
            }
        } else {
            hidePreviewCard(/* animate= */ false);
        }

        rebuildPills();
    }

    private void rebuildPills() {
        if (mPillsRow == null) return;
        mPillsRow.removeAllViews();

        final float density = mContext.getResources().getDisplayMetrics().density;
        final int sizePx = Math.round(34 * density);
        final int gapPx = Math.round(8 * density);
        final int padPx = Math.round(8 * density);

        int idx = 0;
        for (Map.Entry<String, List<NotificationEntry>> mapEntry : mGroupedEntries.entrySet()) {
            final String pkg = mapEntry.getKey();
            final List<NotificationEntry> group = mapEntry.getValue();
            if (group.isEmpty()) continue;

            final boolean selected = pkg.equals(mSelectedPkg);
            final ImageView pill = new ImageView(mContext);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(sizePx, sizePx);
            if (idx > 0) lp.setMarginStart(gapPx);
            pill.setLayoutParams(lp);
            pill.setPadding(padPx, padPx, padPx, padPx);
            pill.setScaleType(ImageView.ScaleType.FIT_CENTER);
            pill.setBackgroundResource(selected
                    ? R.drawable.peek_pill_bg_active
                    : R.drawable.peek_pill_bg_inactive);
            pill.setImageDrawable(loadSmallIcon(group.get(0)));
            pill.setImageTintList(ColorStateList.valueOf(
                    selected ? COLOR_ACTIVE_ICON : COLOR_INACTIVE_ICON));
            pill.setContentDescription(loadAppName(pkg));
            pill.setOnClickListener(v -> onPillClicked(pkg));
            mPillsRow.addView(pill);
            idx++;
        }
    }

    private void onPillClicked(String pkg) {
        if (pkg.equals(mSelectedPkg)) {
            collapse(/* notifyClock= */ true);
            return;
        }
        List<NotificationEntry> group = mGroupedEntries.get(pkg);
        if (group == null || group.isEmpty()) return;

        boolean wasExpanded = mSelectedPkg != null;
        mSelectedPkg = pkg;
        mSelectedEntry = group.get(0);
        bindPreviewCard(pkg, group, /* animate= */ true);
        rebuildPills();
        if (!wasExpanded && mHost != null) {
            mHost.onPeekClockStateChanged();
        }
    }

    private void bindPreviewCard(
            String pkg, List<NotificationEntry> group, boolean animate) {
        if (mPreviewCard == null || group.isEmpty()) return;
        NotificationEntry entry = group.get(0);
        StatusBarNotification sbn = entry.getSbn();
        Notification notif = sbn.getNotification();
        Bundle extras = notif.extras;

        if (mCardIcon != null) {
            mCardIcon.setImageDrawable(loadSmallIcon(entry));
        }

        CharSequence relTime = DateUtils.getRelativeTimeSpanString(
                sbn.getPostTime(), System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS,
                DateUtils.FORMAT_ABBREV_RELATIVE);
        if (mCardMeta != null) {
            mCardMeta.setText(loadAppName(pkg) + " · " + relTime);
        }

        boolean sensitive = !mAllowPrivateContent
                || notif.visibility == Notification.VISIBILITY_PRIVATE
                || notif.visibility == Notification.VISIBILITY_SECRET;

        if (sensitive) {
            int count = group.size();
            if (mCardTitle != null) {
                mCardTitle.setText(count > 1
                        ? count + " new notifications"
                        : "New notification");
            }
            if (mCardText != null) {
                mCardText.setVisibility(View.GONE);
            }
        } else {
            CharSequence title = extras != null
                    ? extras.getCharSequence(Notification.EXTRA_TITLE) : null;
            CharSequence text = extras != null
                    ? extras.getCharSequence(Notification.EXTRA_TEXT) : null;
            if (TextUtils.isEmpty(title)) {
                title = loadAppName(pkg);
            }
            if (mCardTitle != null) {
                mCardTitle.setText(title);
            }
            if (mCardText != null) {
                if (!TextUtils.isEmpty(text)) {
                    mCardText.setText(text);
                    mCardText.setVisibility(View.VISIBLE);
                } else if (group.size() > 1) {
                    mCardText.setText(group.size() + " notifications");
                    mCardText.setVisibility(View.VISIBLE);
                } else {
                    mCardText.setVisibility(View.GONE);
                }
            }
        }

        mPreviewCard.animate().cancel();
        mPreviewCard.setTranslationX(0f);
        if (animate || mPreviewCard.getVisibility() != View.VISIBLE) {
            mPreviewCard.setVisibility(View.VISIBLE);
            mPreviewCard.setAlpha(0f);
            mPreviewCard.setScaleX(0.94f);
            mPreviewCard.setScaleY(0.94f);
            mPreviewCard.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(ANIM_DURATION_MS)
                    .withEndAction(null)
                    .start();
        } else {
            mPreviewCard.setAlpha(1f);
            mPreviewCard.setScaleX(1f);
            mPreviewCard.setScaleY(1f);
        }
    }

    private void hidePreviewCard(boolean animate) {
        if (mPreviewCard == null) return;
        mPreviewCard.animate().cancel();
        mPreviewCard.setTranslationX(0f);
        if (!animate || mPreviewCard.getVisibility() != View.VISIBLE) {
            mPreviewCard.setVisibility(View.GONE);
            mPreviewCard.setAlpha(1f);
            mPreviewCard.setScaleX(1f);
            mPreviewCard.setScaleY(1f);
            return;
        }
        mPreviewCard.animate()
                .alpha(0f)
                .scaleX(0.94f)
                .scaleY(0.94f)
                .setDuration(ANIM_DURATION_MS)
                .withEndAction(() -> {
                    if (mSelectedPkg != null) return;
                    mPreviewCard.setVisibility(View.GONE);
                    mPreviewCard.setAlpha(1f);
                    mPreviewCard.setScaleX(1f);
                    mPreviewCard.setScaleY(1f);
                })
                .start();
    }

    private void onCardClicked() {
        NotificationEntry entry = mSelectedEntry;
        collapse(/* notifyClock= */ true);
        if (entry == null) return;
        PendingIntent intent = entry.getSbn().getNotification().contentIntent;
        if (intent != null && mActivityStarter != null) {
            mActivityStarter.postStartActivityDismissingKeyguard(intent);
        }
    }

    private boolean onCardTouch(View v, MotionEvent ev) {
        float dismissThreshold = 72f * mContext.getResources().getDisplayMetrics().density;
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mCardDownX = ev.getRawX();
                mCardDragging = false;
                return false;
            case MotionEvent.ACTION_MOVE:
                float dx = ev.getRawX() - mCardDownX;
                if (Math.abs(dx) > 18f) {
                    mCardDragging = true;
                    v.setTranslationX(dx);
                    v.setAlpha(Math.max(0.25f, 1f - Math.abs(dx) / (dismissThreshold * 2.2f)));
                    return true;
                }
                return false;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (mCardDragging) {
                    float totalDx = ev.getRawX() - mCardDownX;
                    mCardDragging = false;
                    if (Math.abs(totalDx) > dismissThreshold) {
                        dismissSelectedEntry();
                    } else {
                        v.animate().translationX(0f).alpha(1f).setDuration(150).start();
                    }
                    return true;
                }
                return false;
            default:
                return false;
        }
    }

    private void dismissSelectedEntry() {
        NotificationEntry entry = mSelectedEntry;
        if (entry == null) return;
        mNsslController.dismissPeekNotification(entry);
        scheduleRefresh();
    }

    private Drawable loadSmallIcon(NotificationEntry entry) {
        try {
            Icon icon = entry.getSbn().getNotification().getSmallIcon();
            if (icon != null) {
                Drawable d = icon.loadDrawable(mContext);
                if (d != null) return d.mutate();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private String loadAppName(String pkg) {
        try {
            PackageManager pm = mContext.getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence label = pm.getApplicationLabel(ai);
            if (!TextUtils.isEmpty(label)) return label.toString();
        } catch (Throwable ignored) {
        }
        return pkg;
    }

    public void destroy() {
        mMainHandler.removeCallbacks(mRefreshRunnable);
        if (mListenerRegistered) {
            mNsslController.removePeekCollectionListener(mCollectionListener);
            mListenerRegistered = false;
        }
        try {
            mContext.getContentResolver().unregisterContentObserver(mSettingsObserver);
        } catch (Throwable ignored) {
        }
        mNsslController.setPeekHideRows(false);
    }
}
