package com.yenaly.han1meviewer.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yenaly.han1meviewer.R
import com.yenaly.han1meviewer.ui.component.dialog.TextInputDialog
import com.yenaly.han1meviewer.ui.component.dialog.TextInputField
import com.yenaly.han1meviewer.ui.settings.screen.ContentFilterSettingsScreen
import com.yenaly.han1meviewer.ui.settings.viewmodel.KeywordFilterSettingsViewModel

@Composable
fun ContentFilterSettingsRouteScreen() {
    val viewModel: KeywordFilterSettingsViewModel = hiltViewModel()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    var addDialogVisible by rememberSaveable { mutableStateOf(false) }

    TextInputDialog(
        visible = addDialogVisible,
        title = stringResource(R.string.keyword_filter_add),
        fields = listOf(
            TextInputField(
                label = stringResource(R.string.keyword_filter_input_label),
                placeholder = stringResource(R.string.keyword_filter_input_hint),
                minLines = 2,
                maxChars = 500,
            )
        ),
        confirmText = stringResource(R.string.keyword_filter_add),
        dismissText = stringResource(R.string.cancel),
        onConfirm = { values ->
            viewModel.addKeywords(values.firstOrNull().orEmpty())
            addDialogVisible = false
        },
        onDismiss = { addDialogVisible = false },
        confirmEnabled = { values ->
            values.firstOrNull()?.lines()?.any { it.isNotBlank() } == true
        },
    )

    ContentFilterSettingsScreen(
        state = settings.contentFilter,
        onEnabledChange = viewModel::setEnabled,
        onHideBlockedChange = viewModel::setHideBlocked,
        onBlockTitlesChange = viewModel::setBlockTitles,
        onBlockTagsChange = viewModel::setBlockTags,
        onBlockCommentsChange = viewModel::setBlockComments,
        onAddKeyword = { addDialogVisible = true },
        onRemoveKeyword = viewModel::removeKeyword,
    )
}
