# SenangGo 自建通话系统 — iOS 对接文档

> 版本 v1.1 · 2026-12-31 · 后端已上线生产,Android 三端已按本文全部契约实现
> 本系统完全自研,替代原第三方 TRTC。一对一语音通话:WebRTC P2P 媒体 + Socket.IO/REST 信令 + 自建 coturn。

**核心设计原则(读这一行就够):socket 只是加速通道,REST 才是权威。**
只要严格按第 2.5 节的"慢通道对齐"实现,即使 socket 全程断开,通话也能完整建立、信令一条不丢。

---

## 0. 架构总览

```
主叫                        服务端                         被叫
  |--- POST /calls/invite --->|                              |
  |                           |--- socket call:invite ------>| (兼发 FCM/APNS 推送)
  |                           |<-- POST /calls/:id/join -----| 领取被叫令牌
  |                           |<-- POST /calls/:id/accept ---|
  |<-- socket call:accepted --|                              |
  |=== WebRTC offer ==== socket call:signal 中继 ===========>|
  |<====================== answer ===========================|
  |<=========== ICE candidates 双向 trickle =================>|
  |-------------- P2P 音频直连(或经 TURN 中继) --------------|
  |--- POST /calls/:id/end --->|--- socket call:ended ------>|
```

**令牌与时效(重点,别再串了):**

- 每场通话有唯一 `callId`(UUID);主叫/被叫**各自持有不同的 token**(48位hex随机)
- token 与 `(callId, userId)` 三元组强绑定——服务端每次校验,拿别人的 token 一律 403
- 振铃 **45 秒**未接 → 自动 `missed`,token 即刻作废
- 通话最长 **2 小时** → 自动结束
- 通话一结束(任何原因),双方 token 即刻失效,不能再发信令/操作
- TURN 凭证也是时效的:用户名里嵌过期时间戳+callId,coturn 侧 HMAC 校验,**6 小时**后作废
- 同一订单同一对用户同时只允许一场 ringing/active 通话(并发双呼自动归并)

---


---

## 0.5 接入速查(2027-01-01 补,iOS 起步只需要这一节)

### 端点

| 用途 | 地址 |
|---|---|
| REST API 前缀 | `https://api.senanggo.com/api` |
| Socket.IO | `wss://api.senanggo.com/socket.io/?EIO=4&transport=websocket` |
| TURN/STUN | `turn:43.97.16.114:3478`(UDP 优先,TCP 备选) |

### 鉴权:先拿 JWT

```
POST /api/auth/login
body: { "phone": "6012345678", "password": "xxx", "role": "user" }   // role: user/rider/merchant
resp: { "success": true, "token": "<JWT>", "user": {...} }
```

之后所有 calls API 带 `Authorization: Bearer <JWT>`;socket 连接后的第一条消息也用同一张 JWT 鉴权(见第 2 节)。
**注意:登录有 3 秒节流**——同一账号+IP+UA 3 秒内重复登录会被 429,重试至少间隔 3 秒。

### TURN 凭证:不需要也不能写死

- 客户端**永远不需要**知道 coturn 的静态密钥
- 每次 invite/join 响应里自带 `iceServers` 数组,内含时效用户名+密码(6 小时有效,与 callId 绑定)
- 直接塞给 `RTCPeerConnection` 即可;通话中可用 `GET /:callId/ice` 刷新
- 中继端口段 49152-49252 已在安全组放行(UDP),跨网媒体已生产实测(见第 5 节)

### 自测账号(自助,2 分钟)

```
POST /api/auth/register
body: { "phone": "6019xxxxxxx", "password": "xxx", "role": "user", "name": "tester" }
```

- **user 角色注册即可用**,立刻能登录测 API
- rider/merchant 角色注册后需管理后台审核(联系服务器团队或 Android 侧协助)
- 建议 iOS 团队自建专属测试号,不要与 Android QA 号混用

## 1. REST API 一览

统一前缀 `https://api.senanggo.com/api/calls`,全部需要 `Authorization: Bearer <JWT>`。

### 1.1 发起呼叫 — `POST /invite`

请求:
```json
{ "orderId": 312, "calleeRole": "user" }
```
`calleeRole`: 通话对象在订单中的角色 `user`/`rider`/`merchant`。
防呆:目标角色在订单中不存在时(如无商家的跑腿单标 merchant)服务端自动回退到顾客,与聊天一致。

响应 200:
```json
{
  "success": true,
  "call": {
    "callId": "f47ac10b-...",
    "orderId": 312,
    "state": "ringing",
    "caller": { "userId": 26, "role": "rider" },
    "callee": { "userId": 4, "role": "user" },
    "myRole": "caller",
    "token": "主叫自己的令牌,48位hex",
    "peerUserId": 4,
    "peerRole": "user",
    "createdAt": 1798719000000,
    "expiresAt": 1798719045000
  },
  "reused": false,
  "iceServers": [
    { "urls": ["stun:43.97.16.114:3478"] },
    {
      "urls": ["turn:43.97.16.114:3478?transport=udp", "turn:43.97.16.114:3478?transport=tcp"],
      "username": "1798730000:f47ac10b:u26",
      "credential": "base64-hmac"
    }
  ]
}
```
注意:`token` 永远只下发**本人**的令牌,接口里看不到对方令牌(隔离设计)。

**忙线响应 409(单通话契约,2027-01-01 起生效):**

一人同时只能有一场 ringing/active 通话。任何一方忙线时 invite 直接失败:

```json
{ "success": false, "code": "PEER_BUSY", "message": "对方正在通话中,请稍后再拨" }
```

| code | 含义 | 客户端建议 |
|---|---|---|
| `PEER_BUSY` | 对方正在别的通话中 | toast 提示"对方忙",**不要**进入呼叫界面空响 |
| `SELF_BUSY` | 主叫自己已在别的通话中(多设备/状态残留时) | toast 提示;可先调状态轮询自愈 |

同一对用户连点 invite 不算忙线——服务端复用既有通话返回 `reused: true`(幂等)。
若复用到的是 `state: "active"` 的通话,客户端应直接进入通话态并发起/恢复媒体,而不是等 `call:accepted`(不会再来)。

### 1.2 被叫领取令牌 — `POST /:callId/join`

被叫收到 `call:invite`(socket 或推送)后**必须先调 join** 拿自己的 token 和 ICE 配置。
无 body。响应结构同 invite(myRole 会是 `callee`)。

**状态闸门(2027-01-01 起):** 已终结(取消/拒接/超时/挂断)的通话 join 返回 409:

```json
{ "success": false, "code": "CALL_OVER", "state": "missed", "message": "Call has already ended" }
```

客户端收到 409 应静默放弃本次来电(不响铃不弹屏)——常见于振铃超时后推送才送达的竞态。

### 1.3 接听 — `POST /:callId/accept`

```json
{ "token": "被叫自己的token" }
```
成功:通话转 `active`,主叫收到 socket `call:accepted`。
只有被叫能 accept,只有 ringing 状态能 accept(否则 409)。

### 1.4 拒绝 — `POST /:callId/reject`  body `{token}`
### 1.5 取消(主叫振铃中)— `POST /:callId/cancel`  body `{token}`
### 1.6 挂断 — `POST /:callId/end`  body `{token, "reason": "hangup"(可选)}`

三者触发双方收到 socket `call:ended` `{callId, orderId, state, reason}`。
reason 枚举:`hangup`/`callee_rejected`/`caller_cancelled`/`ring_timeout`/`session_timeout`。

### 1.7 状态轮询 — `GET /:callId?token=xxx`

socket 掉线时的补偿通道。已结束的通话也可查(令牌校验放宽到结束后)。

### 1.8 信令中继(REST 兜底)— `POST /:callId/signal`

```json
{ "token": "xxx", "payload": { "type": "offer", "sdp": "v=0 o=..." } }
```
服务端校验令牌→缓存(供补拉)→实时转发对端 socket。响应 `{success, seq}`。

### 1.9 信令补拉 — `GET /:callId/signals?token=xxx&since=<seq>`

socket 断线重连后按 seq 增量补拉,只返回**对端发出的**信令:
```json
{ "success": true, "signals": [{ "seq": 3, "fromUserId": 4, "payload": {...}, "at": 1798719000000 }] }
```

### 1.10 TURN 凭证刷新 — `GET /:callId/ice?token=xxx`

通话超过 6 小时前刷新一次凭证即可(通话上限 2 小时,通常不需要)。

---

## 2. Socket.IO 事件

连接:`wss://api.senanggo.com/socket.io/?EIO=4&transport=websocket`,连上后发:
```
42["authenticate",{"userId":<users.id>,"role":"user| rider|merchant","token":"<JWT>"}]
```
每个用户自动加入 `user:<userId>` 房间——通话事件全部走这个个人房间。

### 客户端接收

| 事件 | 载荷 | 说明 |
|---|---|---|
| `call:invite` | `{callId, orderId, fromUserId, fromRole, fromName, media, createdAt, expiresAt}` | 来电。立刻 join 领令牌→弹接听界面 |
| `call:accepted` | `{callId, orderId, byUserId}` | 对方已接听(主叫收到后创建 offer) |
| `call:ended` | `{callId, orderId, state, reason}` | 通话终止(含拒接/取消/超时) |
| `call:signal` | `{callId, seq, fromUserId, payload}` | WebRTC 信令中继 |
| `call:error` | `{callId, message}` | 令牌校验失败等 |

### 客户端发送

**`call:signal`** `{callId, token, payload}` — SDP/ICE 中继,socket 优先(REST 1.8 兜底)。

payload 三种形态(自定义,两端保持一致即可):
```json
{ "type": "offer",  "sdp": "<SDP串>" }
{ "type": "answer", "sdp": "<SDP串>" }
{ "type": "ice",    "candidate": { "sdpMid": "0", "sdpMLineIndex": 0, "candidate": "candidate:..." } }
```

---

## 2.5 弱网与可靠性契约(**必须实现**,Android 已按此上线)

### 慢通道对齐(pull-sync)

进入 Outgoing/Incoming/Active 任意状态后,每 **2.5 秒**一轮:

1. `GET /:callId?token` — 权威状态:
   - `state=active` 而自己还在"等待接听"→ 说明 socket 漏了 `call:accepted`,立即按已接听处理(主叫补发 offer)
   - `state=ended/rejected/missed/cancelled` → 立即收尾,别等 socket
2. `GET /:callId/signals?since=<highWatermark-25>&token` — 重叠窗口补拉信令,按 seq 升序、**逐条去重**后应用

socket 收到的 `call:signal` 也要按 seq 记入同一去重集合(内存存最近几百个 seq 即可)——
socket 是快通道,pull 是慢通道,两路重复无害。

### offer/answer 必须可靠送达

SDP 丢了通话就是死的,而且补拉救不回来(根本没进服务端日志)。所以:

- offer/answer:**直接 POST REST `/signal` + 失败重试最多 4 次**(1s/2s/4s 退避),可同时发 socket 加速(对端 seq 去重)
- ICE candidate:socket 优先、REST 兜底一次即可,trickle 天然容忍部分丢失

### 媒体断线处置

ICE 进入 disconnected/failed 后给 **8 秒**自我恢复窗口(WiFi↔4G 切换通常几秒内自愈);
超时未恢复 → 本地 `teardown("network_lost")` 干净结束并提示用户重拨。**绝不留双方对静音说话的僵尸通话。**

### 进程死亡恢复

振铃/通话状态(callId/token/phase/expiresAt)落盘。App 冷启动时:

1. `GET /:callId` 核对服务端状态
2. 服务端仍 `ringing` 且本地当时也在振铃阶段 → 完整恢复(ICE 配置用 `/ice` 重取),被叫重新响铃弹屏
3. 服务端 `active` 或本地当时已 active → 媒体已死,主动 `POST /end` 清掉服务端会话,防止僵尸通话
4. 其他/已过期 → 清除本地快照

### 服务端权威否认处置(2027-01-01 起,Android 已实现)

通话状态存于服务端内存。**服务端重启/热重载后所有通话态清零**——此时客户端继续轮询会收到
**带 JSON body 的 403/404**(与网络错误的"无响应"严格区分)。客户端必须:

- 轮询拿到权威否认 → 立即 `teardown("call_lost")` 干净收场(安卓已上线此逻辑)
- 网络错误(无响应/5xx)→ 继续重试等待恢复,不要误杀通话

媒体层是 P2P 的,服务端重启瞬间已建立的音频本身不断,但信令通道已死,
双方都无法正常挂断——所以客户端收场是唯一正确选择。
(服务端团队后续若迁移 Redis 共享态可消除此边界,见 SERVER_TEAM_NOTES。)

### 已知边界(产品层接受)

- `GET /signals` 只返对端信令;自己的 offer 不会因补拉而被自己重复消费。
- 单通话契约已上线(见 1.1):第三方来电不再静默忽略——invite 直接 409 `PEER_BUSY`,
  主叫端应提示"对方忙线中,请稍后再试"。

---

## 3. WebRTC 端侧流程(iOS)

用 `GoogleWebRTC` pod(或 WebRTC.xcframework)即可,纯音频:

**主叫:**
1. `POST /invite` → 拿 callId/token/iceServers → 创建 `RTCPeerConnection`(仅 audio track)
2. 等 socket `call:accepted` → `createOffer` → `setLocalDescription` → `call:signal` 发 offer
3. 收到 answer → `setRemoteDescription`;ICE candidate 互相 trickle(收到远端的要先 setRemote 再 add,未 ready 先缓存)
4. ICE connected → 通话开始计时

**被叫:**
1. `call:invite`(socket 或 APNs)→ `POST /join` → 用户点接听 → `POST /accept`
2. 创建 PeerConnection → 等 offer → `setRemoteDescription` → `createAnswer` → 回发
3. 同上 ICE 互通

**音频配置建议:** echoCancellation/autoGainControl/highpassFilter/noiseSuppression 全开;
iOS 需 `RTCAudioSession` 配 `.playAndRecord` + `.voiceChat` mode,`AVAudioSession.CategoryOptions.allowBluetooth`。

**收尾:** 任何一方 end/网络断开/超时 → `call:ended` → close PeerConnection,释放音频会话。

---

## 4. 推送载荷(APNs)

来电时服务端会发高优先级推送(`apns-priority: 10`):
```
type = call_invite
callId / orderId / fromUserId / fromRole / fromName / expiresAt(毫秒时间戳)
```
App 被杀/后台时用它唤醒接听页;**注意 expiresAt 已过就直接忽略**。
socket 和推送可能双通道同时到达——同一 callId 只处理一次。

---

> **iOS 进阶(可选)**:以上是普通 APNs 通知通道,app 被杀时用户看到横幅通知、点进 app 后 join/接听。
> 若要微信级"锁屏全屏来电"体验,需用 **PushKit(VoIP push)+ CallKit**:单独申请 VoIP 证书,
> 届时后端加一个 voip 推送通道即可,信令/令牌体系完全复用,不需要改动。建议 v1 先普通通知上线。

---

## 5. 消息已读回执(同一批上线,顺带对接)

消息生命周期:发送成功(单勾)→ delivered(双勾)→ read(绿双勾)。

- `ChatMessage.status`:`sending`/`delivered`/`read`(GET /chat/order/:orderId 每条消息自带)
- **拉取即送达**:接收方 GET 拉取消息时,服务端自动把发给他的 `sending` 消息置 `delivered` 并通知发送方
- **socket 回执**:接收方收到 socket `chat:message` 后应回发 `chat:delivered` `{messageId}`
- **标记已读**:`PUT /api/chat/read/:orderId`(进入会话/收到新消息时调用)
- **发送方收通知**:socket `chat:receipt` `{orderId, messageIds:[...], status:"delivered"|"read"}` — 原地更新勾状态即可,不用重拉

UI 映射:`sending`=单勾灰 / `delivered`=双勾灰 / `read`=双勾绿。

---

## 6. 通话记录消息

历史上的 `[[sg-call:voice]]` 聊天消息是旧 TRTC 时代的信令残留。新系统**不再发这种消息**——
通话状态全走 call API。渲染建议:遇到这种历史消息显示为"📞 语音通话"灰色记录条即可,不要显示"Join"按钮。


---

## 5. 真机实测验证记录(2027-01-01,生产环境)

以下条目全部在真实服务器 + 真实 OPPO 安卓机 + Chrome WebRTC 对端上实测通过,非推断:

| 验证项 | 结果 | 证据 |
|---|---|---|
| 邀请→FCM 推送→被叫全屏来电+悬浮通知+响铃+震动 | ✅ | logcat 显示 FirebaseInstanceIdReceiver→CallActivity 拉起→Ringtone/Vibrator 触发 |
| 接听→join→双方状态 active | ✅ | 状态轮询双向一致 |
| offer/answer/ICE 全链路信令交换 | ✅ | seq 完整有序 |
| **ICE connected + 双向 RTP 音频流** | ✅ | 浏览器端 getStats:下行 75,515 字节/1831 包/**零丢失**,上行 110,572 字节;RTT 4ms;跨 NAT 隔离网段直连成功(peer-reflexive) |
| 服务端内容幂等:同一载荷连发 3 次 | ✅ | 服务端只落 1 行 seq(见下) |
| ICE 8 秒自愈超时→客户端干净收场 | ✅ | logcat 音频资源按序释放 |
| **TURN 中继跨网双向媒体(强制 relay)** | ✅ | 浏览器强制 relay ↔ 手机 srflx(NAT 后):candidate-pair local=relay/udp remote=srflx/udp,RTT 86ms,下行 67KB/893 包丢 2,上行 63KB/896 包;TURN allocate 返回公网中继地址 43.97.16.114:49xxx |

### 5.1 双通道冗余与服务端内容幂等(iOS 必须理解的设计)

客户端对 offer/answer 会**同时**走 socket emit 与 REST POST 双通道(可靠性设计)。
服务端自 2027-01-01 起对 `(发送者, 完全相同载荷)` 做 **10 秒窗内容幂等**:重复到达只落一行 seq。
因此:

- **iOS 发送端**:照做双通道冗余,不必担心重复
- **iOS 接收端**:仍必须实现两层防护——①按 seq 去重;②**SDP 幂等锁**——同一场通话 offer/answer 只应用一次(重复 setRemoteDescription 会重建本地 SDP 引发 answer 风暴与 ICE 震荡,安卓真机实测复现过 seq4/5/10/11 四连 answer)
- ICE candidate 重复应用无害,无需额外防护

### 5.2 ICE candidate 载荷格式(最终确认)

嵌套对象,双向一致:
```json
{ "type": "ice", "candidate": { "sdpMid": "0", "sdpMLineIndex": 0, "candidate": "candidate:842163049 1 udp 41819903 1.2.3.4 38752 typ host ..." } }
```
⚠️ `candidate` 字段是**对象**不是字符串——iOS 解析时若按字符串直取会静默失败(测试 harness 曾因此 ICE 全灭)。

### 5.3 跨网段直连实测结论

测试拓扑:手机 192.168.100.x(主路由 WiFi)↔ PC 192.168.31.x(级联路由后),手机 ping PC 100% 丢包。
ICE 仍通过 **peer-reflexive candidate** 机制打通(PC→手机单向可达即可)。
生产环境(蜂窝↔WiFi 双 NAT)通常更严苛,**TURN 中继是必备兜底**——服务端 coturn 已就绪,凭证下发已验证,
仅剩云安全组 UDP 3478/49152-49252 放行这一物理开关。