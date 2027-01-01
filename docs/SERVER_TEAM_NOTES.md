# 服务器团队对接笔记 — Android 侧审查发现的问题

> 2026-12-31 更新 · Android 三端负责方整理
> 注意:本地 backend 仓库副本与线上运行版本**已不一致**(错误文案语言都不同),
> 以下每条都标注了「生产实测」或「仅本地副本推断」。以生产实测为准。

---

## P0 — ✅ 通话 API 404 事故:已定位修复,附防止再发措施(2027-01-01)

**根因(已实证):** server.js 被手工编辑时丢失了挂载行。
`git diff` 显示:在添加 `merchantRingSweeper` 启动行的同一次编辑中,
`app.use('/api/calls', require('./routes/calls'))` 整行被移除(疑似用了旧副本覆盖再补加)。

**修复(2027-01-01 03:09 已部署):** 挂载行恢复 + calls 模块热重载,probe 401(存活)。
同时借机强化了通话服务(见 CALL_API.md):
- 单通话契约:`PEER_BUSY`/`SELF_BUSY`——任何一方已在通话中时 invite 直接 409,不再空响 45 秒
- join 状态闸门:已取消/超时/结束的通话 join 返回 409 `CALL_OVER`(修复被叫对死通话振铃)
- 信令载荷 16KB 上限(防内存滥用)
- pm2 cluster 多实例检测告警(内存通话态分裂防护)

**⚠️ 防止再发(重要):** 目前 `/opt/senanggo/backend` 工作区有大量**未提交**的手工改动
(fcm/maid/merchants/orders/riders/dispatch 等十余个文件)。只要还沿用"复制覆盖式"编辑,
同类事故必然复发。建议:每次改动后 `git add -A && git commit` 再重启;
或改用 CI 部署。通话系统相关的挂载行现在在 git 历史里有据可查,丢失可秒级定位。

---

## P0 — 骑手"在线"判定依赖定位新鲜度,且是下单硬门槛(生产实测)

**生产实测证据:**

| 实验 | 结果 |
|---|---|
| 骑手 DB `status=online`+`verification=approved`+socket 长连,但定位 5 分钟未刷新 | 用户下单被拒:`No riders are online right now` |
| 同一骑手,`PUT /riders/location` 刷新后立刻重试 | 下单立即成功(200) |

也就是说:**骑手 app 一旦停止上报定位(被系统杀死/室内 GPS 丢失/网络差),
即使他本人认为自己在岗,全平台用户都无法下单**。这是业务停摆级的耦合。

Android 端已针对此做了加固(在线期间持续批量上传+静止 15s 心跳+4 分钟无回调看门狗兜底),
但请服务端团队知悉这个耦合的业务影响。两个建议:

1. 在线判定应该主要认 `status`+socket 连接活性,定位新鲜度只影响**派单排序**,不应该让下单直接失败
2. 如果坚持现状,请保证新鲜度窗口 ≥ 客户端心跳间隔(15s)的 4 倍以上,且变动时同步通知客户端团队

---

## P0 — 用户取消订单规则:生产实测已正确(复核记录)

**产品规则(已与老板确认):**
- `food`/`mart`:商家接单(`merchant_accept_time` 写入)前可取消
- `express`:骑手接单(`rider_accept_time` 写入 / `dispatch_status='assigned'`)前可取消;预派单 `pre-assigned` 阶段**仍可取消**

**生产实测(2026-12-31,QA 订单实测):**

| 场景 | 结果 | 判定 |
|---|---|---|
| food 商家未接单时取消 | 200 取消成功 | ✅ 正确 |
| food 商家已接单后取消 | 409 `商家已接单，订单无法取消` | ✅ 正确 |
| express 骑手未接单(pre-assigned)时取消 | 200 取消成功,余额原路退回分毫不差 | ✅ 正确 |
| express 骑手已接单(`rider_accept_time` 落库)后取消 | 409 `骑手已接单，订单无法取消` | ✅ 正确 |

生产服务端当前行为与产品规则一致。**唯一无法从外部验证的是原子性**
(接单与取消同毫秒竞争的 CAS 是否类型相关)——请服务端自行复核 cancel 的原子 update
条件是类型相关的:express 看 `rider_accept_time`/`dispatch_status`,food/mart 看 `merchant_accept_time`。

**Android 客户端已做的防御(双保险):**
- 取消按钮可见性严格按目标规则(express 看 rider_accept_time/dispatch_status,food/mart 看 merchant_accept_time)
- 点确认取消前重新拉取订单快照,发现对方刚好接单 → 不发请求直接刷新+提示
- 服务端 409/400 失败时刷新订单展示真实状态

---

## P1 — 来电推送与通话 busy 提示(可选改进)

当前一方通话中时,第三方对其发起 invite 仍会进入 ringing 满 45 秒——被叫端如果按契约实现会静默忽略
(客户端单通话状态机)。建议 invite 时检查被叫是否存在 ringing/active 会话,直接:

```json
{ "success": false, "code": "PEER_BUSY", "message": "对方正在通话中" }
```

主叫端立即可提示"对方忙",而不是空响 45 秒。(Android 端目前靠状态机兜底,无用户体验问题,但有空转浪费。)

---

## P0 — TURN/STUN 安全组:当前 UDP 全封,通话媒体物理不通(实测)

**2027-01-01 公网实测证据:**

| 探测 | 结果 |
|---|---|
| UDP 3478/443/80/53/123/8080/5349(服务器本地起回声监听配合) | **全部 BLOCKED**——安全组没有任何 UDP 入方向规则 |
| TCP 22/80/443 | OPEN(仅此三个) |
| TCP 3478/5349/8080/8443 等 | 全部 filtered |
| 服务器 localhost STUN 探测 | **正常应答**(coturn 本身健康,纯网络层拦截) |

结论:**coturn 进程没问题,但阿里云安全组把 UDP 完全封死**。
没有 UDP,连 STUN 都打不通——不同网络下的设备物理上不可能建立媒体连接,
除非双方恰好同一局域网。这不是优化项,是通话功能的生死开关。

**必须在阿里云控制台操作(2 分钟):**
ECS 实例 → 安全组 → 配置规则 → 入方向,添加:
- UDP 3478(STUN/TURN 主端口)
- TCP 3478(TURN over TCP 兜底)
- UDP 49152-49252(TURN relay 端口段,coturn 配置范围)

---

## P2 — 骑手在线状态权威(信息同步)

Android 端现在的对齐策略:

- 每分钟慢轮询 profile(班表/休假/审核/服务端强制下线 1 分钟内可发现)
- 服务端 profile 报 offline 且本地无 pendingSync → 客户端服从服务端,强制本地下线
- 上线请求因网络失败 → 本地保持在线+无限退避重试(重启后续传)

如服务端有"管理员强制下线需要骑手手动确认才能再上线"类的需求,需要独立标志位,
当前 `status` 单字段无法区分"网络失败未同步"与"被强制下线"。


---

## P0 — ✅ coturn 配置事故修复记录(2027-01-01,已生产验证)

安全组放行后发现 coturn 本身三个连环配置问题,**已全部修复并实测验证**:

### 事故 1:配置文件路径陷阱
- systemd 单元实际加载的是 `/etc/coturn/turnserver.conf`(注意中间多级 coturn 目录)
- 而 `/etc/turnserver.conf` 里有一份看起来完整的配置——**那是死文件,从来没被读过**
- 真实生效的配置只剩几行日志选项,等于全默认裸奔

### 事故 2:开放中继安全洞(严重)
- 真实配置没有任何鉴权(`use-auth-secret` 只写在死文件里)
- 实测:**无凭证 allocate 直接成功**——任何人都能白嫖服务器做媒体中继(带宽盗窃/滥用向量)
- 修复后实测:无凭证 allocate 收到 401,带凭证成功

### 事故 3:缺 external-ip,跨网媒体必死
- 阿里云 ECS 网卡是内网 IP(172.29.x.x),公网 IP 是 1:1 NAT 映射
- coturn 不知道自己的公网 IP,中继候选人证发的是内网 IP——**跨网通话物理必败**
- 修复:`external-ip=43.97.16.114/172.29.15.212`

### 现有效配置(/etc/coturn/turnserver.conf)
```
listening-port=3478
use-auth-secret + static-auth-secret(与后端 TURN_AUTH_SECRET 一致)
realm=senanggo.com
min-port=49152 / max-port=49252
external-ip=43.97.16.114/172.29.15.212
fingerprint / no-multicast-peers / total-quota=100
```

### 配套:阿里云安全组入方向已放行
- UDP 3478(STUN/TURN 控制)+ TCP 3478(备选)+ UDP 49152-49252(中继媒体段)

### 生产实测验证(2027-01-01)
- STUN binding 外网应答 ✅
- 无凭证 allocate → 401 ✅ / 后端时效凭证 allocate → 成功且 XOR-RELAYED-ADDRESS=43.97.16.114:49xxx ✅
- **强制 relay 端到端通话:浏览器(relay)↔ 真机(srflx)双向 RTP 15 秒+,RTT 86ms,丢包 2/893** ✅

### 运维备忘
- coturn 已 `systemctl enable`(开机自启),后端 pm2 也有 pm2-root.service
- 改配置后 `systemctl restart coturn` 即时生效,不影响 API 服务
- 排障先看 `/var/log/coturn/turnserver.log`
