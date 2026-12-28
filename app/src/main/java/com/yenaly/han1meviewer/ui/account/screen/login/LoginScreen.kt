package com.yenaly.han1meviewer.ui.account.screen.login

import android.webkit.WebView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.yenaly.han1meviewer.R
import com.yenaly.han1meviewer.ui.component.list.HanimePullToRefreshBox
import com.yenaly.han1meviewer.ui.component.dialog.TextInputDialog
import com.yenaly.han1meviewer.ui.component.dialog.TextInputField
import com.yenaly.han1meviewer.ui.component.appbar.HanimeScaffold
import com.yenaly.han1meviewer.ui.component.preview.ComponentPreview

@Composable
fun LoginScreen(
    isRefreshing: Boolean,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onShowLoginDialog: () -> Unit,
    onOpenManualCookieInput: () -> Unit,
    showLoadError: Boolean = false,
    loadErrorDetail: String? = null,
    onOpenInBrowser: () -> Unit = {},
    onDismissLoadError: () -> Unit = {},
    webViewFactory: () -> WebView,
) {
    val refreshingState = rememberPullToRefreshState()
    HanimeScaffold(
        title = stringResource(R.string.login),
        onBack = onBack,
        floatingActionButton = {
            ExtendedFloatingActionButton(
                text = { Text(stringResource(R.string.manual_input_cookies)) },
                icon = {
                    Icon(
                        imageVector = Icons.Outlined.ContentPaste,
                        contentDescription = null,
                        modifier = Modifier.size(24.dp),
                    )
                },
                onClick = onOpenManualCookieInput,
            )
        },
    ) { paddingValues ->
        HanimePullToRefreshBox(
            isRefreshing = isRefreshing,
            onRefresh = onRefresh,
            state = refreshingState,
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues),
        ) {
            AndroidView(
                factory = { webViewFactory() },
                modifier = Modifier.fillMaxSize(),
            )
            // 主框架加载失败兜底层：系统 WebView 错误页没有应用内出口，
            // 这里提供「重试」（重载本地登录页）与「在浏览器中打开」
            // （Google OAuth 等直连被重置时走系统浏览器/VPN 的正道）。
            // 手动录入 cookies 的 FAB 在此层之下仍可点（浮动按钮层级高于内容）。
            if (showLoadError) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surface),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.padding(horizontal = 32.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.login_failed),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = stringResource(R.string.webview_load_error_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        // 失败的真实域名与步骤（页面本身只显示 127.0.0.1，
                        // 没有这行用户看不出卡在哪一步）。
                        if (!loadErrorDetail.isNullOrBlank()) {
                            Text(
                                text = loadErrorDetail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        FilledTonalButton(onClick = onRefresh) {
                            Icon(
                                imageVector = Icons.Outlined.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = stringResource(R.string.retry),
                                modifier = Modifier.padding(start = 6.dp),
                            )
                        }
                        OutlinedButton(onClick = onOpenInBrowser) {
                            Icon(
                                imageVector = Icons.Outlined.OpenInBrowser,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = stringResource(R.string.open_in_browser_login),
                                modifier = Modifier.padding(start = 6.dp),
                            )
                        }
                        // 关闭错误层回到页面：全屏层不加出口时，页面任何
                        // 元素都点不动（真机反馈「点击什么都没反应」）。
                        TextButton(onClick = onDismissLoadError) {
                            Text(text = stringResource(R.string.back_to_page))
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun LoginDialog(
    isLoggingIn: Boolean,
    onDismiss: () -> Unit,
    onLogin: (username: String, password: String) -> Unit,
) {
    TextInputDialog(
        visible = true,
        title = stringResource(R.string.try_login_here),
        fields = listOf(
            TextInputField(
                label = stringResource(R.string.email),
                keyboardType = KeyboardType.Email,
            ),
            TextInputField(
                label = stringResource(R.string.password),
                isPassword = true,
            ),
        ),
        confirmText = stringResource(R.string.login),
        dismissText = stringResource(R.string.cancel),
        enabled = !isLoggingIn,
        confirmEnabled = { it[0].isNotBlank() && it[1].isNotBlank() },
        onDismiss = onDismiss,
        onConfirm = { onLogin(it[0], it[1]) },
    )
}

@Preview(showBackground = true)
@Composable
fun LoginScreenPreview() {
    val context = LocalContext.current
    ComponentPreview {
        LoginScreen(
            isRefreshing = true,
            onBack = {},
            onRefresh = {},
            onShowLoginDialog = {},
            onOpenManualCookieInput = {},
            webViewFactory = {
                WebView(context).apply {
                }
            }
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun LoginDialogPreview() {
    ComponentPreview {
        LoginDialog(
            isLoggingIn = false,
            onDismiss = {},
            onLogin = { _, _ -> },
        )
    }
}
