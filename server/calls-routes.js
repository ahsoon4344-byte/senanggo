/**
 * 自建一对一通话系统 REST API(替代第三方 TRTC 信令)
 *
 * 所有通话内操作都要求 {callId, token} 精确匹配参与者本人;
 * token 由 invite/accept 下发,随通话结束即刻失效。
 * 实时性优先走 socket(事件名与 REST 语义一一对应),REST 用于:
 *   - 苹果端/安卓端发起与应答
 *   - socket 掉线时的状态补拉与信令补偿
 */
const express = require('express');
const router = express.Router();
const { Order, User, Rider, Merchant } = require('../models');
const { authenticate } = require('../middleware/auth');
const callService = require('../services/callService');

async function loadOrderWithParticipants(orderId) {
  return Order.findByPk(orderId, {
    include: [
      { model: User, as: 'user', attributes: ['id', 'name'] },
      { model: Merchant, as: 'merchant', required: false, attributes: ['id', 'user_id', 'store_name'] },
      { model: Rider, as: 'rider', required: false, attributes: ['id', 'user_id'] }
    ]
  });
}

/** 返回 { role: 当前用户在订单中的角色, participantUserIds: {user, rider, merchant} } */
async function orderParticipants(order, currentUserId) {
  const parts = { user: order.user_id || null, rider: null, merchant: null };
  if (order.rider && order.rider.user_id) parts.rider = order.rider.user_id;
  if (order.merchant && order.merchant.user_id) parts.merchant = order.merchant.user_id;
  let role = null;
  if (parts.user === currentUserId) role = 'user';
  else if (parts.rider === currentUserId) role = 'rider';
  else if (parts.merchant === currentUserId) role = 'merchant';
  return { role, parts };
}

async function resolveName(userId) {
  const u = await User.findByPk(userId, { attributes: ['id', 'name', 'avatar'] });
  return u ? { id: u.id, name: u.name, avatar: u.avatar } : { id: userId, name: '', avatar: null };
}

// 发起呼叫
router.post('/invite', authenticate, async (req, res) => {
  try {
    const { orderId, calleeRole } = req.body || {};
    const callerId = req.user.id;
    if (!orderId || !calleeRole) {
      return res.status(400).json({ success: false, message: 'orderId and calleeRole are required' });
    }
    const order = await loadOrderWithParticipants(orderId);
    if (!order) return res.status(404).json({ success: false, message: 'Order not found' });

    const { role, parts } = await orderParticipants(order, callerId);
    if (!role) return res.status(403).json({ success: false, message: 'You are not a participant of this order' });

    const targetRole = String(calleeRole).toLowerCase();
    if (!['user', 'rider', 'merchant'].includes(targetRole)) {
      return res.status(400).json({ success: false, message: 'Invalid calleeRole' });
    }
    // 与聊天一致的防呆:目标角色在订单中不存在时回退到顾客(仅当呼叫方不是顾客本人)
    let calleeUserId = parts[targetRole];
    let effectiveRole = targetRole;
    if (!calleeUserId) {
      if (parts.user && parts.user !== callerId) {
        calleeUserId = parts.user;
        effectiveRole = 'user';
      }
    }
    if (!calleeUserId) {
      return res.status(409).json({ success: false, message: 'The other party has not joined this order yet' });
    }
    if (calleeUserId === callerId) {
      return res.status(400).json({ success: false, message: 'Cannot call yourself' });
    }

    const { call, reused, busy } = callService.createCall({
      orderId: order.id,
      callerUserId: callerId,
      callerRole: role,
      calleeUserId,
      calleeRole: effectiveRole
    });

    // 单通话契约:一方已在别的通话中 → 忙线,主叫端立即提示而不是空响 45 秒
    if (!call) {
      const busyIsCaller = busy === 'caller';
      return res.status(409).json({
        success: false,
        code: busyIsCaller ? 'SELF_BUSY' : 'PEER_BUSY',
        message: busyIsCaller ? '你正在另一场通话中' : '对方正在通话中,请稍后再拨'
      });
    }

    // 只有真正处于 ringing 的新通话/复用通话才向被叫推送 invite(active 通话不重复振铃)
    if (call.state === 'ringing') {
      const callerInfo = await resolveName(callerId);
      const invitePayload = {
        callId: call.callId,
        orderId: call.orderId,
        fromUserId: callerId,
        fromRole: role,
        fromName: callerInfo.name,
        media: 'voice',
        createdAt: call.createdAt,
        expiresAt: call.createdAt + callService.RING_TIMEOUT_MS
      };
      callService.emitToUser(calleeUserId, 'call:invite', invitePayload);
      // FCM 高优先级兜底:socket 断开/app 被杀死时仍能收到来电
      try {
        const { sendToUser } = require('../services/fcmService');
        await sendToUser(
          calleeUserId,
          { title: '来电', body: `${callerInfo.name || '对方'} 邀请你语音通话` },
          {
            type: 'call_invite',
            callId: String(call.callId),
            orderId: String(call.orderId),
            fromUserId: String(callerId),
            fromRole: String(role),
            fromName: String(callerInfo.name || ''),
            expiresAt: String(invitePayload.expiresAt)
          },
          { dataOnly: true }
        );
      } catch (pushErr) {
        console.warn('call invite push failed:', pushErr.message);
      }
    }

    const view = callService.publicCall(call, callerId);
    res.json({
      success: true,
      call: view,
      reused,
      iceServers: callService.turnCredentials(call.callId, callerId)
    });
  } catch (error) {
    console.error('Call invite error:', error);
    res.status(500).json({ success: false, message: 'Failed to start call' });
  }
});

// 被叫领取自己的令牌(被叫端收到 call:invite 后必须先 join 拿 token)
router.post('/:callId/join', authenticate, async (req, res) => {
  try {
    const call = callService.getCall(req.params.callId);
    if (!call) return res.status(404).json({ success: false, message: 'Call not found or expired' });
    const userId = req.user.id;
    if (call.caller.userId !== userId && call.callee.userId !== userId) {
      return res.status(403).json({ success: false, message: 'Not a participant' });
    }
    // 已终结(取消/拒接/超时/挂断)的通话不允许再 join——否则被叫会对死通话振铃
    if (!['ringing', 'active'].includes(call.state)) {
      return res.status(409).json({ success: false, code: 'CALL_OVER', state: call.state, message: 'Call has already ended' });
    }
    res.json({
      success: true,
      call: callService.publicCall(call, userId),
      iceServers: callService.turnCredentials(call.callId, userId)
    });
  } catch (error) {
    console.error('Call join error:', error);
    res.status(500).json({ success: false, message: 'Failed to join call' });
  }
});

// 接听
router.post('/:callId/accept', authenticate, async (req, res) => {
  try {
    const v = callService.validate(req.params.callId, req.user.id, (req.body || {}).token);
    if (!v) return res.status(403).json({ success: false, message: 'Invalid or expired call token' });
    if (v.call.callee.userId !== req.user.id) {
      return res.status(403).json({ success: false, message: 'Only the callee can accept' });
    }
    if (!callService.acceptCall(v.call)) {
      return res.status(409).json({ success: false, message: 'Call is no longer ringing' });
    }
    const payload = { callId: v.call.callId, orderId: v.call.orderId, byUserId: req.user.id };
    callService.emitToUser(v.call.caller.userId, 'call:accepted', payload);
    res.json({
      success: true,
      call: callService.publicCall(v.call, req.user.id),
      iceServers: callService.turnCredentials(v.call.callId, req.user.id)
    });
  } catch (error) {
    console.error('Call accept error:', error);
    res.status(500).json({ success: false, message: 'Failed to accept call' });
  }
});

// 拒绝
router.post('/:callId/reject', authenticate, async (req, res) => {
  try {
    const v = callService.validate(req.params.callId, req.user.id, (req.body || {}).token);
    if (!v) return res.status(403).json({ success: false, message: 'Invalid or expired call token' });
    callService.finishCall(v.call, 'rejected', 'callee_rejected');
    res.json({ success: true });
  } catch (error) {
    console.error('Call reject error:', error);
    res.status(500).json({ success: false, message: 'Failed to reject call' });
  }
});

// 主叫取消(振铃阶段)
router.post('/:callId/cancel', authenticate, async (req, res) => {
  try {
    const v = callService.validate(req.params.callId, req.user.id, (req.body || {}).token);
    if (!v) return res.status(403).json({ success: false, message: 'Invalid or expired call token' });
    if (v.call.caller.userId !== req.user.id) {
      return res.status(403).json({ success: false, message: 'Only the caller can cancel' });
    }
    callService.finishCall(v.call, 'cancelled', 'caller_cancelled');
    res.json({ success: true });
  } catch (error) {
    console.error('Call cancel error:', error);
    res.status(500).json({ success: false, message: 'Failed to cancel call' });
  }
});

// 挂断
router.post('/:callId/end', authenticate, async (req, res) => {
  try {
    const v = callService.validate(req.params.callId, req.user.id, (req.body || {}).token);
    if (!v) return res.status(403).json({ success: false, message: 'Invalid or expired call token' });
    callService.finishCall(v.call, 'ended', (req.body || {}).reason || 'hangup');
    res.json({ success: true });
  } catch (error) {
    console.error('Call end error:', error);
    res.status(500).json({ success: false, message: 'Failed to end call' });
  }
});

// 状态轮询(socket 掉线补偿)
router.get('/:callId', authenticate, async (req, res) => {
  try {
    const v = callService.validate(req.params.callId, req.user.id, req.query.token, { allowEnded: true });
    if (!v) return res.status(403).json({ success: false, message: 'Invalid or expired call token' });
    res.json({ success: true, call: callService.publicCall(v.call, req.user.id) });
  } catch (error) {
    console.error('Call state error:', error);
    res.status(500).json({ success: false, message: 'Failed to load call state' });
  }
});

// 信令中继(SDP/ICE)REST 兜底通道
router.post('/:callId/signal', authenticate, async (req, res) => {
  try {
    const { token, payload } = req.body || {};
    const v = callService.validate(req.params.callId, req.user.id, token);
    if (!v) return res.status(403).json({ success: false, message: 'Invalid or expired call token' });
    if (!payload || typeof payload !== 'object') {
      return res.status(400).json({ success: false, message: 'payload is required' });
    }
    let entry;
    try {
      entry = callService.appendSignal(v.call, req.user.id, payload);
    } catch (e) {
      if (e && e.code === 'PAYLOAD_TOO_LARGE') {
        return res.status(413).json({ success: false, message: 'signal payload too large' });
      }
      throw e;
    }
    // 实时转发给对端
    callService.emitToUser(v.peer.userId, 'call:signal', {
      callId: v.call.callId,
      seq: entry.seq,
      fromUserId: req.user.id,
      payload
    });
    res.json({ success: true, seq: entry.seq });
  } catch (error) {
    console.error('Call signal error:', error);
    res.status(500).json({ success: false, message: 'Failed to relay signal' });
  }
});

// 信令补拉(按 seq 增量)
router.get('/:callId/signals', authenticate, async (req, res) => {
  try {
    const v = callService.validate(req.params.callId, req.user.id, req.query.token, { allowEnded: true });
    if (!v) return res.status(403).json({ success: false, message: 'Invalid or expired call token' });
    const list = callService.signalsSince(v.call, req.query.since)
      .filter(s => s.fromUserId !== req.user.id); // 只取对端发来的
    res.json({ success: true, signals: list });
  } catch (error) {
    console.error('Call signals pull error:', error);
    res.status(500).json({ success: false, message: 'Failed to pull signals' });
  }
});

// TURN 凭证刷新(长时间通话中凭证临近过期时)
router.get('/:callId/ice', authenticate, async (req, res) => {
  try {
    const v = callService.validate(req.params.callId, req.user.id, req.query.token);
    if (!v) return res.status(403).json({ success: false, message: 'Invalid or expired call token' });
    res.json({ success: true, iceServers: callService.turnCredentials(v.call.callId, req.user.id) });
  } catch (error) {
    console.error('Call ice refresh error:', error);
    res.status(500).json({ success: false, message: 'Failed to refresh ICE servers' });
  }
});

module.exports = router;
