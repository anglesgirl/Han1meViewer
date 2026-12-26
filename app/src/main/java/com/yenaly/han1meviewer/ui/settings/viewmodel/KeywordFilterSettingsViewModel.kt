package com.yenaly.han1meviewer.ui.settings.viewmodel

import androidx.lifecycle.ViewModel
import com.yenaly.han1meviewer.logic.filter.normalizeForKeywordMatch
import com.yenaly.han1meviewer.logic.prefs.AppDataStore
import com.yenaly.han1meviewer.logic.prefs.AppSettings
import com.yenaly.han1meviewer.logic.prefs.ContentFilterSettings
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

/** 内容过滤设置页：集中写 [ContentFilterSettings]，页面只负责展示与输入。 */
@HiltViewModel
class KeywordFilterSettingsViewModel @Inject constructor() : ViewModel() {

    val settings: StateFlow<AppSettings> = AppDataStore.settings.state

    private fun update(transform: (ContentFilterSettings) -> ContentFilterSettings) {
        AppDataStore.settings.set { it.copy(contentFilter = transform(it.contentFilter)) }
    }

    fun setEnabled(enabled: Boolean) = update { it.copy(enabled = enabled) }

    fun setHideBlocked(hideBlocked: Boolean) = update { it.copy(hideBlocked = hideBlocked) }

    fun setBlockTitles(blockTitles: Boolean) = update { it.copy(blockTitles = blockTitles) }

    fun setBlockTags(blockTags: Boolean) = update { it.copy(blockTags = blockTags) }

    fun setBlockComments(blockComments: Boolean) = update { it.copy(blockComments = blockComments) }

    /** 支持一次粘贴多行，空行与归一化后重复的关键词会被忽略。 */
    fun addKeywords(input: String) {
        val incoming = input.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (incoming.isEmpty()) return
        AppDataStore.settings.set { settings ->
            val existing = settings.contentFilter.keywords
            val seen = existing.mapTo(mutableSetOf()) { normalizeForKeywordMatch(it) }
            val added = incoming.filter { seen.add(normalizeForKeywordMatch(it)) }
            if (added.isEmpty()) {
                settings
            } else {
                settings.copy(
                    contentFilter = settings.contentFilter.copy(keywords = existing + added)
                )
            }
        }
    }

    fun removeKeyword(keyword: String) = update { filterSettings ->
        filterSettings.copy(keywords = filterSettings.keywords.filterNot { keyword == it })
    }
}
