# 手机协助

![手机协助封面：两部手机由一条浅绿色弧线相连](assets/phone-assist-cover.png)

用一台 Android 手机协助另一台 Android 手机。被协助者生成一次性邀请码，在本机确认整屏共享后，对方才能看到画面；只有被协助者额外授权，才允许单击和单指滑动。两台手机安装同一个 APK，可以在不同网络上使用。

**当前版本：** `0.3.1`　·　**支持系统：** Android 12 及以上　·　**中继协议：** `/v4`

[双机快速开始](#双机快速开始) · [编译与安装](#编译与安装) · [本地中继与内网穿透](#本地中继与内网穿透) · [云服务器部署](#云服务器部署) · [验收](#验收) · [故障排查](#故障排查) · [工作原理](#工作原理)

## 双机快速开始

本项目不提供公共中继。先选择[本地中继与内网穿透](#本地中继与内网穿透)或[云服务器部署](#云服务器部署)，拿到自己的 HTTPS 地址后，再让两台手机安装最新版并填写同一个地址。只填基础地址，例如 `https://relay.example.com`，不加 `/health`、`/phone-assist/health` 或 `/v4`。文档中的 `relay.example.com` 是占位域名，需替换为自己的域名。

1. **被协助端 B：** 允许「手机协助」的通知，点「生成邀请码」。邀请码是 32 字符，只能加入一次；从生成到开始共享的窗口为 2 分钟。点「复制邀请码」或「分享邀请码」，用你信任的渠道把码发给协助者。
2. **协助端 A：** 粘贴邀请码，点「加入协助」。
3. **被协助端 B：** 确认对方身份，点「同意并选择屏幕共享」，在系统弹窗中同意整屏共享。只看画面不需要开无障碍服务。
4. **语音（可选）：** 双方均安装 0.3.0 或更高版本且信令可用时，任一方可点「发起语音」。另一方回到 App 点「接听」。首次发起或接听才请求麦克风权限，双方确认后才开启音频。邀请 30 秒未接听自动取消，建连最多等待 15 秒。通话中可以静音、挂断。0.3.1 可切换听筒和外放，每约 2 秒更新直连/TURN、网络往返时间和近期接收丢包率；「—」表示样本不足。被协助端离开 App 后可用通知静音或挂断，取消静音需回到 App。只传麦克风声音，不采集系统播放音频。
5. **结束：** B 点共享通知或 App 内的「结束共享」；A 也可以点「结束观看」。下一次要重新生成邀请码。

需要协助者操作时，在 **B** 的系统无障碍设置中开启「手机协助 · 远程操控」，并在本次共享前勾选「本次允许对方点击和滑动」。授权后，A 可在预览画面的有效区域点击或单指滑动；黑边不会映射成触控。未勾选的会话只允许观看。

> 首次验收建议使用计算器或设置列表，避免共享个人信息。画面和操控没有双机端到端加密；HTTPS 在云端 Nginx 或本地穿透服务终止，受信任的中继能读取共享画面。

被协助端在协助页、等待接听或授权麦克风时会暂停远程手势，避免远程操作代替本人同意。处理完邀请后回到其他应用即可继续操控。语音失败、拒接或挂断不结束共享；结束共享或退出观看会同步结束通话。

## 编译与安装

准备 **JDK 17**、**Android SDK Platform 35**、**Build-Tools 35.0.0**。可用 Android Studio 打开 [`android/`](android/)，或者配置 `JAVA_HOME` 和 `ANDROID_HOME` 后，从项目根目录在 PowerShell 执行：

```powershell
.\android\gradlew.bat -p android :app:assembleDebug
```

产物为 `android/app/build/outputs/apk/debug/app-debug.apk`。构建输出目录不纳入版本管理。把同一个 APK 安装到两台手机；如果用 ADB，先执行 `adb devices`，再把下面的序列号换成实际值，对两台手机各执行一次：

```powershell
$serial = '替换为设备序列号'
adb -s $serial install -r .\android\app\build\outputs\apk\debug\app-debug.apk
```

已有同签名的旧版可以覆盖安装。若提示签名冲突，请改用原签名构建；卸载后重装会清除 App 保存的中继地址。Android 12 或更高版本若出现「解析软件包时出问题」，先确认传输的是完整的 `.apk` 文件，并用 ADB 查看具体失败原因。

## 本地中继与内网穿透

适合在自己的电脑上试用。准备 Node.js 20 或以上和 `cloudflared`。从项目根目录启动中继：

```powershell
npm.cmd ci --prefix relay
npm.cmd test --prefix relay
node relay/server.mjs
```

另开一个终端检查本机中继，预期返回 `{"ok":true}`：

```powershell
curl.exe -fsS http://127.0.0.1:8787/health
```

本机检查通过后，在第二个终端开启临时 HTTPS 穿透：

```powershell
cloudflared tunnel --url http://127.0.0.1:8787
```

保留两个终端运行。复制 `cloudflared` 打印的 `https://…trycloudflare.com` 地址，用手机浏览器访问该地址加 `/health`。看到 `{"ok":true}` 后，将**不带 `/health` 的基础地址**填入两台手机。Quick Tunnel 的地址是临时的，重开后应把新地址填到两台手机。

macOS 或 Linux 下把示例中的 `npm.cmd` 和 `curl.exe` 分别换成 `npm`、`curl`。也可以使用其他支持 WebSocket 的穿透服务，把可信 HTTPS 地址转发到 `http://127.0.0.1:8787`。手机不要填写电脑上的 HTTP 地址；它只供本机检查和穿透转发。

## 云服务器部署

适合长期使用固定地址。以下以 Debian/Ubuntu 风格的 Linux 服务器为例，使用 Node.js、systemd、Nginx 和 Certbot。其他 Linux 发行版可复用[部署模板](deploy/cloud/)，按实际情况调整 Nginx 的站点配置目录。

### 1. 准备域名和服务器

- 将自己的子域名（下文用 `relay.example.com` 占位）通过 DNS `A` 记录指向服务器的公网 IPv4。模板默认监听 IPv4；没有正确配置 IPv6 时不要添加 `AAAA` 记录。
- 在云安全组及启用的主机防火墙上允许公网访问 **TCP 80 和 443**，供证书验证和 HTTPS 连接使用。Node 只监听 `127.0.0.1:8787`，无需开放公网 `8787`。
- 系统级安装 Node.js 20 或以上和 npm。以下示例假定 Nginx、Certbot 通过系统包安装：

```bash
sudo apt update
sudo apt install nginx certbot
node --version
npm --version
command -v node
```

### 2. 启动 Node 中继

将项目文件放到服务器，进入项目根目录执行：

```bash
sudo install -d -m 0755 /opt/phone-assist/app
sudo install -D -m 0644 relay/voice/signaling.mjs /opt/phone-assist/app/voice/signaling.mjs
sudo install -m 0644 relay/server.mjs relay/package.json relay/package-lock.json /opt/phone-assist/app/
(cd /opt/phone-assist/app && sudo npm ci --omit=dev --ignore-scripts)
sudo install -m 0644 deploy/cloud/phone-assist.service /etc/systemd/system/phone-assist.service
```

[服务模板](deploy/cloud/phone-assist.service)默认用 `/usr/bin/node`。若系统实际路径不同，用 `sudoedit /etc/systemd/system/phone-assist.service` 修改 `ExecStart` 中的 Node 路径；使用服务账号可访问的系统级安装路径，不要使用用户家目录中的 Node。

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now phone-assist
curl -fsS http://127.0.0.1:8787/health
```

看到 `{"ok":true}` 后再配置公网入口。

### 3. 签发证书并启用 HTTPS

先用 [HTTP 模板](deploy/cloud/nginx-http.conf) 接收证书验证请求。把下方变量改成你已经解析到服务器的真实域名。两份模板使用同一个站点文件，签发证书后再用 HTTPS 模板覆盖它：

```bash
RELAY_DOMAIN=relay.example.com   # 替换成自己的真实域名

sudo install -d -m 0755 /var/www/phone-assist-acme
sed "s/relay\.example\.com/$RELAY_DOMAIN/g" deploy/cloud/nginx-http.conf \
  | sudo tee /etc/nginx/sites-available/phone-assist >/dev/null
sudo ln -s /etc/nginx/sites-available/phone-assist /etc/nginx/sites-enabled/phone-assist
sudo nginx -t && sudo systemctl reload nginx

sudo certbot certonly --webroot -w /var/www/phone-assist-acme \
  -d "$RELAY_DOMAIN" --cert-name "$RELAY_DOMAIN"
```

证书签发成功后启用 [HTTPS 模板](deploy/cloud/nginx-https.conf)。它只代理 `/phone-assist/health`、`/voice/v1/signal` 和应用所需的 `/v4` 路由，并将 WebSocket 升级请求转交给中继：

```bash
sed "s/relay\.example\.com/$RELAY_DOMAIN/g" deploy/cloud/nginx-https.conf \
  | sudo tee /etc/nginx/sites-available/phone-assist >/dev/null
sudo nginx -t && sudo systemctl reload nginx
curl -fsS "https://$RELAY_DOMAIN/phone-assist/health"
```

用手机浏览器再次确认公网健康检查返回 `{"ok":true}`，然后把 **`https://你的中继域名`** 填入两台手机，按[双机快速开始](#双机快速开始)完成共享。健康检查通过只代表 HTTPS 可用，WebSocket 需要实际配对验证。

### 4. 检查运行与证书续期

```bash
sudo systemctl status phone-assist --no-pager
sudo journalctl -u phone-assist -n 50 --no-pager
sudo install -D -m 0755 deploy/cloud/reload-nginx.sh \
  /etc/letsencrypt/renewal-hooks/deploy/reload-phone-assist-nginx.sh
sudo certbot renew --dry-run
systemctl list-timers --all | grep -i certbot
```

确认 Certbot 已配置定时续期。续期成功后，钩子会先检查 Nginx 配置再重载，使它使用新证书。更新中继前先在 `relay/` 执行 `npm ci` 和 `npm test`，然后备份应用和锁文件，再替换部署文件、安装依赖并重启 `phone-assist`。重启会清掉现有会话和邀请码，建议等当前共享结束后再操作。

### 语音信令与网络

升级旧站点时，复制新版模板的 `location = /voice/v1/signal` 到同一 HTTPS 站点，执行 `nginx -t` 并重载。语音使用独立 WSS，通过原会话身份校验，每次通话有单独的 `callId`。邀请、接听、拒接、SDP、ICE 和挂断都走该连接。中继不保存音频。画面切到 HTTPS 时语音仍可维持；如果穿透服务完全不支持 WSS，则只能使用画面和操控。

默认通过 WebRTC 直接传音频，双方会交换网络候选地址。先在同一 Wi-Fi 验收。跨网时可用 STUN 辅助直连，直连失败再使用 TURN。双方和中继均为 0.3.1 时，通话中短暂断网会尝试恢复，窗口约 10 秒，每通电话最多重新协商两轮。只要远程协助会话已结束，就不能恢复语音。已有 coturn 可通过中继进程环境变量配置：

| 变量 | 用途 |
| --- | --- |
| `VOICE_STUN` | 例如 `stun:turn.example.com:3478` |
| `VOICE_TURN` | 0.3.1 中继支持逗号分隔的 UDP、TCP 地址，见下例 |
| `VOICE_TURN_SECRET` | 与 coturn REST 认证共享的密钥，仅放在服务器受限环境文件，双方接听后按次签发临时凭据 |
| `VOICE_RELAY_ONLY` | `1` 强制使用 TURN，仅在中继已验证可用时设置 |

#### 云服务器部署 coturn（可选）

以下示例适用于单网卡、固定公网 IPv4 的 Linux 云主机。手机仍填写原来的 HTTPS 地址。TURN 域名应直接解析到服务器公网地址，普通 HTTPS 隧道不能代转这些端口。

1. 安装 coturn，确认 `turnserver` 路径和运行用户与 [服务模板](deploy/cloud/phone-assist-turn.service) 一致。使用模板时避免同时启动发行版默认 coturn 服务。安全组和主机防火墙入站放行 TCP、UDP 3478 和 UDP 49160–49200。
2. 将 [配置模板](deploy/cloud/turnserver.conf.example) 复制到 `/etc/phone-assist/turnserver.conf`，将 `PRIVATE_IP` 替换为网卡 IPv4，`PUBLIC_IP` 替换为云主机公网 IPv4。公网地址直接绑定网卡时用该地址监听并删除 `external-ip` 行。用 `openssl rand -hex 32` 生成随机值替换 `TURN_SECRET`，文件属主设为 `root:coturn`，权限 `640`。仅在服务器保存填好的配置。
3. 创建仅 root 可读的 `/etc/phone-assist/voice.env`（权限 `600`），替换示例域名和密钥。密钥须与上一步相同。

```ini
VOICE_STUN=stun:turn.example.com:3478
VOICE_TURN=turn:turn.example.com:3478?transport=udp,turn:turn.example.com:3478?transport=tcp
VOICE_TURN_SECRET=TURN_SECRET
VOICE_RELAY_ONLY=0
```

4. 将 `phone-assist-turn.service` 复制到 `/etc/systemd/system/`。运行 `systemctl edit phone-assist`，在 `[Service]` 下添加 `EnvironmentFile=/etc/phone-assist/voice.env`。确认没有正在进行的协助，再执行：

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now phone-assist-turn
sudo systemctl restart phone-assist
sudo systemctl is-active phone-assist-turn phone-assist
```

验收时可临时设 `VOICE_RELAY_ONLY=1` 并重启 `phone-assist`，两台手机分别用 Wi-Fi、蜂窝网络通话，确认面板显示 TURN 且双方都能听到声音。测完改回 `0` 并重启中继。若只能直连，检查两份密钥、服务器时钟、地址映射与 UDP 转发端口范围。

## 验收

| 场景 | 操作 | 预期结果 |
| --- | --- | --- |
| 配对与授权 | B 生成邀请码，等 10 秒后让 A 加入；先不批准 | 邀请码仍可使用。A 可以等待，但无画面、不能操作 |
| 只看 | B 不勾操控并同意共享；A 点击或划动预览 | A 可看到画面，B 无触控反应 |
| 点击和滑动 | B 授权操控；A 点计算器的 `7`，再在设置列表画面内单指滑动 | B 出现 `7`，列表能滚动；从预览黑边起手无效 |
| 撤销 | B 在通知栏结束共享，再尝试用旧邀请码加入 | A 退出旧会话，后续操作不下发，旧邀请码不可再用 |
| 中断 | B 锁屏、旋转或 A 退出观看；另测一侧断网 | 共享结束；断网时依赖心跳超时检测，不一定立即显示 |
| 语音与权限 | 双方轮流邀请；测试拒绝权限、拒接、接听、静音、挂断、后台通知 | 未同意不采音，静音对端听不到，挂断释放麦克风；画面和手势继续 |
| 语音隔离 | 断开独立信令，再测试停止共享和旧版混用 | 信令故障只影响语音；共享结束同步挂断，0.3.0 可基础通话但不协商重连，更早版本无语音入口 |
| 语音性能 | 两机同网络播放相同视频，对比 0.2.6 和通话中的 0.3.1，连续运行 20 分钟 | 目标 FPS 降幅不超过 10%，良好网络下语音延迟低于 300 ms，观察内存和通话稳定性 |
| 帧率 | B 播放同一段不含隐私的 60 FPS 动态画面约 30 秒，A 分别用 Wi-Fi、蜂窝网络观看 | 记录连接模式、首帧时间和观看页的实际渲染 FPS；用稳定后的读数判断是否达到 20 FPS |
| 小字清晰度 | B 打开系统设置列表，或播放带字幕的视频，A 观察相同字号的文字 | 文字笔画应更容易辨认；同时记录 A 右上角显示的实际画面尺寸和渲染 FPS |

`0.2.6` 以长边 **640 像素**、目标 **30 FPS** 起步，减少首帧编码和传输压力。链路持续有余量时，画面才升到 720 或 960 像素。遇到拥堵或设备编码跟不上时，优先降低单帧大小，再降低帧率。静止页面更新少，请用动态画面测帧率。

两台手机和中继都更新到 `0.2.6` 后，已授权的 WebSocket 共享遇到意外断线时会自动尝试切换到 HTTPS；主动结束共享或会话过期后仍需重新配对。旧版可继续配对。画面地址不变，语音需要额外的 WSS 路由。

## 故障排查

| 现象 | 先检查什么 |
| --- | --- |
| 无法连接中继 | 确认两台手机填了相同的 HTTPS 基础地址；用各自浏览器检查本地穿透的 `/health` 或云部署的 `/phone-assist/health`，确认响应是 JSON 而非网站页面 |
| 邀请码无效或会话已结束 | 确认两台使用 `/v4` 版本且连接同一中继，重新生成邀请码；旧码已被使用、超时或服务重启后都不可用 |
| 无法生成邀请码或共享中途退出 | 检查 B 的 App 通知和「屏幕共享」通知类别；允许系统录屏并保持屏幕开启，避免旋转或切换共享区域 |
| 看得到但不能操作 | 检查 B 的「手机协助 · 远程操控」是否已开启、当次是否勾选允许操控；从 A 的实际画面内开始手势 |
| 总显示「HTTPS 兼容模式」 | 查看双方握手和 `ready_ack`，再对照云端的 `transport` 日志；单侧握手成功仍可能降级 |
| 公网返回 `502` | 先看 `phone-assist.service` 和本机 `/health`，再查 Nginx 上游是否指向 `127.0.0.1:8787` |

用 `adb -s <设备序列号> logcat -s PhoneAssist:D` 分别查看两台手机的日志：

- `ws role=host/view` 区分被协助端和观看端。`http=101` 表示升级成功，`ready_sent=true` 表示本机提交了就绪消息，`ready_ack=true` 表示中继收到并回执。`http=-` 表示没收到 HTTP 状态；`403` 可查代理策略，`404` 先查协议路径、版本或会话是否仍有效。
- 云端 `transport=... host_ready=... view_ready=... wait_ms=...` 记录实际选路和等待时间。兼容模式下手机另记 `https protocol=...`。
- 被协助端的 `capture` 日志记录 `encode_fps`、平均编码时间 `encode_ms`、单帧大小 `frame_kib` 和当前 JPEG 档位。`cap`、`edge`、`quality` 分别是当前帧率上限、长边上限和 JPEG 质量。`blocked`、`dropped` 或单帧大小偏高时会快速降档，持续稳定后才会升档。
- 观看端的 `first_render` 记录首帧时间；`render` 同时记录收到的新帧 `recv_fps`、解码完成的帧 `decode_fps` 和实际绘制的新帧 `fps` 以及画面像素尺寸 `image`。对比三者可以判断帧损失主要发生在哪一步。`lanes=1` 表示串行 HTTPS 或 WebSocket，`lanes>1` 表示 HTTPS 并行。`end` 和中继的 `fallback` 日志可区分主动停止、连接断开和超时。分享诊断日志时不要附带邀请码或服务器凭据。

## 工作原理

```text
被协助端 B ── HTTPS / WSS ──┐
                             ├── Nginx :443 ── Node.js 中继 127.0.0.1:8787
  协助端 A ── HTTPS / WSS ──┘
```

1. **配对与选路：** HTTPS 负责生成邀请码、加入和批准。加入后双方开始尝试连接 WebSocket；批准后，中继最多等约 2 秒，双方就绪则开始推送，否则本次使用 HTTPS 兼容模式。等待期间不传画面、不接受操作。
2. **画面：** Android 经 `MediaProjection` 采集整屏，从长边 640 像素的 JPEG 开始，按编码耗时和双方传输积压调整画质，最高 960 像素。WebSocket 限制在途帧数，拥塞时只保留最新待转发帧。新版客户端的 HTTPS 兼容模式最多四路并行上传和长轮询，按采集序号忽略晚到的旧帧，每帧只唤醒一个并行拉取请求。手势继续走独立请求，观看端每次刷新优先绘制最新解码帧。
3. **操控与撤销：** 中继校验角色、本次授权和手势对应的画面。被协助端调用无障碍服务前还会检查本机共享状态、锁屏和画面范围；该服务不读取窗口内容。停止后拒绝新手势，已交给 Android 执行的手势可能完成。单次会话从创建起最多 30 分钟；中继重启后不恢复旧会话。

| 目录 | 内容 |
| --- | --- |
| [`android/`](android/) | Android 客户端、录屏、预览和手势权限 |
| [`relay/`](relay/) | Node.js 中继、协议实现及回归测试 |
| [`deploy/cloud/`](deploy/cloud/) | systemd 服务、Nginx 站点配置和证书续期钩子 |
