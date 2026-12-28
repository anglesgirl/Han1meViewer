package com.yenaly.han1meviewer.ui.player.surface

import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import com.yenaly.han1meviewer.ui.player.HanimePlayerController

/**
 * 可移动的视频渲染 Surface。
 *
 * 返回一个可组合函数（movableContent），在「折叠头部小窗 / 全屏覆盖层 / 平板分栏左栏」
 * 之间移动时复用同一个 [TextureView] 实例，播放不中断——取代旧版 JZVD
 * 把 View 搬到 decorView 的方案。
 *
 * ### SurfaceTexture 保留技巧（自 JZVD 迁移）
 * - [TextureView.SurfaceTextureListener.onSurfaceTextureDestroyed] 返回 `false`，
 *   纹理由本层持有而不释放；
 * - 跨容器移动时系统会回调 `onSurfaceTextureAvailable` 提供新纹理，
 *   此时把旧纹理 `setSurfaceTexture` 塞回去，渲染管线无缝衔接。
 *
 * ### 画面比例（fit，不拉伸、不裁切）
 * 本层不再做 Compose 层缩放（上游 MPV 固定画布方案不适用于 Exo，见
 * [textureRenderTarget] 处注释）。TextureView 尺寸跟随容器（调用方已按
 * 视频比例约束头部/分栏尺寸），ExoPlayer 按视频原始尺寸在 surface 内
 * fit 居中渲染，黑边补齐：横屏 16:9、4:3 按原比例完整显示，竖屏视频
 * 完整显示允许黑边，绝不拉伸变形、绝不裁掉画面。
 *
 * @param controller 播放器控制器，负责把纹理挂载到内核并同步尺寸
 */
@Composable
fun rememberMovablePlayerSurface(
    controller: HanimePlayerController,
): @Composable (Modifier, IntSize?) -> Unit {
    return remember(controller) {
        var savedSurfaceTexture: SurfaceTexture? = null
        movableContentOf { modifier: Modifier, maxRenderSize: IntSize? ->
            Box(modifier = modifier, propagateMinConstraints = true) {
                AndroidView(
                    factory = { context ->
                        TextureView(context).apply {
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {

                                override fun onSurfaceTextureAvailable(
                                    surfaceTexture: SurfaceTexture,
                                    width: Int,
                                    height: Int,
                                ) {
                                    val saved = savedSurfaceTexture
                                    if (saved == null) {
                                        savedSurfaceTexture = surfaceTexture
                                        controller.attachSurfaceTexture(surfaceTexture)
                                    } else if (saved !== surfaceTexture) {
                                        // 跨布局移动后 TextureView 提供了新纹理，
                                        // 换回旧纹理避免画面重建、播放中断。
                                        setSurfaceTexture(saved)
                                    }
                                    controller.onSurfaceSizeChanged(width, height)
                                }

                                override fun onSurfaceTextureSizeChanged(
                                    surfaceTexture: SurfaceTexture,
                                    width: Int,
                                    height: Int,
                                ) {
                                    controller.onSurfaceSizeChanged(width, height)
                                }

                                override fun onSurfaceTextureDestroyed(
                                    surfaceTexture: SurfaceTexture,
                                ): Boolean {
                                    // 返回 false：纹理由本层持有，不随 View detach 释放，
                                    // 重新挂载后可继续使用。
                                    return false
                                }

                                override fun onSurfaceTextureUpdated(
                                    surfaceTexture: SurfaceTexture,
                                ) = Unit
                            }
                        }
                    },
                    // maxRenderSize 仅为兼容上游调用签名保留；Exo 内核不需要
                    // 固定原生画布（那是 MPV 的 android-surface-size 需求），
                    // 故不再据此做缩放/裁剪，尺寸完全跟随容器。
                    modifier = Modifier.textureRenderTarget(maxRenderSize),
                )
            }
        }
    }
}

/**
 * Exo 渲染目标：不做任何缩放与裁剪。
 *
 * 历史背景（根因）：上游 fdce0b6c / 3de162ec 为 MPV 引入固定画布方案
 * （`mpvRenderTarget`，且有 `kernelType != MpvPlayer` 时直接 return 的守卫，
 * 只对 MPV 生效）。合并上游时删除 MPV 内核，守卫被去掉、函数改名
 * `textureRenderTarget` 后无条件套到了 Exo 的 TextureView 上：TextureView
 * 被强制量成窗口大小的固定画布（竖屏下约等于全屏宽×0.6 高），ExoPlayer
 * 默认把视频拉伸填满 surface（VIDEO_SCALING_MODE_SCALE_TO_FIT 只决定
 * 渲染器如何填、并不保持比例），画面被拉到画布比例而变形；折叠/小窗
 * 时画布又大于可见头部区域，超出部分被 clip 裁掉，竖屏表现为切画面。
 *
 * 修复：去掉该层，恢复合并前（ed875a56）行为——TextureView 跟随容器
 * 尺寸，调用方按 videoRatio 约束容器比例，Exo 在 surface 内 fit 居中。
 * [maxRenderSize] 参数保留仅为兼容调用签名，不再使用。
 */
@Composable
private fun Modifier.textureRenderTarget(maxRenderSize: IntSize?): Modifier = this
