package com.yenaly.han1meviewer.logic.filter

import com.yenaly.han1meviewer.logic.model.VideoItemType
import com.yenaly.han1meviewer.logic.prefs.ContentFilterSettings
import com.yenaly.han1meviewer.util.text.toSimplified
import java.text.Normalizer
import java.util.Locale

/**
 * 关键词匹配器：关键词与待匹配文本都会做 NFKC、繁简/日文汉字和大小写归一化。
 * 首版按字面包含匹配，不支持正则。
 */
class KeywordMatcher(keywords: List<String>) {
    private val normalizedKeywords = keywords
        .map(::normalizeForKeywordMatch)
        .filter { it.isNotEmpty() }
        .distinct()

    fun matches(text: String?): Boolean {
        if (text.isNullOrEmpty() || normalizedKeywords.isEmpty()) return false
        val normalizedText = normalizeForKeywordMatch(text)
        return normalizedKeywords.any { normalizedText.contains(it) }
    }

}

fun normalizeForKeywordMatch(text: String): String =
    Normalizer.normalize(text, Normalizer.Form.NFKC)
        .toSimplified()
        .lowercase(Locale.ROOT)
        .trim()

/**
 * 关键词过滤的只读快照。由 [ContentFilterSettings] 派生，设置变化后重新创建。
 */
class ContentFilter private constructor(
    val hideBlocked: Boolean,
    private val matcher: KeywordMatcher?,
    private val filterTitles: Boolean,
    private val filterTags: Boolean,
    private val filterComments: Boolean,
) {
    fun matchesTitle(title: String?): Boolean = filterTitles && matcher?.matches(title) == true

    fun matchingTags(tags: Iterable<String>): List<String> =
        if (!filterTags) emptyList() else tags.filter { matcher?.matches(it) == true }.distinct()

    fun matchesTags(tags: Iterable<String>): Boolean = matchingTags(tags).isNotEmpty()

    fun matchesComment(content: String?): Boolean =
        filterComments && matcher?.matches(content) == true

    companion object {
        fun from(settings: ContentFilterSettings): ContentFilter = ContentFilter(
            hideBlocked = settings.hideBlocked,
            matcher = if (settings.enabled) KeywordMatcher(settings.keywords) else null,
            filterTitles = settings.blockTitles,
            filterTags = settings.blockTags,
            filterComments = settings.blockComments,
        )
    }
}

/** 隐藏模式下直接从列表移除标题命中的视频；模糊模式下保留卡片，由卡片自行绘制遮罩。 */
fun <T : VideoItemType> List<T>.applyKeywordDisplayFilter(filter: ContentFilter): List<T> =
    if (!filter.hideBlocked) this else filterNot { filter.matchesTitle(it.title) }
