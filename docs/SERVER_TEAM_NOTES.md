# 服务器团队对接笔记 — Android 侧审查发现的问题

> 2026-12-31 更新 · Android 三端负责方整理
> 注意:本地 backend 仓库副本与线上运行版本**已不一致**(错误文案语言都不同),
> 以下每条都标注了「生产实测」或「仅本地副本推断」。以生产实测为准。

---

## P0 — ⚠️ 生产环境当前没有通话 API(部署事故级)

**生产实测(2026-12-31 18:26-18:33,连击 12 次均匀复现):**

```
POST /api/calls/invite → 404 "Cannot POST /api/calls/invite"(Express 裸 404)
```

订单/聊天/注册等其它 API 全部正常,唯独 `/api/calls/*` 整组路由不存在——
线上跑的服务端**没有挂载 calls 模块**(或部署版本回退到了通话系统之前)。
这意味着三端 app 的通话功能当前在生产上整体不可用,也阻断了 Android 端实测验收。

请核对:pm2 运行的 server 版本是否包含 `app.use('/api/calls', require('./routes/calls'))`
(本地副本 server.js:206 有),以及 coturn 进程是否还在。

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

## P1 — TURN/STUN 安全组(运维,非代码)

阿里云 ECS 安全组入方向需要放行,否则跨网段通话媒体不通:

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
