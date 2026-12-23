/*
 * Copyright (C) 2022 The Android Open Source Project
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

package com.android.systemui.volume;

import static android.app.slice.Slice.HINT_ERROR;
import static android.app.slice.SliceItem.FORMAT_SLICE;

import android.content.Context;
import android.net.Uri;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.Observer;
import androidx.recyclerview.widget.RecyclerView;
import androidx.slice.Slice;
import androidx.slice.SliceItem;
import androidx.slice.widget.SliceView;

import com.android.systemui.res.R;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * RecyclerView adapter for Slices in Settings Panels.
 */
public class VolumePanelSlicesAdapter extends
        RecyclerView.Adapter<VolumePanelSlicesAdapter.SliceRowViewHolder> {

    private final List<LiveData<Slice>> mSliceLiveData;
    private final LifecycleOwner mLifecycleOwner;
    private SliceView.OnSliceActionListener mOnSliceActionListener;

    public VolumePanelSlicesAdapter(LifecycleOwner lifecycleOwner,
            Map<Uri, LiveData<Slice>> sliceLiveData) {
        mLifecycleOwner = lifecycleOwner;
        mSliceLiveData = new ArrayList<>(sliceLiveData.values());
    }

    @NonNull
    @Override
    public SliceRowViewHolder onCreateViewHolder(@NonNull ViewGroup viewGroup, int viewType) {
        final Context context = viewGroup.getContext();
        final LayoutInflater inflater = LayoutInflater.from(context);
        View view = inflater.inflate(R.layout.volume_panel_slice_slider_row, viewGroup, false);
        return new SliceRowViewHolder(view);
    }

    @Override
    public void onBindViewHolder(@NonNull SliceRowViewHolder sliceRowViewHolder, int position) {
        sliceRowViewHolder.onBind(mSliceLiveData.get(position), position);
    }

    @Override
    public void onViewRecycled(@NonNull SliceRowViewHolder holder) {
        super.onViewRecycled(holder);
        holder.onRecycled();
    }

    @Override
    public int getItemCount() {
        return mSliceLiveData.size();
    }

    @Override
    public int getItemViewType(int position) {
        return position;
    }

    void setOnSliceActionListener(SliceView.OnSliceActionListener listener) {
        mOnSliceActionListener = listener;
    }

    void updateDataSet(ArrayList<LiveData<Slice>> list) {
        mSliceLiveData.clear();
        mSliceLiveData.addAll(list);
        notifyDataSetChanged();
    }

    /**
     * ViewHolder for binding Slices to SliceViews.
     */
    public class SliceRowViewHolder extends RecyclerView.ViewHolder {

        private final SliceView mSliceView;
        private final Observer<Slice> mSliceObserver;
        private LiveData<Slice> mBoundLiveData;
        private int mBoundPosition = RecyclerView.NO_POSITION;
        private boolean mLastValid = false;

        void onRecycled() {
            if (mBoundLiveData != null) {
                mBoundLiveData.removeObserver(mSliceObserver);
                mBoundLiveData = null;
            }
            mBoundPosition = RecyclerView.NO_POSITION;
        }

        public SliceRowViewHolder(View view) {
            super(view);
            mSliceView = view.findViewById(R.id.slice_view);
            mSliceView.setMode(SliceView.MODE_LARGE);
            mSliceView.setShowTitleItems(true);
            mSliceView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            mSliceView.setOnSliceActionListener(mOnSliceActionListener);
            mSliceObserver = slice -> {
                mSliceView.onChanged(slice);
                final boolean isValid = slice != null && isValidSlice(slice);
                if (isValid != mLastValid) {
                    mLastValid = isValid;
                    applySliceVisibilityAndCard(slice, mBoundPosition);
                    if (mBoundPosition != RecyclerView.NO_POSITION) {
                        itemView.post(() -> notifyDataSetChanged());
                    }
                }
            };
        }

        /**
         * Called when the view is displayed.
         */
        public void onBind(LiveData<Slice> sliceLiveData, int position) {
            if (mBoundLiveData != null && mBoundLiveData != sliceLiveData) {
                mBoundLiveData.removeObserver(mSliceObserver);
            }
            mBoundLiveData = sliceLiveData;
            mBoundPosition = position;

            // Do not show the divider above media devices switcher slice per request
            final Slice slice = sliceLiveData.getValue();
            mLastValid = slice != null && isValidSlice(slice);
            applySliceVisibilityAndCard(slice, position);
            sliceLiveData.removeObserver(mSliceObserver);
            sliceLiveData.observe(mLifecycleOwner, mSliceObserver);
        }

        private void applySliceVisibilityAndCard(Slice slice, int position) {
            if (position < 0 || position >= mSliceLiveData.size()) {
                return;
            }
            final RecyclerView.LayoutParams lp =
                    (RecyclerView.LayoutParams) itemView.getLayoutParams();

            // Hides slice which reports with error hint or not contain any slice sub-item.
            if (slice == null || !isValidSlice(slice)) {
                mSliceView.setVisibility(View.GONE);
                itemView.setVisibility(View.GONE);
                itemView.setBackground(null);
                lp.height = 0;
                lp.bottomMargin = 0;
            } else {
                mSliceView.setVisibility(View.VISIBLE);
                itemView.setVisibility(View.VISIBLE);
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                final boolean hasPrev = hasValidSliceInRange(0, position);
                final boolean hasNext = hasValidSliceInRange(position + 1, mSliceLiveData.size());
                final int gap = itemView.getResources().getDimensionPixelSize(
                        R.dimen.cr_m3e_volume_panel_row_gap);
                lp.bottomMargin = hasNext ? gap : 0;
                final int bgRes;
                if (!hasPrev && !hasNext) {
                    bgRes = R.drawable.volume_panel_slice_bg_single;
                } else if (!hasPrev) {
                    bgRes = R.drawable.volume_panel_slice_bg_top;
                } else if (!hasNext) {
                    bgRes = R.drawable.volume_panel_slice_bg_bottom;
                } else {
                    bgRes = R.drawable.volume_panel_slice_bg_middle;
                }
                itemView.setBackgroundResource(bgRes);
            }
            itemView.setLayoutParams(lp);
        }

        private boolean hasValidSliceInRange(int startInclusive, int endExclusive) {
            final int start = Math.max(0, startInclusive);
            final int end = Math.min(endExclusive, mSliceLiveData.size());
            for (int i = start; i < end; i++) {
                final Slice candidate = mSliceLiveData.get(i).getValue();
                if (candidate != null && isValidSlice(candidate)) {
                    return true;
                }
            }
            return false;
        }

        private boolean isValidSlice(Slice slice) {
            if (slice.getHints().contains(HINT_ERROR)) {
                return false;
            }
            for (SliceItem item : slice.getItems()) {
                if (item.getFormat().equals(FORMAT_SLICE)) {
                    return true;
                }
            }
            return false;
        }
    }
}
