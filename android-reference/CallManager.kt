package com.senanggo.rider.core.call

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.IceCandidate
import org.webrtc.PeerConnection
import org.webrtc.SessionDescription
import java.util.concurrent.TimeUnit

/**
 * 自建通话系统客户端大脑(替代 TRTC 的全流程)。
 *
 * 状态机: Idle -> Outgoing(振铃中) / Incoming(被叫振铃) -> Active -> Idle
 * 信令:   socket 是加速通道,REST calls 接口是权威日志;进入通话后每 2.5s 拉取对齐,
 *         即使 socket 全程断开通话也能完整建立(弱网/杀进程后台场景的底线保障)。
 * 令牌:   invite/join 下发的本人 token,所有通话内操作必须携带;结束即失效。
 * 恢复:   振铃/通话状态写入 SharedPreferences,进程被杀重启后向服务端核对并恢复或清理,
 *         不会出现"服务端挂着僵尸通话、客户端什么都不知道"的穿帮。
 */
object CallManager {

    sealed class State {
        object Idle : State()
        data class Outgoing(val info: CallInfo) : State()
        data class Incoming(val info: CallInfo) : State()
        data class Active(val info: CallInfo, val sinceMs: Long) : State()
        data class Ending(val info: CallInfo, val reason: String) : State()
    }

    data class CallInfo(
        val callId: String,
        val orderId: Int,
        val token: String,
        val myRole: String,          // caller / callee
        val peerUserId: Int,
        val peerRole: String,
        val peerName: String,
        val expiresAtMs: Long
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    /** 来电事件(UI 层监听后拉起 CallActivity) */
    private val _incomingTrigger = MutableStateFlow<CallInfo?>(null)
    val incomingTrigger: StateFlow<CallInfo?> = _incomingTrigger

    /** 呼叫失败原因事件(键值,UI 层负责本地化 toast):peer_busy / self_busy / invite_failed / network */
    private val _callError = MutableStateFlow<String?>(null)
    val callError: StateFlow<String?> = _callError

    private fun emitCallError(key: String) {
        scope.launch(Dispatchers.Main) { _callError.value = key }
    }

    fun consumeCallError() { _callError.value = null }

    private var engine: WebRtcEngine? = null
    private var appContext: Context? = null
    private var apiBase: String = ""
    private var tokenProvider: () -> String = { "" }
    private var socketSender: ((String, JSONObject) -> Boolean)? = null
    private var expiryJob: Job? = null
    private var pullSyncJob: Job? = null
    private var iceWatchJob: Job? = null
    private var ringtone: Ringtone? = null
    private var vibrator: Vibrator? = null
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null

    /** 信令去重:socket 快通道与 REST 拉取可能重复送达同一 seq */
    private var highWatermarkSeq = 0
    private val appliedSeqs = ArrayDeque<Int>()
    private val appliedSeqSet = HashSet<Int>()

    /** SDP协商一次性幂等锁:冗余通道重复投递同一offer/answer,重复应用引发answer风暴与ICE震荡 */
    @Volatile private var sdpOfferApplied = false
    @Volatile private var sdpAnswerApplied = false

    @Volatile private var speakerOn = true
    @Volatile private var muted = false
    @Volatile private var iceConnectedOnce = false

    fun configure(context: Context, apiBase: String, tokenProvider: () -> String, emit: (String, JSONObject) -> Boolean) {
        appContext = context.applicationContext
        this.apiBase = apiBase.trimEnd('/')
        this.tokenProvider = tokenProvider
        this.socketSender = emit
        audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        restoreAfterProcessDeath()
    }

    private fun currentInfo(): CallInfo? = when (val s = _state.value) {
        is State.Outgoing -> s.info
        is State.Incoming -> s.info
        is State.Active -> s.info
        is State.Ending -> s.info
        else -> null
    }

    // ---------- REST ----------

    private fun post(path: String, body: JSONObject): JSONObject? {
        val url = "$apiBase/calls$path"
        val req = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer ${tokenProvider()}")
            .addHeader("Content-Type", "application/json")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                resp.body?.string()?.let { JSONObject(it) }
            }
        }.getOrNull()
    }

    private fun get(path: String): JSONObject? {
        val url = "$apiBase/calls$path"
        val req = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer ${tokenProvider()}")
            .get()
            .build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                resp.body?.string()?.let { JSONObject(it) }
            }
        }.getOrNull()
    }

    private fun parseIceServers(arr: JSONArray?): List<PeerConnection.IceServer> {
        val list = mutableListOf<JSONObject>()
        if (arr != null) for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { list.add(it) }
        return WebRtcEngine.parseIceServers(list)
    }

    // ---------- 主叫流程 ----------

    fun startCall(orderId: Int, calleeRole: String, peerName: String) {
        if (_state.value !is State.Idle) return
        scope.launch(Dispatchers.IO) {
            val body = JSONObject().put("orderId", orderId).put("calleeRole", calleeRole)
            val resp = post("/invite", body) ?: run {
                emitCallError("network")
                return@launch
            }
            if (!resp.optBoolean("success")) {
                val code = resp.optString("code")
                emitCallError(
                    when (code) {
                        "PEER_BUSY" -> "peer_busy"
                        "SELF_BUSY" -> "self_busy"
                        else -> "invite_failed"
                    }
                )
                return@launch
            }
            val call = resp.optJSONObject("call") ?: return@launch
            val info = CallInfo(
                callId = call.optString("callId"),
                orderId = call.optInt("orderId"),
                token = call.optString("token"),
                myRole = "caller",
                peerUserId = call.optInt("peerUserId"),
                peerRole = call.optString("peerRole"),
                peerName = peerName,
                expiresAtMs = call.optLong("expiresAt")
            )
            if (info.callId.isBlank() || info.token.isBlank()) return@launch
            resetSeqTracking()
            val ice = parseIceServers(resp.optJSONArray("iceServers"))
            val alreadyActive = call.optString("state") == "active"
            launch(Dispatchers.Main) {
                if (alreadyActive) {
                    // 复用到已接通的通话(连点/重进):直接进入通话态,不再等 accepted
                    _state.value = State.Active(info, System.currentTimeMillis())
                    persistSnapshot(info, "active")
                    prepareEngine(ice)
                    startPullSync(info)
                    applyAudioMode()
                    engine?.createOffer()
                } else {
                    _state.value = State.Outgoing(info)
                    persistSnapshot(info, "outgoing")
                    prepareEngine(ice)
                    startExpiryWatch(info)
                    startPullSync(info)
                }
            }
        }
    }

    // ---------- 被叫流程(socket/FCM call:invite 驱动) ----------

    @Volatile private var pendingInviteId: String? = null

    fun onInvite(payload: JSONObject) {
        if (_state.value !is State.Idle) return
        val callId = payload.optString("callId")
        if (callId.isBlank()) return
        // socket 与 FCM 推送可能双通道同时到达,同一 callId 只处理一次
        if (pendingInviteId == callId) return
        val expiresAt = payload.optLong("expiresAt")
        if (expiresAt > 0 && System.currentTimeMillis() > expiresAt) return
        pendingInviteId = callId
        scope.launch(Dispatchers.IO) {
            // 先 join 领取本人令牌
            val resp = post("/$callId/join", JSONObject()) ?: run {
                if (pendingInviteId == callId) pendingInviteId = null
                return@launch
            }
            if (!resp.optBoolean("success")) {
                if (pendingInviteId == callId) pendingInviteId = null
                return@launch
            }
            val call = resp.optJSONObject("call") ?: return@launch
            val info = CallInfo(
                callId = call.optString("callId"),
                orderId = call.optInt("orderId"),
                token = call.optString("token"),
                myRole = "callee",
                peerUserId = call.optInt("peerUserId"),
                peerRole = call.optString("peerRole"),
                peerName = payload.optString("fromName"),
                expiresAtMs = payload.optLong("expiresAt").let { if (it > 0) it else call.optLong("expiresAt") }
            )
            if (info.token.isBlank()) return@launch
            resetSeqTracking()
            val ice = parseIceServers(resp.optJSONArray("iceServers"))
            launch(Dispatchers.Main) {
                if (_state.value !is State.Idle) return@launch
                _state.value = State.Incoming(info)
                persistSnapshot(info, "incoming")
                _incomingTrigger.value = info
                prepareEngine(ice)
                showIncomingCallNotification(info)
                startRinging()
                startExpiryWatch(info)
                startPullSync(info)
            }
        }
    }

    fun accept() {
        val s = _state.value as? State.Incoming ?: return
        val info = s.info
        stopRinging()
        scope.launch(Dispatchers.IO) {
            val resp = post("/${info.callId}/accept", JSONObject().put("token", info.token))
            if (resp?.optBoolean("success") == true) {
                launch(Dispatchers.Main) {
                    if (currentInfo()?.callId != info.callId) return@launch
                    _state.value = State.Active(info, System.currentTimeMillis())
                    persistSnapshot(info, "active")
                    applyAudioMode()
                }
            } else {
                launch(Dispatchers.Main) { teardown("accept_failed") }
            }
        }
    }

    fun reject() {
        val s = _state.value as? State.Incoming ?: return
        stopRinging()
        scope.launch(Dispatchers.IO) {
            post("/${s.info.callId}/reject", JSONObject().put("token", s.info.token))
        }
        teardown("rejected")
    }

    fun hangup() {
        val info = currentInfo() ?: return
        scope.launch(Dispatchers.IO) {
            val path = if (info.myRole == "caller" && _state.value is State.Outgoing) "cancel" else "end"
            post("/${info.callId}/$path", JSONObject().put("token", info.token))
        }
        teardown("hangup")
    }

    fun consumeIncomingTrigger() {
        _incomingTrigger.value = null
    }

    // ---------- socket 事件入口(快通道;慢通道 pull-sync 兜底) ----------

    fun onAccepted(payload: JSONObject) {
        val s = _state.value as? State.Outgoing ?: return
        if (payload.optString("callId") != s.info.callId) return
        // 对端已接听:主叫发起 WebRTC offer
        _state.value = State.Active(s.info, System.currentTimeMillis())
        persistSnapshot(s.info, "active")
        applyAudioMode()
        engine?.createOffer()
    }

    fun onEnded(payload: JSONObject) {
        val info = currentInfo() ?: return
        if (payload.optString("callId") != info.callId) return
        teardown(payload.optString("reason").ifBlank { "ended" })
    }

    fun onSignal(payload: JSONObject) {
        val info = currentInfo() ?: return
        if (payload.optString("callId") != info.callId) return
        val seq = payload.optInt("seq")
        val body = payload.optJSONObject("payload") ?: return
        applySignalOnce(seq, body, info)
    }

    /** seq 去重后应用一条信令。seq<=0(异常数据)直接应用。 */
    private fun applySignalOnce(seq: Int, body: JSONObject, info: CallInfo) {
        if (seq > 0) {
            if (appliedSeqSet.contains(seq)) return
            appliedSeqSet.add(seq)
            appliedSeqs.addLast(seq)
            while (appliedSeqs.size > 400) {
                val old = appliedSeqs.removeFirst()
                appliedSeqSet.remove(old)
            }
            if (seq > highWatermarkSeq) highWatermarkSeq = seq
        }
        applySignal(body, info)
    }

    private fun applySignal(body: JSONObject, info: CallInfo) {
        when (body.optString("type")) {
            "offer" -> {
                if (sdpOfferApplied) return
                sdpOfferApplied = true
                engine?.setRemoteOffer(body.optString("sdp"))
                engine?.createAnswer()
            }
            "answer" -> {
                if (sdpAnswerApplied) return
                sdpAnswerApplied = true
                engine?.setRemoteAnswer(body.optString("sdp"))
            }
            "ice" -> {
                val c = body.optJSONObject("candidate") ?: return
                engine?.addRemoteIce(
                    IceCandidate(c.optString("sdpMid"), c.optInt("sdpMLineIndex"), c.optString("candidate"))
                )
            }
        }
    }

    // ---------- 引擎 ----------

    private fun prepareEngine(iceServers: List<PeerConnection.IceServer>) {
        sdpOfferApplied = false
        sdpAnswerApplied = false
        val ctx = appContext ?: return
        engine?.close()
        iceConnectedOnce = false
        engine = WebRtcEngine(ctx, iceServers, object : WebRtcEngine.Listener {
            override fun onLocalSdp(sdp: SessionDescription) {
                val info = currentInfo() ?: return
                val type = if (sdp.type == SessionDescription.Type.OFFER) "offer" else "answer"
                // offer/answer 是通话建立的命脉:走 REST 权威日志并带重试,
                // 丢失后 pull-sync 也无法补救(根本没进服务端日志)
                sendSignalReliable(info, JSONObject().put("type", type).put("sdp", sdp.description))
            }
            override fun onLocalIce(candidate: IceCandidate) {
                val info = currentInfo() ?: return
                val c = JSONObject()
                    .put("sdpMid", candidate.sdpMid)
                    .put("sdpMLineIndex", candidate.sdpMLineIndex)
                    .put("candidate", candidate.sdp)
                sendSignal(info, JSONObject().put("type", "ice").put("candidate", c))
            }
            override fun onIceConnected() {
                iceConnectedOnce = true
                iceWatchJob?.cancel()
            }
            override fun onIceDisconnected() {
                // 弱网切换(WiFi<->4G)时 ICE 会先断开。给它 8 秒自我恢复,
                // 超时仍然断就把通话干净地结束——绝不留下双方对着静音说话的僵尸通话。
                iceWatchJob?.cancel()
                iceWatchJob = scope.launch {
                    delay(8_000)
                    val info = currentInfo() ?: return@launch
                    if (_state.value is State.Active) teardown("network_lost")
                }
            }
            override fun onPeerClosed() {}
        })
        engine?.setMuted(muted)
    }

    /**
     * ICE/普通信令:socket 优先,失败 REST 兜底一次。
     * ICE candidate 量大且天然容忍部分丢失(trickle),不重试。
     */
    private fun sendSignal(info: CallInfo, payload: JSONObject) {
        val envelope = JSONObject()
            .put("callId", info.callId)
            .put("token", info.token)
            .put("payload", payload)
        val sent = socketSender?.let {
            runCatching { it("call:signal", envelope) }.getOrDefault(false)
        } ?: false
        if (!sent) {
            scope.launch(Dispatchers.IO) {
                post("/${info.callId}/signal", JSONObject().put("token", info.token).put("payload", payload))
            }
        }
    }

    /**
     * offer/answer 信令:REST 权威通道 + 最多 4 次重试(1s/2s/4s)。
     * 同时发 socket 加速(对端 seq 去重,重复无害)。
     */
    private fun sendSignalReliable(info: CallInfo, payload: JSONObject) {
        val envelope = JSONObject()
            .put("callId", info.callId)
            .put("token", info.token)
            .put("payload", payload)
        socketSender?.let { runCatching { it("call:signal", envelope) } }
        scope.launch(Dispatchers.IO) {
            var attempt = 0
            while (attempt < 4) {
                val resp = post("/${info.callId}/signal", JSONObject().put("token", info.token).put("payload", payload))
                if (resp?.optBoolean("success") == true) return@launch
                // 通话已结束/令牌失效:再发也没意义
                if (currentInfo()?.callId != info.callId) return@launch
                attempt++
                delay((1L shl attempt) * 500L)
            }
        }
    }

    // ---------- 慢通道:周期对齐服务端权威状态(socket 全断也能建通话) ----------

    private fun startPullSync(info: CallInfo) {
        pullSyncJob?.cancel()
        pullSyncJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(2_500)
                val current = currentInfo()
                if (current?.callId != info.callId) return@launch
                if (_state.value is State.Ending || _state.value is State.Idle) return@launch
                pullOnce(info)
            }
        }
    }

    private suspend fun pullOnce(info: CallInfo) {
        // 1) 权威状态
        val stateResp = get("/${info.callId}?token=${info.token}")
        val call = stateResp?.optJSONObject("call")
        if (call != null) {
            val serverState = call.optString("state")
            when (serverState) {
                "active" -> {
                    val s = _state.value
                    if (s is State.Outgoing && s.info.callId == info.callId) {
                        // socket 漏了 call:accepted —— 慢通道补上,主叫照常发 offer
                        scope.launch(Dispatchers.Main) {
                            val cur = _state.value
                            if (cur is State.Outgoing && cur.info.callId == info.callId) {
                                _state.value = State.Active(info, System.currentTimeMillis())
                                persistSnapshot(info, "active")
                                applyAudioMode()
                                engine?.createOffer()
                            }
                        }
                    }
                }
                "ended", "rejected", "missed", "cancelled" -> {
                    scope.launch(Dispatchers.Main) {
                        if (currentInfo()?.callId == info.callId) teardown(serverState)
                    }
                    return
                }
            }
        } else if (stateResp != null) {
            // 服务器权威否认这场通话(403/404 带 JSON 响应)——多见于服务端重启清掉内存态。
            // 与网络错误(stateResp==null,继续等恢复)严格区分:权威否认直接收场,杜绝僵尸通话界面。
            scope.launch(Dispatchers.Main) {
                if (currentInfo()?.callId == info.callId) teardown("call_lost")
            }
            return
        }
        // 2) 信令日志补拉(重叠窗口,seq 去重)
        val since = (highWatermarkSeq - 25).coerceAtLeast(0)
        val sigResp = get("/${info.callId}/signals?token=${info.token}&since=$since")
        val arr = sigResp?.optJSONArray("signals") ?: return
        val sorted = mutableListOf<Pair<Int, JSONObject>>()
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val body = row.optJSONObject("payload") ?: continue
            sorted.add(row.optInt("seq") to body)
        }
        sorted.sortBy { it.first }
        for ((seq, body) in sorted) {
            scope.launch(Dispatchers.Main) {
                val cur = currentInfo()
                if (cur?.callId == info.callId) applySignalOnce(seq, body, info)
            }
        }
    }

    private fun resetSeqTracking() {
        highWatermarkSeq = 0
        appliedSeqs.clear()
        appliedSeqSet.clear()
    }

    // ---------- 进程死亡恢复 ----------

    private fun prefs() = appContext?.getSharedPreferences("senanggo_call_state", Context.MODE_PRIVATE)

    private fun persistSnapshot(info: CallInfo, phase: String) {
        val p = prefs() ?: return
        val role = if (info.peerRole.isBlank()) "" else info.peerRole
        p.edit()
            .putString("callId", info.callId)
            .putInt("orderId", info.orderId)
            .putString("token", info.token)
            .putString("myRole", info.myRole)
            .putInt("peerUserId", info.peerUserId)
            .putString("peerRole", role)
            .putString("peerName", info.peerName)
            .putLong("expiresAt", info.expiresAtMs)
            .putString("phase", phase)
            .putLong("savedAt", System.currentTimeMillis())
            .apply()
    }

    private fun clearSnapshot() {
        prefs()?.edit()?.clear()?.apply()
    }

    /**
     * 进程被杀重启后:振铃中的通话可以完整恢复(重新拉界面/响铃);
     * 通话中的媒体已随进程死亡,主动向服务端 end 掉,避免僵尸通话。
     */
    private fun restoreAfterProcessDeath() {
        val p = prefs() ?: return
        val callId = p.getString("callId", null) ?: return
        if (callId.isBlank()) return
        val token = p.getString("token", null).orEmpty()
        val phase = p.getString("phase", null).orEmpty()
        val expiresAt = p.getLong("expiresAt", 0L)
        if (token.isBlank()) { clearSnapshot(); return }
        val info = CallInfo(
            callId = callId,
            orderId = p.getInt("orderId", 0),
            token = token,
            myRole = p.getString("myRole", null).orEmpty(),
            peerUserId = p.getInt("peerUserId", 0),
            peerRole = p.getString("peerRole", null).orEmpty(),
            peerName = p.getString("peerName", null).orEmpty(),
            expiresAtMs = expiresAt
        )
        scope.launch(Dispatchers.IO) {
            val resp = get("/$callId?token=$token")
            val call = resp?.optJSONObject("call")
            if (call == null) {
                // 网络失败:保留快照,下次启动再核;但若已明显过期直接清
                if (expiresAt > 0 && System.currentTimeMillis() > expiresAt + 60_000) clearSnapshot()
                return@launch
            }
            when (call.optString("state")) {
                "ringing" -> {
                    if (expiresAt > 0 && System.currentTimeMillis() > expiresAt) {
                        clearSnapshot()
                        return@launch
                    }
                    // 恢复引擎需要的 ICE 配置(join/invite 响应已随进程丢失,从刷新端点重取)
                    val iceResp = get("/$callId/ice?token=$token")
                    val ice = parseIceServers(iceResp?.optJSONArray("iceServers"))
                    when (phase) {
                        "outgoing" -> launch(Dispatchers.Main) {
                            if (_state.value !is State.Idle) return@launch
                            resetSeqTracking()
                            _state.value = State.Outgoing(info)
                            prepareEngine(ice)
                            startExpiryWatch(info)
                            startPullSync(info)
                        }
                        "incoming" -> launch(Dispatchers.Main) {
                            if (_state.value !is State.Idle) return@launch
                            resetSeqTracking()
                            _state.value = State.Incoming(info)
                            _incomingTrigger.value = info
                            prepareEngine(ice)
                            showIncomingCallNotification(info)
                            startRinging()
                            startExpiryWatch(info)
                            startPullSync(info)
                        }
                        else -> {
                            // active 阶段死的:媒体已不可能恢复,结束服务端通话
                            post("/$callId/end", JSONObject().put("token", token))
                            clearSnapshot()
                        }
                    }
                }
                "active" -> {
                    // 进程死时正在通话:引擎已灭,干净地结束服务端会话
                    post("/$callId/end", JSONObject().put("token", token))
                    clearSnapshot()
                }
                else -> clearSnapshot()
            }
        }
    }

    // ---------- 来电全屏通知(后台/锁屏 reliable 拉起,对标 WhatsApp) ----------
    private val callNotifId = 9101

    private fun showIncomingCallNotification(info: CallInfo) {
        val ctx = appContext ?: return
        runCatching {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(
                    android.app.NotificationChannel("senanggo_calls", "Calls", android.app.NotificationManager.IMPORTANCE_HIGH).apply {
                        description = "Incoming voice calls"
                        lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                    }
                )
            }
            val intent = Intent(ctx, CallActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            val pi = android.app.PendingIntent.getActivity(
                ctx, 0, intent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            )
            val notif = androidx.core.app.NotificationCompat.Builder(ctx, "senanggo_calls")
                .setSmallIcon(android.R.drawable.ic_menu_call)
                .setContentTitle(info.peerName.ifBlank { "Incoming call" })
                .setContentText("Voice call - tap to answer")
                .setCategory(androidx.core.app.NotificationCompat.CATEGORY_CALL)
                .setPriority(androidx.core.app.NotificationCompat.PRIORITY_MAX)
                .setOngoing(true)
                .setAutoCancel(false)
                .setFullScreenIntent(pi, true)
                .setContentIntent(pi)
                .build()
            nm.notify(callNotifId, notif)
        }
    }

    private fun cancelIncomingCallNotification() {
        val ctx = appContext ?: return
        runCatching {
            (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager).cancel(callNotifId)
        }
    }
    // ---------- 计时/铃声/音频 ----------

    private fun startExpiryWatch(info: CallInfo) {
        expiryJob?.cancel()
        expiryJob = scope.launch {
            // 振铃阶段到点未接 -> 自动结束;通话中由服务端 session 超时兜底
            while (isActive) {
                val s = _state.value
                if (s is State.Outgoing || s is State.Incoming) {
                    val exp = when (s) {
                        is State.Outgoing -> s.info.expiresAtMs
                        is State.Incoming -> s.info.expiresAtMs
                        else -> 0L
                    }
                    if (exp > 0 && System.currentTimeMillis() > exp) {
                        teardown("ring_timeout")
                        return@launch
                    }
                }
                delay(1000)
            }
        }
    }

    private fun startRinging() {
        val ctx = appContext ?: return
        runCatching {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ringtone = RingtoneManager.getRingtone(ctx, uri)?.apply {
                if (Build.VERSION.SDK_INT >= 28) isLooping = true
                play()
            }
        }
        runCatching {
            vibrator = if (Build.VERSION.SDK_INT >= 31) {
                (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION") ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (Build.VERSION.SDK_INT >= 26) {
                vibrator?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 800, 600), 0))
            } else {
                @Suppress("DEPRECATION") vibrator?.vibrate(longArrayOf(0, 800, 600), 0)
            }
        }
    }

    private fun stopRinging() {
        cancelIncomingCallNotification()
        runCatching { ringtone?.stop() }
        ringtone = null
        runCatching { vibrator?.cancel() }
    }

    private fun applyAudioMode() {
        val am = audioManager ?: return
        runCatching {
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            am.isSpeakerphoneOn = speakerOn
            if (Build.VERSION.SDK_INT >= 26) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    ).build()
                focusRequest = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(null, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN)
            }
        }
    }

    private fun releaseAudioMode() {
        val am = audioManager ?: return
        runCatching {
            am.isSpeakerphoneOn = false
            am.mode = AudioManager.MODE_NORMAL
            if (Build.VERSION.SDK_INT >= 26) {
                focusRequest?.let { am.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION") am.abandonAudioFocus(null)
            }
        }
    }

    fun toggleSpeaker(): Boolean {
        speakerOn = !speakerOn
        audioManager?.isSpeakerphoneOn = speakerOn
        return speakerOn
    }

    fun toggleMute(): Boolean {
        muted = !muted
        engine?.setMuted(muted)
        return muted
    }

    fun isSpeakerOn() = speakerOn
    fun isMuted() = muted

    private fun teardown(reason: String) {
        stopRinging()
        pendingInviteId = null
        expiryJob?.cancel()
        pullSyncJob?.cancel()
        iceWatchJob?.cancel()
        engine?.close()
        engine = null
        releaseAudioMode()
        speakerOn = true
        muted = false
        clearSnapshot()
        val info = currentInfo()
        if (info != null) {
            _state.value = State.Ending(info, reason)
        }
        scope.launch {
            delay(1200)
            _state.value = State.Idle
        }
    }
}
