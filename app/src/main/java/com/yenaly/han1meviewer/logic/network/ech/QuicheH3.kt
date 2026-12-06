package com.yenaly.han1meviewer.logic.network.ech

import android.util.Log

/**
 * quiche H3（纯 H3，不带 ECH）的 JNI 桥。
 *
 * 分工（2026-12-06 用户定）：quiche 只做 H3，媒体 CDN 本身不支持 ECH，
 * ECH 仍由 Conscrypt 在 H2 路上管；这里不传任何 ech 配置。
 * 底层是 native-h3/ 的 Rust 库（quiche 0.22，libhn1_quiche.so），
 * QUIC 连接按 (host, peer_ip) 在 Rust 侧缓存复用。
 *
 * 约定：
 * - open() 返回 >0 为流句柄，<0 为错误码（见 ERR_*），详情见 [lastError]；
 * - read() 返回 >0 为读到的字节数，0 为流结束，<0 为错误码（见 READ_ERR_*）；
 * - 类名/方法名与 Rust 侧 JNI 符号绑定，禁止混淆（见 proguard-rules.pro）。
 */
object QuicheH3 {
    private const val TAG = "QuicheH3"

    /** open() 错误码（与 native-h3/src/lib.rs 一致）。 */
    const val ERR_INVALID_ARG = -1
    const val ERR_PEER_PARSE = -2
    const val ERR_SOCKET = -3
    const val ERR_HANDSHAKE_TIMEOUT = -4
    const val ERR_HANDSHAKE_FAILED = -5
    const val ERR_H3_SETUP = -6
    const val ERR_SEND_REQUEST = -7
    const val ERR_HEADERS_TIMEOUT = -8
    const val ERR_HTTP_STATUS = -9
    const val ERR_STREAM = -10
    const val ERR_CA = -11
    const val ERR_CONFIG = -12

    /** read() 错误码（与 native-h3/src/lib.rs 一致）。 */
    const val READ_ERR_INVALID_HANDLE = -1
    const val READ_ERR_STREAM = -2
    const val READ_ERR_TIMEOUT = -3
    const val READ_ERR_CONN_LOST = -4

    @Volatile
    private var loaded = false

    @Volatile
    private var loadFailed = false

    /** 尝试加载 libhn1_quiche.so；失败返回 false（调用方回落 H2）。只试一次。 */
    fun ensureLoaded(): Boolean {
        if (loaded) return true
        if (loadFailed) return false
        synchronized(this) {
            if (loaded) return true
            if (loadFailed) return false
            return try {
                System.loadLibrary("hn1_quiche")
                loaded = true
                Log.i(TAG, "libhn1_quiche loaded")
                true
            } catch (e: Throwable) {
                Log.w(TAG, "libhn1_quiche load failed", e)
                loadFailed = true
                false
            }
        }
    }

    fun openErrorMessage(code: Long): String = when (code.toInt()) {
        ERR_INVALID_ARG -> "invalid argument"
        ERR_PEER_PARSE -> "peer_ip parse failed"
        ERR_SOCKET -> "UDP socket failed"
        ERR_HANDSHAKE_TIMEOUT -> "QUIC handshake timeout 10s"
        ERR_HANDSHAKE_FAILED -> "QUIC handshake failed"
        ERR_H3_SETUP -> "H3 setup failed"
        ERR_SEND_REQUEST -> "H3 send_request failed"
        ERR_HEADERS_TIMEOUT -> "response headers timeout 30s"
        ERR_HTTP_STATUS -> "HTTP status not 2xx"
        ERR_STREAM -> "H3 stream error"
        ERR_CA -> "CA load failed"
        ERR_CONFIG -> "quiche config failed"
        else -> "quiche open error $code"
    }

    fun readErrorMessage(code: Int): String = when (code) {
        READ_ERR_INVALID_HANDLE -> "invalid handle"
        READ_ERR_STREAM -> "H3 stream error"
        READ_ERR_TIMEOUT -> "read timeout 30s"
        READ_ERR_CONN_LOST -> "QUIC connection lost"
        else -> "quiche read error $code"
    }

    @JvmStatic external fun nativeOpen(
        host: String,
        peerIp: String,
        path: String,
        rangeStart: Long,
        rangeEnd: Long,
        referer: String,
        userAgent: String,
    ): Long

    @JvmStatic external fun nativeRead(handle: Long, buffer: ByteArray): Int

    @JvmStatic external fun nativeClose(handle: Long)

    @JvmStatic external fun nativeGetStatus(handle: Long): Int

    @JvmStatic external fun nativeGetContentLength(handle: Long): Long

    @JvmStatic external fun nativeGetContentType(handle: Long): String

    @JvmStatic external fun nativeLastError(): String
}
