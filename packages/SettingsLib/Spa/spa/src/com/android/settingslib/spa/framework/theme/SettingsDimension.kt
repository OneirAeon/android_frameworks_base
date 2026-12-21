/*
 * Copyright (C) 2023 The Android Open Source Project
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

package com.android.settingslib.spa.framework.theme

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.unit.dp

object SettingsDimension {
    val paddingTiny = 2.dp
    // Kept at 4.dp so SettingsCard dismiss icon (24.dp IconButton) retains a 16.dp glyph.
    val paddingSmall = 4.dp
    val paddingLarge = 16.dp
    val paddingExtraLarge = 24.dp

    val itemIconSize = 24.dp
    val itemIconContainerSizeSmall = 40.dp
    val itemIconContainerSize = 72.dp
    val itemPaddingStart = paddingLarge
    val itemPaddingEnd = paddingLarge
    val itemPaddingVertical = 12.dp
    val itemPadding = PaddingValues(
        start = itemPaddingStart,
        top = itemPaddingVertical,
        end = itemPaddingEnd,
        bottom = itemPaddingVertical,
    )
    val textFieldPadding = PaddingValues(
        start = itemPaddingStart,
        end = itemPaddingEnd,
    )
    val menuFieldPadding = PaddingValues(
        start = itemPaddingStart,
        end = itemPaddingEnd,
        bottom = itemPaddingVertical,
    )
    val itemPaddingAround = 8.dp
    val itemDividerHeight = 40.dp

    /** Minimum height for expressive preference rows inside a segmented card. */
    val preferenceMinHeight = 72.dp

    /** Expressive spacing and radius tokens for [com.android.settingslib.spa.widget.ui.Category]. */
    val categoryCornerRadius = 20.dp
    val categoryItemGap = paddingTiny
    val categoryPaddingHorizontal = paddingLarge
    val categoryPaddingVertical = itemPaddingAround
    val categoryTitlePaddingHorizontal = itemPaddingAround
    val categoryTitlePaddingTop = 20.dp
    val categoryTitlePaddingBottom = itemPaddingAround

    val iconLarge = 48.dp

    /** The size when app icon is displayed in list. */
    val appIconItemSize = 32.dp

    /** The size when app icon is displayed in App info page. */
    val appIconInfoSize = iconLarge

    /** The vertical padding for buttons. */
    val buttonPaddingVertical = 12.dp

    /** The [PaddingValues] for buttons. */
    val buttonPadding = PaddingValues(horizontal = itemPaddingEnd, vertical = buttonPaddingVertical)

    /** The horizontal padding for dialog items. */
    val dialogItemPaddingHorizontal = itemPaddingStart

    /** The [PaddingValues] for dialog items. */
    val dialogItemPadding =
        PaddingValues(horizontal = dialogItemPaddingHorizontal, vertical = buttonPaddingVertical)

    /** The sizes info of illustration widget. */
    val illustrationMaxWidth = 412.dp
    val illustrationMaxHeight = 300.dp
    val illustrationPadding = 16.dp
    val illustrationCornerRadius = 28.dp
}
