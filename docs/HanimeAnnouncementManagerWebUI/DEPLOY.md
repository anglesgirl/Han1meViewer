# 公告管理页安全部署指南

适用于 `docs/HanimeAnnouncementManagerWebUI/HanimeAnnouncementManager.html`（HANi 公告管理页）。

## 1. 先理解安全边界

- 这是**纯静态页面**：任何人拿到 HTML 都能看到源码、Firebase Web 配置和前端校验逻辑。隐藏 URL、改字段名、前端提示都不是权限控制。
- 文件顶部的 `firebaseConfig`（`apiKey`、`databaseURL` 等）是公开的客户端配置，**不是管理员密码**。管理员密码、`serviceAccountKey.json` 不能写进页面、仓库或服务器公开目录。
- 真正保护数据的是 **Firebase Authentication + Realtime Database 安全规则**：管理员登录后拿到带 `isAdmin: true` 的 ID token 才能写 `announcements`。
- App 端（`AnnouncementRepo`）不登录 Firebase Auth，直接匿名读取 `announcements`。因此 **`announcements` 的读规则必须保持可读**，否则用户端公告会消失。注意这也意味着未启用的公告数据同样可以被读到；若需要保密草稿，必须先改造数据拆分/后端，不能只把 `.read` 设为 `false`。

## 2. 部署前先锁好 Firebase

### 2.1 管理员账号与 `isAdmin` 声明

1. 在 Firebase 控制台启用 **Authentication → Sign-in method → 邮箱/密码**，创建一个专用管理员账号，使用强随机密码并妥善保存。
2. 在**自己的电脑**上运行 `PermitAdmin.py`（填入该账号的 UID），把 `isAdmin: true` 写入自定义声明。运行需要 `serviceAccountKey.json`，该文件绝不能上传到服务器或提交到仓库。
3. 授权后重新登录管理页，在浏览器控制台确认声明：

   ```js
   firebase.auth().currentUser.getIdTokenResult().then((r) => console.log(r.claims))
   ```

   应能看到 `isAdmin: true`。管理页顶部的“未检测到 isAdmin”横幅只是提示，权限最终由数据库规则决定。

### 2.2 Realtime Database 规则（必须）

在 **Realtime Database → Rules** 中把 `announcements` 的写权限收紧为管理员。若现有规则里还有其他节点，**只合并 `announcements` 这一段，不要覆盖其余内容**：

```json
{
  "rules": {
    "announcements": {
      ".read": true,
      ".write": "auth != null && auth.token.isAdmin === true"
    }
  }
}
```

为什么这样写：

- `.read: true`：App 端匿名读取公告，必须放行。
- `.write` 只认带 `isAdmin` 声明的账号。**不要**使用 `.write: true`、`.write: "auth != null"` 或基于前端的判断：邮箱/密码登录开启后，任何人都可能用公开的 Web API key 调注册接口创建一个“已登录但没有 `isAdmin`”的普通账号，`auth != null` 不是管理员边界。
- 线上若发现原本是测试模式（`".read": true, ".write": true`），第一件事就是改掉它。

### 2.3 用 Rules Playground 验收

发布规则后，在控制台的 Rules Playground（或模拟器）验证下面四种情况：

| 场景 | 期望 |
|:---|:---|
| 未登录，写 `announcements/x` | 拒绝 |
| 普通账号（没有 `isAdmin` 声明）写入 | 拒绝 |
| `isAdmin` 管理员新增 / 编辑 / 启停 / 删除 | 允许 |
| 未登录读取 `announcements`（App 的行为） | 允许 |

### 2.4 其他 Firebase 侧加固（推荐）

- **Authorized domains**：只保留实际使用的域名，删除不用的测试域名；自定义域名记得加进去。
- **API key 限制**：在 Google Cloud Console 给 Web API key 设置 HTTP referrer 与 API 限制（只开放 Firebase 所需 API）。这只能减少滥用，**不能替代安全规则**。
- **禁用不需要的登录方式**；管理员账号数量保持最少，离职/换人后及时收回 `isAdmin` 声明并重置密码。
- 有余力可再启用 Identity Platform MFA / App Check（需要额外配置，当前页面未接入 App Check SDK）。
- 修改规则前先在控制台导出一份 `announcements` 数据备份。

## 3. 选择部署方式

### 方案 A：Firebase Hosting（推荐，最省事）

同属一个 Firebase 项目，自动 HTTPS/CDN，无需自己维护服务器。

1. 新建一个**只放静态文件**的发布目录（例如 `site/`），把管理页复制为 `site/index.html`。不要复制 `PermitAdmin.py`、`serviceAccountKey.json` 或其他文档。
2. 在项目根目录初始化并部署（示例，具体以 `firebase init hosting` 的交互结果为准）：

   ```bash
   firebase init hosting      # 选择对应项目，public 目录填 site
   firebase deploy --only hosting
   ```

3. 如在自定义域名上访问，到 **Authentication → Settings → Authorized domains** 添加该域名。`.web.app` / `.firebaseapp.com` 通常已自动可用。

可选的防缓存与安全响应头（`firebase.json`）：

```json
{
  "hosting": {
    "public": "site",
    "ignore": ["firebase.json", "**/.*", "**/node_modules/**"],
    "headers": [
      {
        "source": "**",
        "headers": [
          { "key": "Cache-Control", "value": "no-cache, max-age=0, must-revalidate" },
          { "key": "X-Content-Type-Options", "value": "nosniff" },
          { "key": "X-Frame-Options", "value": "DENY" },
          { "key": "Referrer-Policy", "value": "no-referrer" },
          { "key": "Permissions-Policy", "value": "camera=(), microphone=(), geolocation=()" }
        ]
      }
    ]
  }
}
```

### 方案 B：自己的服务器（Nginx 等）

1. 服务器目录（如 `/var/www/announcement-admin/`）里**只放一个 `index.html`**，不要放整个 `docs/`，更不要放 `.git`、备份文件和任何密钥。
2. 配好 HTTPS（Let's Encrypt / 云厂商证书 / 网关 TLS 终止），HTTP 自动跳转 HTTPS。
3. 建议在 Firebase 登录之外再加一道门：Cloudflare Access、VPN、IP 白名单或反向代理的 Basic Auth（都必须走 HTTPS）。

Nginx 参考片段（证书配置省略）：

```nginx
server {
    listen 443 ssl;
    server_name admin.example.com;
    root /var/www/announcement-admin;  # 目录里只有 index.html
    index index.html;
    autoindex off;

    add_header X-Content-Type-Options nosniff always;
    add_header X-Frame-Options DENY always;
    add_header Referrer-Policy no-referrer always;
    add_header Cache-Control "no-store" always;

    # 可选：再叠一层 Basic Auth
    # auth_basic "HANi admin";
    # auth_basic_user_file /etc/nginx/announcement-admin.htpasswd;

    location / {
        try_files $uri $uri/ =404;
    }
}
```

其他注意：

- 用 `scp` / `rsync` / CI 部署。若 `serviceAccountKey.json` 曾误传到公开目录，立刻去 Google Cloud 停用并轮换该服务账号密钥，同时检查 Realtime Database 是否被写入异常。
- 如果希望修复能及时生效，设置 `Cache-Control: no-cache` / `no-store`，避免再次遇到旧页面缓存问题。
- HTTPS 页面里只使用 `https://` 的图片链接（HTTP 图片会被浏览器当作混合内容拦截），虽然编辑器的校验兼容 `http(s)`。
- 可选 CSP：本页使用内联脚本/样式并加载 `https://www.gstatic.com` 的 Firebase SDK；如需启用 CSP，先用 `Content-Security-Policy-Report-Only` 观察放行情况（至少允许 gstatic、`*.googleapis.com`、`*.firebaseio.com`/`*.firebasedatabase.app` 及其 WebSocket），确认登录、实时同步、图片预览都正常后再强制。

### 方案 C：SSH 隧道（零公网入口，最稳妥）

如果服务器只能通过 SSH 私钥登录，可以把管理页做成**仅监听 `127.0.0.1`** 的站点，再通过 SSH 本地端口转发访问：不新增任何公网监听端口，也不需要域名和 TLS 证书，传输由 SSH 加密。

Windows Server（IIS）示例：

1. 目录（如 `C:\inetpub\hani-announcement`）里只放 `index.html` 和一个只含默认文档 / 缓存 / 安全响应头的 `web.config`（不要复制 `PermitAdmin.py`、密钥或其他文档）。
2. 新建独立应用池与站点，绑定 **`127.0.0.1:18080`**（不要用 `*:18080` 或 `0.0.0.0:18080`）。
3. 为 18080 增加 Windows 防火墙**入站阻止**规则作为额外保险；绑定已经是回环地址时，经 SSH 隧道的访问不受影响（改完要实测）。
4. 在管理员自己的电脑上保持隧道进程运行：

   ```bash
   ssh -N -L 18080:127.0.0.1:18080 -p <SSH端口> -i <私钥路径> administrator@<服务器IP>
   ```

   若 `~/.ssh/config` 里已配置别名（如 `myserver`），直接：

   ```bash
   ssh -N -L 18080:127.0.0.1:18080 myserver
   ```

   然后浏览器访问 `http://localhost:18080/`。本机 18080 被占用时，改本地端口即可：`-L 18081:127.0.0.1:18080` → 访问 `http://localhost:18081/`。
5. 验证：从公网请求 `http://<服务器IP>:18080/` 不应拿到页面；隧道内应返回 200。IIS 绑定只有回环地址时，非回环请求会被 HTTP.sys 以 400 Invalid Hostname 拒绝。
6. 如果 Firebase 控制台里删过默认的 `localhost`，到 Authentication → Settings → Authorized domains 把它加回来（邮箱/密码登录通常不需要额外配置）。

注意：这只是把“页面访问入口”收进了 SSH；**数据权限仍然由第 2 节的 Firebase Auth 与数据库规则负责**。

## 4. 上线验收清单

- [ ] Rules Playground：未登录 / 无 `isAdmin` 的账号写入均被拒绝，`isAdmin` 账号可增删改查。
- [ ] 未登录读取 `announcements` 成功；App 端公告能正常加载。
- [ ] 公网 HTTPS 部署：`https://` 访问正常，HTTP 会自动跳转，证书有效；SSH 隧道部署：公网访问不到管理页，隧道内访问正常。
- [ ] 管理页能登录；顶栏没有 `isAdmin` 警告；新增 / 编辑 / 启停 / 删除后 App 端能看到变化。
- [ ] 退出登录后无法写入（可在控制台尝试 `firebase.database().ref('announcements/__probe').set(1)`，应返回 `PERMISSION_DENIED`）。
- [ ] 直接访问 `/serviceAccountKey.json`、`/PermitAdmin.py`、`/.git/config` 返回 404/403（前两个本来就不该上传）。
- [ ] `curl -I https://你的域名/` 能看到预期安全头；页面不再被旧缓存困扰。
- [ ] 部署目录里没有密码、私钥、备份文件；`firebaseConfig` 留在页内是正常的。
