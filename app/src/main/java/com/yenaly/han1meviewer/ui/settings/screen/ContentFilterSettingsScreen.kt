package com.yenaly.han1meviewer.ui.settings.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.yenaly.han1meviewer.R
import com.yenaly.han1meviewer.logic.prefs.ContentFilterSettings
import com.yenaly.han1meviewer.ui.component.list.lazy.LazyColumn
import com.yenaly.han1meviewer.ui.component.settings.SettingNavigationItem
import com.yenaly.han1meviewer.ui.component.settings.SettingSwitchItem
import com.yenaly.han1meviewer.ui.component.settings.SettingsGroupTitle
import com.yenaly.han1meviewer.ui.component.video.TagChipGroup

@Composable
fun ContentFilterSettingsScreen(
    state: ContentFilterSettings,
    onEnabledChange: (Boolean) -> Unit,
    onHideBlockedChange: (Boolean) -> Unit,
    onBlockTitlesChange: (Boolean) -> Unit,
    onBlockTagsChange: (Boolean) -> Unit,
    onBlockCommentsChange: (Boolean) -> Unit,
    onAddKeyword: () -> Unit,
    onRemoveKeyword: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        item {
            SettingSwitchItem(
                title = stringResource(R.string.keyword_filter_enabled_title),
                summary = stringResource(R.string.keyword_filter_enabled_summary),
                checked = state.enabled,
                iconRes = R.drawable.baseline_prohibit_24,
                onCheckedChange = onEnabledChange,
            )
        }
        item {
            SettingSwitchItem(
                title = stringResource(R.string.keyword_filter_hide_title),
                summary = stringResource(R.string.keyword_filter_hide_summary),
                checked = state.hideBlocked,
                enabled = state.enabled,
                iconRes = R.drawable.ic_baseline_mask,
                onCheckedChange = onHideBlockedChange,
            )
        }
        item {
            SettingSwitchItem(
                title = stringResource(R.string.keyword_filter_titles_title),
                summary = stringResource(R.string.keyword_filter_titles_summary),
                checked = state.blockTitles,
                enabled = state.enabled,
                onCheckedChange = onBlockTitlesChange,
            )
        }
        item {
            SettingSwitchItem(
                title = stringResource(R.string.keyword_filter_tags_title),
                summary = stringResource(R.string.keyword_filter_tags_summary),
                checked = state.blockTags,
                enabled = state.enabled,
                onCheckedChange = onBlockTagsChange,
            )
        }
        item {
            SettingSwitchItem(
                title = stringResource(R.string.keyword_filter_comments_title),
                summary = stringResource(R.string.keyword_filter_comments_summary),
                checked = state.blockComments,
                enabled = state.enabled,
                onCheckedChange = onBlockCommentsChange,
            )
        }
        item {
            SettingsGroupTitle(
                stringResource(R.string.keyword_filter_section_title, state.keywords.size)
            )
        }
        if (state.keywords.isEmpty()) {
            item {
                Text(
                    text = stringResource(R.string.keyword_filter_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
        } else {
            item {
                TagChipGroup(
                    tags = state.keywords,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    onTagRemove = onRemoveKeyword,
                )
            }
        }
        item {
            SettingNavigationItem(
                title = stringResource(R.string.keyword_filter_add),
                summary = stringResource(R.string.keyword_filter_add_summary),
                iconRes = R.drawable.baseline_add_24,
                onClick = onAddKeyword,
            )
        }
        item {
            Text(
                text = stringResource(R.string.keyword_filter_scope_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
        }
    }
}
