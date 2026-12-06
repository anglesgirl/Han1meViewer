//! quiche H3 流式客户端（Han1meViewer quiche-h3 测试分支）。
//!
//! 分工（2026-12-06 用户定）：quiche 只做纯 H3，不带 ECH——媒体 CDN
//! （vdownload.hembed.com / 1497203185.rsc.cdn77.org）本身不支持 ECH，
//! ECH 仍由 Conscrypt 在 H2 路上管。这里不传任何 ech 配置。
//!
//! 与 bangumi-ech 的 native-h3 探针不同：那是一次性 `h3_fetch`（整包读进内存返 JSON），
//! 这里是流式客户端，供 ExoPlayer（视频）与 Coil（图片）边下边读：
//! - QUIC 连接按 (host, peer_ip) 缓存复用（上限 4 条），流按需开；
//! - JNI 四口：`open` 建流取响应头（返回句柄）、`read` 增量读 body、
//!   `close` 关流；另有 `getStatus` / `getContentLength` / `getContentType` /
//!   `lastError` 供 Kotlin 层做状态判断与日志；
//! - 超时参照 kathttp3：建连 10 秒、等响应头 30 秒、读 30 秒无数据即报错，
//!   失败一律返回明确错误码，绝不静默挂起。
//!
//! 线程模型：quiche 的 Connection 不是线程安全的，所有 QUIC/H3 操作都在
//! `PooledConn` 的 Mutex 锁内短脉冲完成（pump：发包 → 非阻塞收包 → poll 事件
//! → 再发包），锁外只 sleep；多流并发时靠 5ms 轮询交错推进，不会互相卡死。

use std::collections::{HashMap, VecDeque};
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr, UdpSocket};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::sync::LazyLock;
use std::sync::Mutex;
use std::time::{Duration, Instant};

use quiche::h3::{Config as H3Config, Connection as H3Connection, Header, NameValue};
use rand;

/// 建连超时（握手）。
const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
/// 等响应头超时。
const HEADERS_TIMEOUT: Duration = Duration::from_secs(30);
/// 读：连续无数据超时。
const READ_TIMEOUT: Duration = Duration::from_secs(30);
/// 轮询间隔。
const POLL_INTERVAL: Duration = Duration::from_millis(5);
/// 连接池上限。
const MAX_POOLED_CONNS: usize = 4;
/// Android 系统证书目录（BoringSSL 校验证书用）。
const SYSTEM_CA_DIR: &str = "/system/etc/security/cacerts";

// ---------------------------------------------------------------- 错误码
// open() 返回：>0 句柄；<0 见下。
pub const ERR_INVALID_ARG: i32 = -1;
pub const ERR_PEER_PARSE: i32 = -2;
pub const ERR_SOCKET: i32 = -3;
pub const ERR_HANDSHAKE_TIMEOUT: i32 = -4;
pub const ERR_HANDSHAKE_FAILED: i32 = -5;
pub const ERR_H3_SETUP: i32 = -6;
pub const ERR_SEND_REQUEST: i32 = -7;
pub const ERR_HEADERS_TIMEOUT: i32 = -8;
pub const ERR_HTTP_STATUS: i32 = -9;
pub const ERR_STREAM: i32 = -10;
pub const ERR_CA: i32 = -11;
pub const ERR_CONFIG: i32 = -12;
// read() 返回：>0 字节数；0 流结束；<0 见下。
pub const READ_ERR_INVALID_HANDLE: i32 = -1;
pub const READ_ERR_STREAM: i32 = -2;
pub const READ_ERR_TIMEOUT: i32 = -3;
pub const READ_ERR_CONN_LOST: i32 = -4;

// ---------------------------------------------------------------- 状态

struct StreamState {
    status: u16,
    content_length: i64,
    content_type: String,
    buf: VecDeque<u8>,
    headers_done: bool,
    finished: bool,
    error: Option<String>,
}

impl StreamState {
    fn new() -> Self {
        StreamState {
            status: 0,
            content_length: -1,
            content_type: String::new(),
            buf: VecDeque::new(),
            headers_done: false,
            finished: false,
            error: None,
        }
    }
}

struct PooledConn {
    socket: UdpSocket,
    local_addr: SocketAddr,
    #[allow(dead_code)]
    peer: SocketAddr,
    #[allow(dead_code)]
    host: String,
    conn: quiche::Connection,
    /// H3 连接：握手完成、ALPN "h3" 协商出来之后才建（with_transport 要求握手已完成，
    /// 建连时调必然报 InternalError）。握手前为 None。
    h3: Option<H3Connection>,
    streams: HashMap<u64, StreamState>,
    last_used: Instant,
}

struct Handle {
    conn: Arc<Mutex<PooledConn>>,
    stream_id: u64,
}

static NEXT_HANDLE: AtomicU64 = AtomicU64::new(1);
static HANDLES: LazyLock<Mutex<HashMap<u64, Handle>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));
static POOL: LazyLock<Mutex<HashMap<(String, String), Arc<Mutex<PooledConn>>>>> =
    LazyLock::new(|| Mutex::new(HashMap::new()));
/// 同一时刻只允许一个线程建连/握手（建好后其他线程复用）。
static CREATE_LOCK: Mutex<()> = Mutex::new(());
static LAST_ERROR: Mutex<String> = Mutex::new(String::new());

fn set_last_error(msg: String) {
    if let Ok(mut e) = LAST_ERROR.lock() {
        *e = msg;
    }
}

// ---------------------------------------------------------------- pump

/// 推进一次连接：发包 → 非阻塞收包 → poll H3 事件进流缓冲 → 再发包。
/// 调用方须持有 `PooledConn` 的锁；本函数不阻塞（socket 是非阻塞的）。
fn pump(p: &mut PooledConn) {
    let mut out = [0u8; 65535];
    flush_send(p, &mut out);
    // 收包
    loop {
        match p.socket.recv_from(&mut out) {
            Ok((len, from)) => {
                let info = quiche::RecvInfo {
                    from,
                    to: p.local_addr,
                };
                let _ = p.conn.recv(&mut out[..len], info);
            }
            Err(_) => break,
        }
    }
    // H3 事件：握手完成前 h3 还没建（None），跳过；握手包本身由上面的收发处理。
    if let Some(h3) = &mut p.h3 {
        loop {
            match h3.poll(&mut p.conn) {
                Ok((sid, ev)) => match ev {
                    quiche::h3::Event::Headers { list, .. } => {
                        if let Some(s) = p.streams.get_mut(&sid) {
                            for h in &list {
                                let name =
                                    String::from_utf8_lossy(NameValue::name(h)).to_lowercase();
                                let value =
                                    String::from_utf8_lossy(NameValue::value(h)).to_string();
                                if name == ":status" {
                                    s.status = value.parse().unwrap_or(0);
                                } else if name == "content-length" {
                                    s.content_length = value.parse().unwrap_or(-1);
                                } else if name == "content-type" {
                                    s.content_type =
                                        value.split(';').next().unwrap_or("").trim().to_string();
                                }
                            }
                            s.headers_done = true;
                        }
                    }
                    quiche::h3::Event::Data => {
                        let mut d = vec![0u8; 65535];
                        match h3.recv_body(&mut p.conn, sid, &mut d) {
                            Ok(n) => {
                                if let Some(s) = p.streams.get_mut(&sid) {
                                    s.buf.extend(d[..n].iter().copied());
                                }
                            }
                            Err(quiche::h3::Error::Done) => {}
                            Err(e) => {
                                if let Some(s) = p.streams.get_mut(&sid) {
                                    s.error = Some(format!("recv_body: {:?}", e));
                                }
                            }
                        }
                    }
                    quiche::h3::Event::Finished => {
                        if let Some(s) = p.streams.get_mut(&sid) {
                            s.finished = true;
                        }
                    }
                    quiche::h3::Event::Reset(code) => {
                        if let Some(s) = p.streams.get_mut(&sid) {
                            s.error = Some(format!("stream reset: {}", code));
                            s.finished = true;
                        }
                    }
                    quiche::h3::Event::PriorityUpdate | quiche::h3::Event::GoAway => {}
                },
                Err(quiche::h3::Error::Done) => break,
                Err(e) => {
                    let msg = format!("h3 poll: {:?}", e);
                    for s in p.streams.values_mut() {
                        if !s.finished && s.error.is_none() {
                            s.error = Some(msg.clone());
                        }
                    }
                    break;
                }
            }
        }
    }
    flush_send(p, &mut out);
    p.conn.on_timeout();
    p.last_used = Instant::now();
}

fn flush_send(p: &mut PooledConn, out: &mut [u8; 65535]) {
    loop {
        match p.conn.send(out) {
            Ok((len, info)) => {
                let _ = p.socket.send_to(&out[..len], info.to);
            }
            Err(_) => break,
        }
    }
}

// ---------------------------------------------------------------- 建连

fn create_conn(host: &str, peer: SocketAddr) -> Result<Arc<Mutex<PooledConn>>, (i32, String)> {
    let mut config = quiche::Config::new(quiche::PROTOCOL_VERSION)
        .map_err(|e| (ERR_CONFIG, format!("Config::new: {:?}", e)))?;
    config.verify_peer(true);
    // 证书校验：Android 系统证书目录。directory 版就是为这个场景准备的。
    match config.load_verify_locations_from_directory(SYSTEM_CA_DIR) {
        Ok(()) => {}
        Err(_) => {
            config
                .load_verify_locations_from_file(SYSTEM_CA_DIR)
                .map_err(|e| (ERR_CA, format!("load CA: {:?}", e)))?;
        }
    }
    // ALPN 必须传裸名 h3。
    config
        .set_application_protos(&[b"h3"])
        .map_err(|e| (ERR_CONFIG, format!("alpn: {:?}", e)))?;
    config.set_max_idle_timeout(30_000);
    config.set_max_recv_udp_payload_size(1350);
    // 视频流式传输：连接总预算 32MB、每流 4MB，与旧 kathttp3 的流控对齐。
    config.set_initial_max_data(32 * 1024 * 1024);
    config.set_initial_max_stream_data_bidi_local(4 * 1024 * 1024);
    config.set_initial_max_stream_data_bidi_remote(4 * 1024 * 1024);
    config.set_initial_max_stream_data_uni(1 * 1024 * 1024);
    config.set_initial_max_streams_bidi(100);
    config.set_initial_max_streams_uni(100);
    config.set_disable_active_migration(true);
    config.set_cc_algorithm(quiche::CongestionControlAlgorithm::CUBIC);

    let local = if peer.is_ipv4() {
        SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), 0)
    } else {
        SocketAddr::new(IpAddr::V6(Ipv6Addr::UNSPECIFIED), 0)
    };
    let socket = UdpSocket::bind(local).map_err(|e| (ERR_SOCKET, format!("UDP bind: {}", e)))?;
    socket
        .set_nonblocking(true)
        .map_err(|e| (ERR_SOCKET, format!("UDP nonblock: {}", e)))?;
    socket
        .connect(peer)
        .map_err(|e| (ERR_SOCKET, format!("UDP connect: {}", e)))?;
    let local_addr = socket
        .local_addr()
        .map_err(|e| (ERR_SOCKET, format!("local_addr: {}", e)))?;

    let scid_bytes: [u8; 16] = rand::random();
    let scid = quiche::ConnectionId::from_vec(scid_bytes.to_vec());
    let conn = quiche::connect(Some(host), &scid, local_addr, peer, &mut config)
        .map_err(|e| (ERR_HANDSHAKE_FAILED, format!("quiche::connect: {:?}", e)))?;
    // 注意：这里不能建 H3——H3Connection::with_transport 要求 QUIC 握手已完成、
    // ALPN "h3" 已协商出来；此时握手还没做，调了必然报 InternalError（-6）。
    // H3 在 get_or_create_conn 里握手确认 is_established() 之后再建。
    Ok(Arc::new(Mutex::new(PooledConn {
        socket,
        local_addr,
        peer,
        host: host.to_string(),
        conn,
        h3: None,
        streams: HashMap::new(),
        last_used: Instant::now(),
    })))
}

/// 取复用连接（已建立且未关闭）或新建并握手。握手 10 秒超时。
fn get_or_create_conn(
    key: &(String, String),
    host: &str,
    peer: SocketAddr,
) -> Result<Arc<Mutex<PooledConn>>, (i32, String)> {
    // 快路径：已有可用连接。
    if let Some(existing) = POOL.lock().unwrap().get(key).cloned() {
        let usable = {
            let mut p = existing.lock().unwrap();
            pump(&mut p);
            p.conn.is_established() && !p.conn.is_closed()
        };
        if usable {
            return Ok(existing);
        }
        POOL.lock().unwrap().remove(key);
    }
    // 建连串行化：握手期间其他线程等着，建好后复用。
    let _create_guard = CREATE_LOCK.lock().unwrap();
    // 二次检查：等锁期间可能已有别的线程建好。
    if let Some(existing) = POOL.lock().unwrap().get(key).cloned() {
        let usable = {
            let mut p = existing.lock().unwrap();
            pump(&mut p);
            p.conn.is_established() && !p.conn.is_closed()
        };
        if usable {
            return Ok(existing);
        }
        POOL.lock().unwrap().remove(key);
    }
    let pooled = create_conn(host, peer)?;
    let deadline = Instant::now() + CONNECT_TIMEOUT;
    loop {
        {
            let mut p = pooled.lock().unwrap();
            pump(&mut p);
            if p.conn.is_established() {
                break;
            }
            if let Some(e) = p.conn.peer_error() {
                return Err((ERR_HANDSHAKE_FAILED, format!("peer error: {:?}", e)));
            }
            if p.conn.is_closed() {
                return Err((
                    ERR_HANDSHAKE_FAILED,
                    "connection closed during handshake".to_string(),
                ));
            }
        }
        if Instant::now() >= deadline {
            return Err((ERR_HANDSHAKE_TIMEOUT, "handshake timeout 10s".to_string()));
        }
        std::thread::sleep(POLL_INTERVAL);
    }
    // 握手已完成、ALPN "h3" 已协商，现在才能建 H3 连接；建好再进连接池。
    {
        let mut p = pooled.lock().unwrap();
        let h3_config =
            H3Config::new().map_err(|e| (ERR_H3_SETUP, format!("H3Config: {:?}", e)))?;
        let h3 = H3Connection::with_transport(&mut p.conn, &h3_config)
            .map_err(|e| (ERR_H3_SETUP, format!("H3 with_transport: {:?}", e)))?;
        p.h3 = Some(h3);
    }
    {
        let mut pool = POOL.lock().unwrap();
        if pool.len() >= MAX_POOLED_CONNS {
            if let Some(oldest) = pool
                .iter()
                .min_by_key(|(_, c)| c.lock().unwrap().last_used)
                .map(|(k, _)| k.clone())
            {
                pool.remove(&oldest);
            }
        }
        pool.insert(key.clone(), pooled.clone());
    }
    Ok(pooled)
}

fn cleanup_stream(pooled: &Arc<Mutex<PooledConn>>, stream_id: u64) {
    if let Ok(mut p) = pooled.lock() {
        let _ = p
            .conn
            .stream_shutdown(stream_id, quiche::Shutdown::Read, 0);
        p.streams.remove(&stream_id);
        pump(&mut p);
    }
}

// ---------------------------------------------------------------- open/read/close

fn quiche_open(
    host: &str,
    peer_ip: &str,
    path: &str,
    range_start: i64,
    range_end: i64,
    referer: &str,
    user_agent: &str,
) -> Result<u64, (i32, String)> {
    if host.is_empty() || peer_ip.is_empty() || path.is_empty() {
        return Err((ERR_INVALID_ARG, "empty host/peer_ip/path".to_string()));
    }
    let peer: SocketAddr = format!("{}:443", peer_ip)
        .parse()
        .map_err(|e| (ERR_PEER_PARSE, format!("peer_ip parse: {}", e)))?;
    let key = (host.to_string(), peer_ip.to_string());
    let pooled = get_or_create_conn(&key, host, peer)?;

    let mut hdrs: Vec<Header> = vec![
        Header::new(b":method", b"GET"),
        Header::new(b":scheme", b"https"),
        Header::new(b":authority", host.as_bytes()),
        Header::new(b":path", path.as_bytes()),
        Header::new(b"user-agent", user_agent.as_bytes()),
        Header::new(b"accept", b"*/*"),
    ];
    if range_start >= 0 {
        let range = if range_end >= range_start {
            format!("bytes={}-{}", range_start, range_end)
        } else {
            format!("bytes={}-", range_start)
        };
        hdrs.push(Header::new(b"range", range.as_bytes()));
    }
    if !referer.is_empty() {
        hdrs.push(Header::new(b"referer", referer.as_bytes()));
    }

    let sid = {
        let mut p = pooled.lock().unwrap();
        pump(&mut p);
        // 经 MutexGuard 解构出两个不相交字段的可变借用（直接 p.h3.send_request(&mut p.conn)
        // 会被借用检查器拒绝：两次 &mut *p 借用无法证明不相交）。
        // h3 握手后才建；到这里理论上一定是 Some，None 时报明确错误、不崩。
        let PooledConn { h3, conn, .. } = &mut *p;
        let h3 = match h3.as_mut() {
            Some(h3) => h3,
            None => {
                return Err((
                    ERR_H3_SETUP,
                    "h3 not initialized (handshake not completed)".to_string(),
                ))
            }
        };
        match h3.send_request(conn, &hdrs, true) {
            Ok(id) => id,
            Err(e) => return Err((ERR_SEND_REQUEST, format!("send_request: {:?}", e))),
        }
    };
    {
        let mut p = pooled.lock().unwrap();
        p.streams.insert(sid, StreamState::new());
        pump(&mut p);
    }

    let deadline = Instant::now() + HEADERS_TIMEOUT;
    loop {
        let (done, status, err) = {
            let mut p = pooled.lock().unwrap();
            pump(&mut p);
            match p.streams.get(&sid) {
                Some(s) => (s.headers_done, s.status, s.error.clone()),
                None => (false, 0, Some("stream state lost".to_string())),
            }
        };
        if let Some(e) = err {
            cleanup_stream(&pooled, sid);
            return Err((ERR_STREAM, e));
        }
        if done {
            if (200..300).contains(&status) {
                let handle = NEXT_HANDLE.fetch_add(1, Ordering::SeqCst);
                HANDLES.lock().unwrap().insert(
                    handle,
                    Handle {
                        conn: pooled.clone(),
                        stream_id: sid,
                    },
                );
                return Ok(handle);
            } else {
                cleanup_stream(&pooled, sid);
                return Err((ERR_HTTP_STATUS, format!("HTTP {}", status)));
            }
        }
        if Instant::now() >= deadline {
            cleanup_stream(&pooled, sid);
            return Err((ERR_HEADERS_TIMEOUT, "headers timeout 30s".to_string()));
        }
        std::thread::sleep(POLL_INTERVAL);
    }
}

enum ReadOutcome {
    Data(Vec<u8>),
    Eof,
    Err(i32),
    /// 本轮没数据，继续等（内部哨兵，不出函数）。
    NotReady,
}

fn quiche_read(handle: u64, max_len: usize) -> ReadOutcome {
    let h = match HANDLES.lock().unwrap().get(&handle) {
        Some(h) => Handle {
            conn: h.conn.clone(),
            stream_id: h.stream_id,
        },
        None => return ReadOutcome::Err(READ_ERR_INVALID_HANDLE),
    };
    let deadline = Instant::now() + READ_TIMEOUT;
    loop {
        let outcome = {
            let mut p = h.conn.lock().unwrap();
            pump(&mut p);
            match p.streams.get_mut(&h.stream_id) {
                None => ReadOutcome::Err(READ_ERR_CONN_LOST),
                Some(s) => {
                    if !s.buf.is_empty() {
                        let n = s.buf.len().min(max_len);
                        let data: Vec<u8> = s.buf.drain(..n).collect();
                        ReadOutcome::Data(data)
                    } else if s.error.is_some() {
                        ReadOutcome::Err(READ_ERR_STREAM)
                    } else if s.finished {
                        ReadOutcome::Eof
                    } else if !p.conn.is_established() || p.conn.is_closed() {
                        ReadOutcome::Err(READ_ERR_CONN_LOST)
                    } else {
                        ReadOutcome::NotReady
                    }
                }
            }
        };
        match outcome {
            ReadOutcome::NotReady => {
                if Instant::now() >= deadline {
                    return ReadOutcome::Err(READ_ERR_TIMEOUT);
                }
                std::thread::sleep(POLL_INTERVAL);
            }
            other => return other,
        }
    }
}

fn quiche_close(handle: u64) {
    let h = HANDLES.lock().unwrap().remove(&handle);
    let Some(h) = h else { return };
    // 先把 lock 结果绑到具名变量再解构：if let 直接匹配 h.conn.lock() 时，
    // 借用检查器会把守卫的借用算到 if let 的临时作用域上，报 E0597。
    let Ok(mut p) = h.conn.lock() else { return };
    let _ = p
        .conn
        .stream_shutdown(h.stream_id, quiche::Shutdown::Read, 0);
    p.streams.remove(&h.stream_id);
    pump(&mut p);
}

fn quiche_status(handle: u64) -> i32 {
    let h = match HANDLES.lock().unwrap().get(&handle) {
        Some(h) => Handle {
            conn: h.conn.clone(),
            stream_id: h.stream_id,
        },
        None => return 0,
    };
    let p = h.conn.lock().unwrap();
    p.streams.get(&h.stream_id).map(|s| s.status as i32).unwrap_or(0)
}

fn quiche_content_length(handle: u64) -> i64 {
    let h = match HANDLES.lock().unwrap().get(&handle) {
        Some(h) => Handle {
            conn: h.conn.clone(),
            stream_id: h.stream_id,
        },
        None => return -1,
    };
    let p = h.conn.lock().unwrap();
    p.streams
        .get(&h.stream_id)
        .map(|s| s.content_length)
        .unwrap_or(-1)
}

fn quiche_content_type(handle: u64) -> String {
    let h = match HANDLES.lock().unwrap().get(&handle) {
        Some(h) => Handle {
            conn: h.conn.clone(),
            stream_id: h.stream_id,
        },
        None => return String::new(),
    };
    let p = h.conn.lock().unwrap();
    p.streams
        .get(&h.stream_id)
        .map(|s| s.content_type.clone())
        .unwrap_or_default()
}

// ---------------------------------------------------------------- JNI

mod android_jni {
    use super::*;
    use jni::objects::{JByteArray, JClass, JString};
    use jni::sys::{jint, jlong, jstring};
    use jni::JNIEnv;

    fn jstr(env: &mut JNIEnv, s: &JString) -> String {
        env.get_string(s).map(String::from).unwrap_or_default()
    }

    fn err_str(_env: &mut JNIEnv, code: i32, msg: String) -> jlong {
        set_last_error(msg);
        code as jlong
    }

    #[no_mangle]
    pub extern "system" fn Java_com_yenaly_han1meviewer_logic_network_ech_QuicheH3_nativeOpen(
        mut env: JNIEnv,
        _cls: JClass,
        host: JString,
        peer_ip: JString,
        path: JString,
        range_start: jlong,
        range_end: jlong,
        referer: JString,
        user_agent: JString,
    ) -> jlong {
        let host = jstr(&mut env, &host);
        let peer_ip = jstr(&mut env, &peer_ip);
        let path = jstr(&mut env, &path);
        let referer = jstr(&mut env, &referer);
        let user_agent = jstr(&mut env, &user_agent);
        match quiche_open(
            &host,
            &peer_ip,
            if path.is_empty() { "/" } else { &path },
            range_start,
            range_end,
            &referer,
            &user_agent,
        ) {
            Ok(handle) => handle as jlong,
            Err((code, msg)) => err_str(&mut env, code, msg),
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_yenaly_han1meviewer_logic_network_ech_QuicheH3_nativeRead(
        env: JNIEnv,
        _cls: JClass,
        handle: jlong,
        buf: JByteArray,
    ) -> jint {
        let cap = env.get_array_length(&buf).unwrap_or(0);
        if cap <= 0 {
            return READ_ERR_INVALID_HANDLE;
        }
        match quiche_read(handle as u64, cap as usize) {
            ReadOutcome::Data(bytes) => {
                let signed: Vec<i8> = bytes.iter().map(|b| *b as i8).collect();
                if env.set_byte_array_region(&buf, 0, &signed).is_err() {
                    return READ_ERR_STREAM;
                }
                signed.len() as jint
            }
            ReadOutcome::Eof => 0,
            ReadOutcome::Err(code) => code,
            ReadOutcome::NotReady => READ_ERR_TIMEOUT,
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_yenaly_han1meviewer_logic_network_ech_QuicheH3_nativeClose(
        _env: JNIEnv,
        _cls: JClass,
        handle: jlong,
    ) {
        quiche_close(handle as u64);
    }

    #[no_mangle]
    pub extern "system" fn Java_com_yenaly_han1meviewer_logic_network_ech_QuicheH3_nativeGetStatus(
        _env: JNIEnv,
        _cls: JClass,
        handle: jlong,
    ) -> jint {
        quiche_status(handle as u64)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_yenaly_han1meviewer_logic_network_ech_QuicheH3_nativeGetContentLength(
        _env: JNIEnv,
        _cls: JClass,
        handle: jlong,
    ) -> jlong {
        quiche_content_length(handle as u64)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_yenaly_han1meviewer_logic_network_ech_QuicheH3_nativeGetContentType(
        env: JNIEnv,
        _cls: JClass,
        handle: jlong,
    ) -> jstring {
        let s = quiche_content_type(handle as u64);
        env.new_string(s)
            .map(|v| v.into_raw())
            .unwrap_or(std::ptr::null_mut())
    }

    #[no_mangle]
    pub extern "system" fn Java_com_yenaly_han1meviewer_logic_network_ech_QuicheH3_nativeLastError(
        env: JNIEnv,
        _cls: JClass,
    ) -> jstring {
        let s = LAST_ERROR.lock().map(|e| e.clone()).unwrap_or_default();
        env.new_string(s)
            .map(|v| v.into_raw())
            .unwrap_or(std::ptr::null_mut())
    }
}
