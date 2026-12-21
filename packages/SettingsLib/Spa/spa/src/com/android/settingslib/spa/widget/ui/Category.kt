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

package com.android.settingslib.spa.widget.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.tooling.preview.Preview
import com.android.settingslib.spa.framework.theme.SettingsDimension
import com.android.settingslib.spa.framework.theme.SettingsShape
import com.android.settingslib.spa.framework.theme.SettingsTheme
import com.android.settingslib.spa.widget.preference.Preference
import com.android.settingslib.spa.widget.preference.PreferenceModel

/** Whether the current composable sits inside a segmented M3E [Category] card container. */
internal val LocalIsInCategory = staticCompositionLocalOf { false }

private val LocalIsInCategoryContainer = staticCompositionLocalOf { false }

/**
 * A category title that is placed before a group of similar items.
 */
@Composable
fun CategoryTitle(title: String) {
    val inCategoryContainer = LocalIsInCategoryContainer.current
    val horizontalStart = if (inCategoryContainer) {
        SettingsDimension.categoryTitlePaddingHorizontal
    } else {
        SettingsDimension.itemPaddingStart
    }
    val horizontalEnd = if (inCategoryContainer) {
        SettingsDimension.categoryTitlePaddingHorizontal
    } else {
        SettingsDimension.itemPaddingEnd
    }
    Text(
        text = title,
        modifier = Modifier.padding(
            start = horizontalStart,
            top = SettingsDimension.categoryTitlePaddingTop,
            end = horizontalEnd,
            bottom = SettingsDimension.categoryTitlePaddingBottom,
        ),
        color = SettingsTheme.colorScheme.categoryTitle,
        style = MaterialTheme.typography.labelLarge,
    )
}

/**
 * A container that is used to group similar items. A [Category] displays a [CategoryTitle] and
 * visually groups items into a segmented M3 Expressive card stack.
 */
@Composable
fun Category(
    title: String? = null,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    var hasContent by remember { mutableStateOf(false) }
    Column(
        modifier = if (hasContent) {
            Modifier.padding(
                horizontal = SettingsDimension.categoryPaddingHorizontal,
                vertical = SettingsDimension.categoryPaddingVertical,
            )
        } else {
            Modifier
        },
    ) {
        CompositionLocalProvider(LocalIsInCategoryContainer provides true) {
            if (title != null && hasContent) CategoryTitle(title = title)
        }
        Column(
            modifier = modifier
                .onGloballyPositioned { coordinates ->
                    hasContent = coordinates.size.height > 0
                }
                .fillMaxWidth()
                .clip(SettingsShape.CornerLarge2),
            verticalArrangement = Arrangement.spacedBy(SettingsDimension.categoryItemGap),
            content = {
                CompositionLocalProvider(LocalIsInCategory provides true) {
                    content()
                }
            },
        )
    }
}

@Preview
@Composable
private fun CategoryPreview() {
    SettingsTheme {
        Category(title = "Appearance") {
            Preference(object : PreferenceModel {
                override val title = "Title"
                override val summary = { "Summary" }
            })
            Preference(object : PreferenceModel {
                override val title = "Title"
                override val summary = { "Summary" }
                override val icon = @Composable {
                    SettingsIcon(imageVector = Icons.Outlined.TouchApp)
                }
            })
        }
    }
}
