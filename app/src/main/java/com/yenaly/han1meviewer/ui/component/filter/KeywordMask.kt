package com.yenaly.han1meviewer.ui.component.filter

import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yenaly.han1meviewer.R
import com.yenaly.han1meviewer.logic.filter.ContentFilter
import com.yenaly.han1meviewer.logic.prefs.AppDataStore

/** 读取内容过滤设置并派生当前的关键词过滤快照，设置变化时自动刷新。 */
@Composable
fun rememberContentFilter(): ContentFilter {
    val settings by AppDataStore.settings.state.collectAsStateWithLifecycle()
    return remember(settings.contentFilter) { ContentFilter.from(settings.contentFilter) }
}

/**
 * 命中关键词时的统一遮罩：把底下内容整体模糊后覆盖半透明底色与文案。
 *
 * @param blocked 未命中时原样透传，不增加任何布局层
 * @param message 遮罩上显示的说明
 * @param consumeClicks 是否由遮罩吞掉点击，避免操作被遮住的评论按钮；视频卡片仍可点进已被遮罩的详情页
 */
@Composable
fun KeywordBlockedMask(
    blocked: Boolean,
    message: String,
    modifier: Modifier = Modifier,
    consumeClicks: Boolean = false,
    content: @Composable () -> Unit,
) {
    Box(modifier = modifier) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (blocked) {
                        Modifier
                            .blur(12.dp)
                            .clearAndSetSemantics { }
                    } else {
                        Modifier
                    }
                ),
        ) {
            content()
        }
        if (blocked) {
            val interactionSource = remember { MutableInteractionSource() }
            // Android 12 以下 blur 无效，提高不透明度兜底，避免还能看清原文。
            val scrimAlpha = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) 0.76f else 0.93f
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(MaterialTheme.colorScheme.surface.copy(alpha = scrimAlpha))
                    .then(
                        if (consumeClicks) {
                            Modifier.clickable(
                                interactionSource = interactionSource,
                                indication = null,
                                onClick = {},
                            )
                        } else {
                            Modifier
                        }
                    )
                    .clearAndSetSemantics { contentDescription = message },
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Image(
                        painter = painterResource(R.drawable.h_chan_deny),
                        contentDescription = null,
                        modifier = Modifier.size(44.dp),
                    )
                    Text(
                        text = message,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                    )
                }
            }
        }
    }
}
