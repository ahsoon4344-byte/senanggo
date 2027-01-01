/**
 * 自建一对一通话系统核心服务(替代第三方 TRTC)
 *
 * 设计要点:
 * - 每场通话有唯一 callId;主叫/被叫各自持有独立随机令牌(token)
 * - 令牌与 (callId, userId) 强绑定,串号/重放/越权一律拒绝
 * - 令牌时效:振铃 45 秒未接自动过期;通话最长 2 小时;结束后令牌即刻失效
 * - TURN 凭证按 callId+用户+时间窗用 HMAC 派生(coturn use-auth-secret 机制),过期即废
 * - 内存注册表 + 定时清扫;服务重启后所有通话状态失效(客户端重新发起即可)
 */
// ⚠️ 架构约束:通话注册表是进程内存态。pm2 cluster 若扩到多实例,
// invite 落在 A 实例、accept 落在 B 实例会互相找不到通话——必须保持单实例,
// 或将来迁移到 Redis/DB 共享态。当前生产为单实例(cluster_mode instances=1)。
const crypto = require('crypto');

if (process.env.NODE_APP_INSTANCE && parseInt(process.env.NODE_APP_INSTANCE, 10) > 0) {
  console.error('⚠️ [callService] 检测到 pm2 cluster 多实例环境——内存通话态会分裂,通话系统不可用!');
}

const RING_TIMEOUT_MS = 45 * 1000;         // 振铃 45 秒未接自动missed
const SESSION_MAX_MS = 2 * 60 * 60 * 1000; // 单场通话最长 2 小时
const TURN_CRED_TTL_SEC = 6 * 60 * 60;     // TURN 凭证 6 小时有效(远超通话上限)
const SIGNAL_KEEP_MS = 10 * 60 * 1000;     // 结束后信令缓存保留 10 分钟供补拉

// coturn 静态密钥:服务端 turnserver.conf 的 use-auth-secret 必须与本值一致
// 通过环境变量 TURN_AUTH_SECRET 注入;未配置时通话仅依赖 STUN(直连失败率上升)
function turnSecret() {
  return process.env.TURN_AUTH_SECRET || '';
}
function turnHost() {
  return process.env.TURN_HOST || '43.97.16.114';
}
function turnUdpPort() {
  return parseInt(process.env.TURN_PORT || '3478', 10);
}

/**
 * activeCalls: callId -> {
 *   callId, orderId, caller: {userId, role, token}, callee: {userId, role, token|null},
 *   state: 'ringing'|'active'|'ended'|'rejected'|'missed'|'cancelled',
 *   createdAt, answeredAt, endedAt, endReason, ringTimer, sessionTimer,
 *   signals: [ {seq, fromUserId, payload, at} ], nextSeq
 * }
 */
const activeCalls = new Map();
let ioRef = null;

function setIo(io) { ioRef = io; }
function getIo() { return ioRef; }

function newToken() {
  return crypto.randomBytes(24).toString('hex');
}

function userRoom(userId) {
  return `user:${userId}`;
}

function emitToUser(userId, event, payload) {
  const io = ioRef;
  if (!io || !userId) return;
  io.to(userRoom(userId)).emit(event, payload);
}

function publicCall(call, forUserId) {
  // 输出给客户端的安全视图:只暴露本人的 token,绝不暴露对方 token
  const mine = call.caller.userId === forUserId ? call.caller : (call.callee.userId === forUserId ? call.callee : null);
  const peer = call.caller.userId === forUserId ? call.callee : call.caller;
  return {
    callId: call.callId,
    orderId: call.orderId,
    state: call.state,
    caller: { userId: call.caller.userId, role: call.caller.role },
    callee: { userId: call.callee.userId, role: call.callee.role },
    myRole: mine ? (mine === call.caller ? 'caller' : 'callee') : null,
    token: mine ? mine.token : null,
    peerUserId: peer ? peer.userId : null,
    peerRole: peer ? peer.role : null,
    createdAt: call.createdAt,
    answeredAt: call.answeredAt || null,
    expiresAt: call.state === 'ringing' ? call.createdAt + RING_TIMEOUT_MS : null
  };
}

function finishCall(call, state, reason) {
  if (!call || ['ended', 'rejected', 'missed', 'cancelled'].includes(call.state)) return;
  clearTimeout(call.ringTimer);
  clearTimeout(call.sessionTimer);
  call.state = state;
  call.endReason = reason || null;
  call.endedAt = Date.now();
  // 令牌即刻失效:参与者不再是 active 状态,validate 会拒绝后续操作
  const payload = { callId: call.callId, orderId: call.orderId, state, reason: reason || null };
  emitToUser(call.caller.userId, 'call:ended', payload);
  emitToUser(call.callee.userId, 'call:ended', payload);
  // 保留信令缓存一段时间供补拉,然后彻底删除
  setTimeout(() => activeCalls.delete(call.callId), SIGNAL_KEEP_MS);
}

/**
 * 查某用户当前参与的 ringing/active 通话(单通话契约:一人同时只能有一场)。
 * 返回 null 表示空闲。
 */
function findLiveCallInvolving(userId) {
  for (const existing of activeCalls.values()) {
    if (!['ringing', 'active'].includes(existing.state)) continue;
    if (existing.caller.userId === userId || existing.callee.userId === userId) return existing;
  }
  return null;
}

function createCall({ orderId, callerUserId, callerRole, calleeUserId, calleeRole }) {
  // 同一对用户已有 ringing/active 通话时,复用既有通话(防并发双呼串线)
  for (const existing of activeCalls.values()) {
    if (['ringing', 'active'].includes(existing.state) && existing.orderId === orderId) {
      const pair = new Set([existing.caller.userId, existing.callee.userId]);
      if (pair.has(callerUserId) && pair.has(calleeUserId)) {
        return { call: existing, reused: true };
      }
    }
  }

  // 单通话契约:主叫/被叫任何一方已在别的通话中,拒绝新开(忙线)
  const callerBusy = findLiveCallInvolving(callerUserId);
  if (callerBusy) return { call: null, reused: false, busy: 'caller', busyCallId: callerBusy.callId };
  const calleeBusy = findLiveCallInvolving(calleeUserId);
  if (calleeBusy) return { call: null, reused: false, busy: 'callee', busyCallId: calleeBusy.callId };

  const callId = crypto.randomUUID();
  const now = Date.now();
  const call = {
    callId,
    orderId,
    caller: { userId: callerUserId, role: callerRole, token: newToken() },
    callee: { userId: calleeUserId, role: calleeRole, token: newToken() },
    state: 'ringing',
    createdAt: now,
    answeredAt: null,
    endedAt: null,
    endReason: null,
    signals: [],
    nextSeq: 1,
    ringTimer: null,
    sessionTimer: null
  };
  call.ringTimer = setTimeout(() => {
    if (call.state === 'ringing') finishCall(call, 'missed', 'ring_timeout');
  }, RING_TIMEOUT_MS);
  call.sessionTimer = setTimeout(() => {
    if (['ringing', 'active'].includes(call.state)) finishCall(call, 'ended', 'session_timeout');
  }, SESSION_MAX_MS);
  activeCalls.set(callId, call);
  return { call, reused: false };
}

function getCall(callId) {
  return activeCalls.get(callId) || null;
}

/**
 * 令牌校验:(callId, userId, token) 三元组必须精确匹配参与者本人
 * 且通话必须处于可操作状态。任何不匹配都返回 null。
 */
function validate(callId, userId, token, { allowEnded = false } = {}) {
  const call = activeCalls.get(callId);
  if (!call || !token) return null;
  const isParticipant = call.caller.userId === userId || call.callee.userId === userId;
  if (!isParticipant) return null;
  const mine = call.caller.userId === userId ? call.caller : call.callee;
  if (mine.token !== token) return null;
  if (!allowEnded && !['ringing', 'active'].includes(call.state)) return null;
  return { call, mine, peer: call.caller.userId === userId ? call.callee : call.caller };
}

function acceptCall(call) {
  if (call.state !== 'ringing') return false;
  clearTimeout(call.ringTimer);
  call.state = 'active';
  call.answeredAt = Date.now();
  return true;
}

function appendSignal(call, fromUserId, payload) {
  // 载荷上限:SDP offer/answer 正常几 KB,16KB 封顶防滥用撑内存
  const size = JSON.stringify(payload || {}).length;
  if (size > 16 * 1024) {
    const err = new Error('signal payload too large');
    err.code = 'PAYLOAD_TOO_LARGE';
    throw err;
  }
  // 信令缓存:接收方 socket 掉线时可按 seq 补拉
  // 内容幂等:客户端双通道(socket+REST)冗余重发是设计行为,
  // 同一发送者的完全相同载荷在 10 秒窗内只落一行——否则接收端 seq 去重失效,
  // 重复应用 offer/answer 会造成 answer 风暴与 ICE 重协商震荡(真机实测复现)。
  const bodyKey = JSON.stringify(payload || {});
  const nowMs = Date.now();
  for (let i = call.signals.length - 1; i >= 0; i--) {
    const s = call.signals[i];
    if (nowMs - s.at > 10000) break;
    if (s.fromUserId === fromUserId && JSON.stringify(s.payload) === bodyKey) {
      return s;
    }
  }
  const entry = { seq: call.nextSeq++, fromUserId, payload, at: nowMs };
  call.signals.push(entry);
  if (call.signals.length > 200) call.signals.splice(0, call.signals.length - 200);
  return entry;
}

function signalsSince(call, seq) {
  const since = parseInt(seq || '0', 10) || 0;
  return call.signals.filter(s => s.seq > since);
}

/**
 * TURN 时效凭证(coturn use-auth-secret / REST API 机制):
 * username = "<expiryUnix>:<callId前8位>:u<userId>"  密码 = base64(HMAC_SHA1(secret, username))
 * coturn 侧只认时间窗内的凭证,过期/串 callId 即废。
 */
function turnCredentials(callId, userId) {
  const secret = turnSecret();
  const host = turnHost();
  const port = turnUdpPort();
  const iceServers = [
    { urls: [`stun:${host}:${port}`] }
  ];
  if (secret) {
    const expiry = Math.floor(Date.now() / 1000) + TURN_CRED_TTL_SEC;
    const username = `${expiry}:${String(callId).slice(0, 8)}:u${userId}`;
    const credential = crypto.createHmac('sha1', secret).update(username).digest('base64');
    iceServers.push({
      urls: [
        `turn:${host}:${port}?transport=udp`,
        `turn:${host}:${port}?transport=tcp`
      ],
      username,
      credential
    });
  }
  return iceServers;
}

// 清扫:每小时兜底清理僵尸通话(正常路径都有定时器,这里是保险)
setInterval(() => {
  const now = Date.now();
  for (const call of activeCalls.values()) {
    if (['ringing', 'active'].includes(call.state) && now - call.createdAt > SESSION_MAX_MS + 60000) {
      finishCall(call, 'ended', 'sweeper');
    }
    if (!['ringing', 'active'].includes(call.state) && call.endedAt && now - call.endedAt > SIGNAL_KEEP_MS * 2) {
      activeCalls.delete(call.callId);
    }
  }
}, 30 * 60 * 1000).unref();

module.exports = {
  setIo,
  getIo,
  createCall,
  getCall,
  validate,
  acceptCall,
  finishCall,
  appendSignal,
  signalsSince,
  publicCall,
  turnCredentials,
  emitToUser,
  findLiveCallInvolving,
  RING_TIMEOUT_MS,
  SESSION_MAX_MS
};
