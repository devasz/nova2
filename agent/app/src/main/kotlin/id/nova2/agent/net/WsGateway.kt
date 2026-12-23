package id.nova2.agent.net

import com.upokecenter.cbor.CBORObject
import com.upokecenter.cbor.CBORType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong

/** Gateway connection state (CONTRACTS §1). */
sealed class GatewayState {
    object Disconnected : GatewayState()
    object Connecting : GatewayState()
    data class Connected(val welcome: CBORObject?) : GatewayState()
    object Enrolled : GatewayState() // waiting for operator approval
    data class Denied(val reason: String) : GatewayState()
    object Revoked : GatewayState()
}

/**
 * OkHttp WS gateway: hello-first, 20s coroutine ping, 45s dead-connection watch,
 * exponential backoff with full jitter ([Backoff]), permanent stop on device_revoked.
 *
 * Uses [GatewayHooks] so no import of service/capture/telemetry classes is needed.
 */
class WsGateway(
    private val scope: CoroutineScope,
    private val identityProvider: suspend () -> String,
    private val signer: RequestSigner? = null,
    private val enrollment: Enrollment? = null,
    private val client: okhttp3.OkHttpClient? = null,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
    listenerOverride: Listener? = null,
) {
    interface Listener {
        /** Extra hello fields; return null for none. */
        suspend fun helloPayload(): CBORObject?
        fun onFrame(type: String, p: CBORObject?)
    }

    private val _state = MutableStateFlow<GatewayState>(GatewayState.Disconnected)
    val state: StateFlow<GatewayState> = _state.asStateFlow()

    private val _frames = MutableSharedFlow<Pair<String, CBORObject>>(extraBufferCapacity = 64)
    val frames: SharedFlow<Pair<String, CBORObject>> = _frames.asSharedFlow()

    val connected: Boolean get() = _state.value is GatewayState.Connected

    private var ws: okhttp3.WebSocket? = null
    private var listener: Listener? = listenerOverride
    private val seq = AtomicLong(0)

    @Volatile private var url: String? = null
    @Volatile private var stopped = false

    @Volatile private var sigEnabled = false

    @Volatile private var lastFrameAt = 0L
    private var pingJob: kotlinx.coroutines.Job? = null
    private val loopJob = java.util.concurrent.atomic.AtomicReference<kotlinx.coroutines.Job?>(null)

    fun setListener(l: Listener) { listener = l }

    fun connect(url: String) {
        this.url = url
        stopped = false
        // Idempotent AND race-safe: 6 rapid connect() calls (FGS + keepalive workers) each
        // saw a null loopJob and stacked six reconnect loops, flapping the connection.
        val job = kotlinx.coroutines.Job()
        if (!loopJob.compareAndSet(null, job)) return
        loopJob.set(scope.launch(job) { runLoop() })
    }

    fun send(type: String, payload: CBORObject?, cid: String? = null) {
        val env = Envelope(
            t = type,
            seq = seq.getAndIncrement(),
            d = "", // stamped with deviceId when drained in the sender loop
            ts = nowMs(),
            n = signer?.newNonce() ?: "",
            cid = cid,
            p = payload,
        )
        outbox.trySend(env)
    }

    fun stop() {
        stopped = true
        pingJob?.cancel()
        loopJob.get()?.cancel()
        loopJob.set(null)
        ws?.close(1000, "client-stop")
        ws = null
        socketDead?.complete(Unit)
        _state.value = GatewayState.Disconnected
    }

    // --- internals ---------------------------------------------------------

    private suspend fun runLoop() {
        var attempt = 0
        while (!stopped) {
            val u = url ?: return
            _state.value = GatewayState.Connecting
            // Suspends until THIS socket fails/closes; without it the loop kept dialing
            // new sockets every backoff tick, each hello replacing the live one.
            socketDead = kotlinx.coroutines.CompletableDeferred()
            connectOnce(u)
            socketDead?.await()
            if (stopped) return
            when (val s = _state.value) {
                is GatewayState.Revoked, is GatewayState.Denied -> return
                else -> {}
            }
            attempt++
            delay(Backoff.delayMillis(attempt, random))
        }
    }

    @Volatile private var socketDead: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    private fun connectOnce(u: String) {
        val req = okhttp3.Request.Builder().url(u).build()
        val c = client ?: okhttp3.OkHttpClient.Builder().apply { CertPinner.apply(this) }.build()
        ws = c.newWebSocket(req, socketListener())
    }

    private fun socketListener() = object : okhttp3.WebSocketListener() {
        override fun onOpen(webSocket: okhttp3.WebSocket, response: okhttp3.Response) {
            lastFrameAt = nowMs()
            scope.launch { drainOutbox(webSocket) }
            startPingLoop(webSocket)
        }

        override fun onMessage(webSocket: okhttp3.WebSocket, bytes: okio.ByteString) {
            lastFrameAt = nowMs()
            val env = try { Envelope.decode(bytes.toByteArray()) } catch (_: Exception) { return }
            handleInbound(env)
        }

        override fun onFailure(webSocket: okhttp3.WebSocket, t: Throwable, response: okhttp3.Response?) {
            lastFrameAt = 0
            socketDead?.complete(Unit)
        }

        override fun onClosed(webSocket: okhttp3.WebSocket, code: Int, reason: String) {
            ReplayPolicy.onClose(code, reason)
            socketDead?.complete(Unit)
        }
    }

    private suspend fun drainOutbox(webSocket: okhttp3.WebSocket) {
        val ch = Channel<Envelope>(capacity = Channel.UNLIMITED)
        val oldCh = outbox
        outbox = ch
        oldCh.close()
        val deviceId = identityProvider()
        val hello = CBORObject.NewMap()
        hello.set("proto", CBORObject.FromObject(2L))
        val dev = CBORObject.NewMap()
        dev.set("model", CBORObject.FromObject(android.os.Build.MODEL))
        dev.set("manufacturer", CBORObject.FromObject(android.os.Build.MANUFACTURER))
        dev.set("sdkInt", CBORObject.FromObject(android.os.Build.VERSION.SDK_INT.toLong()))
        dev.set("appVer", CBORObject.FromObject("2.0.0"))
        hello.set("device", dev)
        LabToken.token?.let { hello.set("token", CBORObject.FromObject(it)) }
        // R8 account fields (kept from the 2025 reference protocol).
        hello.set("downloadSiteId", CBORObject.FromObject("lab"))
        hello.set("apkOwnerSource", CBORObject.FromObject("apk_build"))
        hello.set("apkAccountId", CBORObject.FromObject("account_nova2_lab"))
        hello.set("apkAccountName", CBORObject.FromObject("operator"))
        sendNow(webSocket, Envelope(t = "hello", seq = 0, d = deviceId, ts = nowMs(), n = signer?.newNonce() ?: "", p = hello))
        listener?.helloPayload() // allow hooks to pre-warm; no extra wire frame

        // then queue drain
        for (env in ch) {
            if (stopped) break
            env.d = deviceId
            if (sigEnabled && signer != null) signer.sign(env)
            sendNow(webSocket, env)
        }
    }

    private fun sendNow(webSocket: okhttp3.WebSocket, env: Envelope) {
        webSocket.send(okio.ByteString.of(*env.encode()))
    }

    private fun startPingLoop(webSocket: okhttp3.WebSocket) {
        pingJob?.cancel()
        pingJob = scope.launch {
            while (isActive) {
                delay(20_000)
                if (nowMs() - lastFrameAt > 45_000) {
                    webSocket.close(1000, "dead-connection")
                    return@launch
                }
                val env = Envelope(
                    t = "ping", seq = seq.getAndIncrement(),
                    d = runCatching { kotlinx.coroutines.runBlocking { identityProvider() } }.getOrDefault(""),
                    ts = nowMs(), n = signer?.newNonce() ?: "",
                )
                if (sigEnabled && signer != null) signer.sign(env)
                sendNow(webSocket, env)
            }
        }
    }

    private fun handleInbound(env: Envelope) {
        scope.launch {
            when (env.t) {
                "welcome" -> {
                    _state.value = GatewayState.Connected(env.p)
                    // Server is the source of truth for enrollment; a persisted local
                    // "approved" flag goes stale when the server registry resets.
                    val enrolledField = env.p?.get("enrolled")
                    val serverEnrolled = enrolledField?.AsBoolean() == true
                    sigEnabled = serverEnrolled
                    if (!serverEnrolled && enrollment != null) {
                        _state.value = GatewayState.Enrolled
                        sendNow(
                            requireNotNull(ws),
                            Envelope(
                                t = "enroll.request", seq = seq.getAndIncrement(), d = identityProvider(),
                                ts = nowMs(), n = signer?.newNonce() ?: "", p = enrollment.requestPayload(),
                            ),
                        )
                    }
                }
                "enroll.pending" -> _state.value = GatewayState.Enrolled
                "enroll.granted" -> {
                    enrollment?.markGranted()
                    sigEnabled = true
                    _state.value = GatewayState.Connected(env.p)
                }
                "enroll.denied" -> _state.value = GatewayState.Denied(env.p?.get("reason")?.AsString() ?: "denied")
                "device_revoked" -> {
                    enrollment?.clear()
                    stopped = true
                    ws?.close(1000, "revoked")
                    _state.value = GatewayState.Revoked
                }
                else -> _frames.emit(env.t to (env.p ?: CBORObject.Null))
            }
            // Only handshake/lifecycle frames reach the listener; device frames are
            // delivered once via `frames` (service collects them) — no double handling.
            if (env.t in HANDSHAKE_TYPES) listener?.onFrame(env.t, env.p)
        }
    }

    // Per-connection queue: send() pushes to the ACTIVE channel; drainOutbox closes the
    // previous one so zombie drainers from replaced sockets can't eat outgoing frames.
    @Volatile private var outbox = Channel<Envelope>(capacity = Channel.UNLIMITED)

    companion object {
        private val HANDSHAKE_TYPES = setOf("welcome", "enroll.pending", "enroll.granted", "enroll.denied", "device_revoked")
    }
}
