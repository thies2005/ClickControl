package com.ankiride.bridge.mywhoosh

import com.ankiride.bridge.core.DiagnosticLogger
import com.ankiride.bridge.core.LogCategory
import com.ankiride.bridge.core.MyWhooshAction
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.BindException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** Publishes the port MyWhoosh should connect to; both platforms do this over mDNS. */
interface OpenBikePortPublisher {
    fun publish(port: Int)

    fun unpublish()

    companion object {
        /** For callers that make the port known some other way. */
        val NONE: OpenBikePortPublisher = object : OpenBikePortPublisher {
            override fun publish(port: Int) = Unit
            override fun unpublish() = Unit
        }
    }
}

/** Timeouts and limits of the link. The defaults are the protocol's; tests shorten them. */
data class OpenBikeServerOptions(
    val maxClients: Int = OpenBikeProtocol.MAX_CLIENTS,
    val identifyTimeoutMs: Long = OpenBikeProtocol.IDENTIFY_TIMEOUT_MS,
    val frameTimeoutMs: Long = OpenBikeProtocol.FRAME_TIMEOUT_MS,
    val heartbeatIntervalMs: Long = OpenBikeProtocol.HEARTBEAT_INTERVAL_MS,
    val commandMaxAgeMs: Long = OpenBikeProtocol.COMMAND_MAX_AGE_MS,
    val writeTimeoutMs: Long = OpenBikeProtocol.WRITE_TIMEOUT_MS,
    val pressHoldMs: Long = OpenBikeProtocol.PRESS_HOLD_MS,
    val maxHoldDurationMs: Long = OpenBikeProtocol.MAX_HOLD_DURATION_MS,
    val holdPollIntervalMs: Long = OpenBikeProtocol.HOLD_POLL_INTERVAL_MS
)

/** What the server knows about one connected client. */
data class OpenBikeClientSnapshot(
    val peerHost: String,
    /** Lowercased; null until the client named itself. */
    val appId: String?,
    val appVersion: String?,
    val buttons: Set<Int>,
    /** How long ago the last byte from this client arrived. */
    val silentForMs: Long,
    val keepAlive: Boolean,
    val soTimeoutMs: Int
)

/**
 * The OpenBikeControl TCP server that MyWhoosh connects to, shared by desktop and Android. The
 * platform layers only supply the [scope] to run on and the [portPublisher] that advertises the
 * port over mDNS.
 *
 * Commands only ever go to clients that named themselves as MyWhoosh, and only the buttons they
 * advertised. Client admission, same-device MyWhoosh deduplication, the reconnection guard and the
 * port fallback are adapted from `Shifter` and `listen` in benoitzelsmann/swift-click at
 * e517a2dc28b7a6a2ba568389f2964a8e3ccee5a9 (GPL-3.0).
 *
 * All socket work is blocking and runs on [Dispatchers.IO]; the scope decides when it is cancelled.
 */
class OpenBikeControlServer(
    private val scope: CoroutineScope,
    private val portPublisher: OpenBikePortPublisher = OpenBikePortPublisher.NONE,
    serviceName: String = "",
    private val options: OpenBikeServerOptions = OpenBikeServerOptions(),
    private val clockMs: () -> Long = OpenBikeProtocol::monotonicNowMs
) {
    private class Session(
        val socket: Socket,
        /** Normalized peer address: two connections from it count as the same device. */
        val peerHost: String,
        val joinedAtMs: Long,
        /** Deadline for the first 0x04; only meaningful while [appInfo] is null. */
        val identifyDeadlineMs: Long
    ) {
        @Volatile var appInfo: OpenBikeAppInfo? = null
        @Volatile var lastReceivedAtMs: Long = joinedAtMs
        @Volatile var closed: Boolean = false
        var readerJob: Job? = null
        val isMyWhoosh: Boolean get() = appInfo?.isMyWhoosh == true

        /** One blocking write, serialized with every other writer on this socket. Never throws. */
        fun writeBlocking(bytes: ByteArray): Boolean {
            if (closed) return false
            return try {
                val out: OutputStream = socket.getOutputStream()
                synchronized(out) {
                    out.write(bytes)
                    out.flush()
                }
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    /** At most [MAX_LINES_PER_WINDOW] repetitive lines per client per second, so a chatty peer cannot flood the log. */
    private class SessionLog(private val clockMs: () -> Long) {
        private var windowStartMs = Long.MIN_VALUE
        private var lines = 0

        private companion object {
            const val LOG_WINDOW_MS = 1_000L
            const val MAX_LINES_PER_WINDOW = 20
        }

        private fun allow(): Boolean {
            val now = clockMs()
            if (now - windowStartMs >= LOG_WINDOW_MS) {
                windowStartMs = now
                lines = 0
            }
            return ++lines <= MAX_LINES_PER_WINDOW
        }

        fun info(message: String) {
            if (allow()) DiagnosticLogger.info(LogCategory.MYWHOOSH, message)
        }

        fun warn(message: String) {
            if (allow()) DiagnosticLogger.warn(LogCategory.MYWHOOSH, message)
        }
    }

    private val lock = Any()
    private val publishLock = Any()
    private val serviceLabel = if (serviceName.isEmpty()) "" else " '$serviceName'"
    private val logTag = "OpenBikeControl$serviceLabel"

    /** Bumped by every start and stop; the work of an earlier run notices and steps aside. */
    private var runGeneration = 0L
    private var requestedPort: Int? = null
    private var acceptJob: Job? = null
    @Volatile private var serverSocket: ServerSocket? = null

    /**
     * Bumped whenever MyWhoosh names itself and whenever the server restarts. A command captures it
     * when it is queued; if it changed by the time the command's turn comes, MyWhoosh reconnected in
     * between and the command is stale.
     */
    private var commandGeneration = 0L

    /** Connected clients in join order, oldest first. */
    private val sessions = CopyOnWriteArrayList<Session>()
    private val buttonLocks = ConcurrentHashMap<Int, Mutex>()

    private val _connectedClientCountFlow = MutableStateFlow(0)
    val connectedClientCountFlow: StateFlow<Int> = _connectedClientCountFlow.asStateFlow()

    private val _connectedAppInfo = MutableStateFlow<String?>(null)
    val connectedAppInfo: StateFlow<String?> = _connectedAppInfo.asStateFlow()

    private val _isServerRunningFlow = MutableStateFlow(false)
    val isServerRunningFlow: StateFlow<Boolean> = _isServerRunningFlow.asStateFlow()

    private val _boundPortFlow = MutableStateFlow<Int?>(null)
    val boundPortFlow: StateFlow<Int?> = _boundPortFlow.asStateFlow()

    private val _lastServerErrorFlow = MutableStateFlow<String?>(null)
    val lastServerErrorFlow: StateFlow<String?> = _lastServerErrorFlow.asStateFlow()

    fun boundPort(): Int? = _boundPortFlow.value

    /**
     * The port the running or starting server was asked for; null once it is stopped. Unlike
     * [boundPort] it does not change when the requested port was taken and a free one was used
     * instead, so callers that restart the server on a configuration change compare against this.
     */
    fun requestedPort(): Int? = synchronized(lock) { requestedPort }

    fun connectedClientCount(): Int = sessions.size

    /** Any accepted client, including one that has not named itself yet. */
    fun hasConnectedClients(): Boolean = sessions.isNotEmpty()

    /** A client that named itself as MyWhoosh. Only such clients are sent commands. */
    fun hasMyWhooshClient(): Boolean = sessions.any { it.isMyWhoosh }

    fun connectedClients(): List<OpenBikeClientSnapshot> {
        val now = clockMs()
        return sessions.map { session ->
            val info = session.appInfo
            OpenBikeClientSnapshot(
                peerHost = session.peerHost,
                appId = info?.appId,
                appVersion = info?.appVersion,
                buttons = info?.buttons.orEmpty(),
                silentForMs = (now - session.lastReceivedAtMs).coerceAtLeast(0L),
                keepAlive = runCatching { session.socket.keepAlive }.getOrDefault(false),
                soTimeoutMs = runCatching { session.socket.soTimeout }.getOrDefault(0)
            )
        }
    }

    /**
     * Whether the connected MyWhoosh build can act on [opcode]: true when any MyWhoosh client
     * advertises the opcode or did not restrict itself, false when MyWhoosh is connected but none of
     * its clients advertise it, and null when no MyWhoosh client is connected at all.
     */
    fun supports(opcode: Int): Boolean? {
        val advertised = sessions.filter { it.isMyWhoosh }.mapNotNull { it.appInfo }
        if (advertised.isEmpty()) return null
        return advertised.any { it.buttons.isEmpty() || opcode in it.buttons }
    }

    fun supports(action: MyWhooshAction): Boolean? = supports(action.openBikeOpcode.toInt() and 0xFF)

    /**
     * Starts listening. Returns false, and does nothing, while a server is running or still
     * starting. A port that is taken or reserved gives way to a free one, which then is the port
     * that gets published.
     */
    fun startServer(port: Int = OpenBikeProtocol.DEFAULT_PORT, bindLocalhostOnly: Boolean = false): Boolean {
        synchronized(lock) {
            if (acceptJob?.isActive == true || serverSocket != null) return false
            val run = ++runGeneration
            val predecessor = acceptJob
            requestedPort = port
            commandGeneration++
            _lastServerErrorFlow.value = null
            acceptJob = scope.launch {
                // Let a server that is being replaced finish closing its socket first, so that
                // binding the same port again does not collide with it.
                predecessor?.join()
                serve(run, port, bindLocalhostOnly)
            }
            return true
        }
    }

    fun stopServer() {
        val leftover: List<Session>
        val socket: ServerSocket?
        synchronized(lock) {
            ++runGeneration
            acceptJob?.cancel()
            socket = serverSocket
            serverSocket = null
            requestedPort = null
            commandGeneration++
            _isServerRunningFlow.value = false
            _boundPortFlow.value = null
            _lastServerErrorFlow.value = null
            leftover = sessions.toList()
            leftover.forEach { detachLocked(it) }
            sessions.clear()
            publishClientCountLocked()
        }
        synchronized(publishLock) {
            runCatching { portPublisher.unpublish() }
        }
        leftover.forEach { runCatching { it.socket.close() } }
        runCatching { socket?.close() }
    }

    fun close() = stopServer()

    /**
     * Sends a button as a press, held for the configured time, then a release, to every MyWhoosh
     * client that advertises the button. Returns whether the press reached at least one of them.
     *
     * Commands for the same button take turns. One that waited behind its own button, or through a
     * MyWhoosh reconnection, for longer than [OpenBikeServerOptions.commandMaxAgeMs] is discarded
     * rather than fired late at the new session.
     */
    suspend fun sendAction(ip: String, port: Int, action: MyWhooshAction): Boolean {
        if (!LanAddressValidator.isLocalOrLanAddress(ip)) return false
        // Captured as the command is queued, before it may have to wait for its button.
        val queuedAtMs = clockMs()
        val queuedGeneration = synchronized(lock) { commandGeneration }
        val opcode = action.openBikeOpcode.toInt() and 0xFF
        return withContext(Dispatchers.IO) {
            buttonLocks.getOrPut(opcode) { Mutex() }.withLock {
                sendPulse(opcode, action, queuedGeneration, queuedAtMs)
            }
        }
    }

    /**
     * Keeps a button pressed (`[0x01, opcode, 0x01]`) until [releaseSignal] completes, the client
     * disconnects, MyWhoosh reconnects (`commandGeneration` changes), the coroutine is cancelled,
     * or [maxDurationMs] elapses — and always sends `[0x01, opcode, 0x00]` in a [NonCancellable]
     * `finally` block so MyWhoosh never gets stuck steering.
     *
     * Adapted from `Shifter.hold` in benoitzelsmann/swift-click at
     * e517a2dc28b7a6a2ba568389f2964a8e3ccee5a9 (GPL-3.0).
     */
    suspend fun holdAction(
        ip: String,
        port: Int,
        action: MyWhooshAction,
        releaseSignal: CompletableDeferred<Unit>,
        maxDurationMs: Long = options.maxHoldDurationMs
    ): Boolean {
        if (!LanAddressValidator.isLocalOrLanAddress(ip)) return false
        val queuedAtMs = clockMs()
        val queuedGeneration = synchronized(lock) { commandGeneration }
        val opcode = action.openBikeOpcode.toInt() and 0xFF
        return withContext(Dispatchers.IO) {
            buttonLocks.getOrPut(opcode) { Mutex() }.withLock {
                sendHold(opcode, action, queuedGeneration, queuedAtMs, releaseSignal, maxDurationMs)
            }
        }
    }

    private suspend fun sendHold(
        opcode: Int,
        action: MyWhooshAction,
        queuedGeneration: Long,
        queuedAtMs: Long,
        releaseSignal: CompletableDeferred<Unit>,
        maxDurationMs: Long
    ): Boolean {
        if (releaseSignal.isCompleted) return false
        val currentGeneration = synchronized(lock) { commandGeneration }
        val ageMs = clockMs() - queuedAtMs
        if (queuedGeneration != currentGeneration || ageMs > options.commandMaxAgeMs) {
            val why = if (queuedGeneration != currentGeneration) "after a reconnection" else "after waiting $ageMs ms"
            fail("Hold command 0x%02X (%s) was discarded $why".format(opcode, action))
            return false
        }
        val game = synchronized(lock) {
            sessions.mapNotNull { session -> session.appInfo?.takeIf { it.isMyWhoosh }?.let { session to it } }
        }
        val targets = game.filter { (_, info) -> info.buttons.isEmpty() || opcode in info.buttons }
        if (targets.isEmpty()) {
            if (game.isNotEmpty()) {
                val builds = game.map { it.second.appVersion }.distinct().joinToString(", ")
                fail("The connected MyWhoosh ($builds) does not support command 0x%02X (%s)".format(opcode, action.displayName))
            }
            return false
        }

        val press = OpenBikeProtocol.buttonPacket(action, pressed = true)
        val release = OpenBikeProtocol.buttonPacket(action, pressed = false)
        var pressed: List<Session> = emptyList()
        val candidates = targets.map { it.first }
        val startedAtMs = clockMs()
        try {
            pressed = candidates.filter { writeWithin(it, press) }
            if (pressed.isEmpty()) {
                fail("MyWhoosh transmission failed")
                return false
            }
            _lastServerErrorFlow.value = null
            DiagnosticLogger.info(
                LogCategory.MYWHOOSH,
                "Sent OpenBikeControl 0x01 HOLD START [${hex(press)}] (${action.name})"
            )
            while (
                !releaseSignal.isCompleted &&
                synchronized(lock) { commandGeneration == queuedGeneration } &&
                pressed.any { !it.closed && sessions.contains(it) } &&
                (clockMs() - startedAtMs) < maxDurationMs
            ) {
                withTimeoutOrNull(options.holdPollIntervalMs) { releaseSignal.await() }
            }
        } finally {
            val toRelease = if (pressed.isEmpty()) candidates else pressed
            withContext(NonCancellable) {
                toRelease.forEach { writeWithin(it, release) }
            }
            DiagnosticLogger.info(
                LogCategory.MYWHOOSH,
                "Sent OpenBikeControl 0x01 HOLD RELEASE [${hex(release)}] (${action.name}) after ${clockMs() - startedAtMs}ms"
            )
        }
        return true
    }

    private suspend fun sendPulse(
        opcode: Int,
        action: MyWhooshAction,
        queuedGeneration: Long,
        queuedAtMs: Long
    ): Boolean {
        val currentGeneration = synchronized(lock) { commandGeneration }
        val ageMs = clockMs() - queuedAtMs
        if (queuedGeneration != currentGeneration || ageMs > options.commandMaxAgeMs) {
            val why = if (queuedGeneration != currentGeneration) "after a reconnection" else "after waiting $ageMs ms"
            fail("Command 0x%02X (%s) was discarded $why".format(opcode, action))
            return false
        }
        // Only MyWhoosh is sent commands, and only the buttons it says it can act on; a client
        // that advertised no list is taken to support all of them.
        val game = synchronized(lock) {
            sessions.mapNotNull { session -> session.appInfo?.takeIf { it.isMyWhoosh }?.let { session to it } }
        }
        val targets = game.filter { (_, info) -> info.buttons.isEmpty() || opcode in info.buttons }
        if (targets.isEmpty()) {
            if (game.isNotEmpty()) {
                val builds = game.map { it.second.appVersion }.distinct().joinToString(", ")
                fail("The connected MyWhoosh ($builds) does not support command 0x%02X (%s)".format(opcode, action.displayName))
            }
            return false
        }

        val press = OpenBikeProtocol.buttonPacket(action, pressed = true)
        val release = OpenBikeProtocol.buttonPacket(action, pressed = false)
        // The clients that took the press, once they all had it.
        var pressed: List<Session> = emptyList()
        val candidates = targets.map { it.first }
        try {
            pressed = candidates.filter { writeWithin(it, press) }
            if (pressed.isEmpty()) {
                fail("MyWhoosh transmission failed")
                return false
            }
            _lastServerErrorFlow.value = null
            DiagnosticLogger.info(
                LogCategory.MYWHOOSH,
                "Sent OpenBikeControl 0x01 PRESS [${hex(press)}] (${action.name}) -> holding ${options.pressHoldMs}ms"
            )
            delay(options.pressHoldMs)
        } finally {
            // Sent even when the command is cancelled, so that MyWhoosh is not left with a held
            // button. A command cancelled while its press was still being written does not know
            // which clients took it, so every candidate gets the release: one for a button that was
            // never pressed does no harm.
            val toRelease = if (pressed.isEmpty()) candidates else pressed
            withContext(NonCancellable) { toRelease.forEach { writeWithin(it, release) } }
        }
        return true
    }

    /** Records why a command did not go out; shown by the UI and cleared by the next success. */
    private fun fail(message: String) {
        _lastServerErrorFlow.value = message
        DiagnosticLogger.warn(LogCategory.MYWHOOSH, message)
    }

    /**
     * Writes to one client and gives up after [OpenBikeServerOptions.writeTimeoutMs]. A blocking
     * socket write cannot be interrupted, so it runs in [scope] and a client that stopped reading
     * is closed instead, which is what makes its pending write return.
     */
    private suspend fun writeWithin(session: Session, bytes: ByteArray): Boolean {
        if (session.closed) return false
        val writer = scope.async(Dispatchers.IO) { session.writeBlocking(bytes) }
        val written = try {
            withTimeout(options.writeTimeoutMs) { writer.await() }
        } catch (_: TimeoutCancellationException) {
            dropSession(session, "it stopped accepting data, so it was closed")
            return false
        } catch (_: CancellationException) {
            // This server's own scope is gone. A caller that is still running just sees the write fail.
            currentCoroutineContext().ensureActive()
            return false
        }
        if (!written) dropSession(session, "its connection broke while it was being written to")
        return written
    }

    private suspend fun serve(run: Long, port: Int, bindLocalhostOnly: Boolean) {
        var owned: ServerSocket? = null
        // Cancelling the scope cannot interrupt a blocking accept(); closing the socket can. That
        // is what lets this run end, and put its clients away, when the scope dies without a stop.
        var onScopeDeath: DisposableHandle? = null
        try {
            val server = withContext(Dispatchers.IO) { bind(port, bindLocalhostOnly) }
            owned = server
            onScopeDeath = scope.coroutineContext[Job]?.invokeOnCompletion { runCatching { server.close() } }
            currentCoroutineContext().ensureActive()
            val boundPort = server.localPort
            synchronized(lock) {
                if (run != runGeneration) {
                    return // stopped before the bind landed; `finally` closes it
                }
                if (boundPort != port) {
                    DiagnosticLogger.warn(
                        LogCategory.MYWHOOSH,
                        "$logTag port $port is already in use or reserved by the system; listening on port " +
                            "$boundPort instead. MyWhoosh finds it through mDNS; to pair by hand, use that port."
                    )
                }
                DiagnosticLogger.info(
                    LogCategory.MYWHOOSH,
                    "$logTag TCP server listening on ${server.inetAddress.hostAddress}:$boundPort"
                )
                serverSocket = server
            }
            // Advertise over mDNS outside the state lock (and never when bound to localhost only)
            // before reporting the port as bound, re-checking runGeneration afterwards in case
            // stopServer() raced with publish().
            val stoppedDuringPublish = synchronized(publishLock) {
                val stillCurrentBefore = synchronized(lock) { run == runGeneration }
                if (!stillCurrentBefore) {
                    true
                } else {
                    if (!bindLocalhostOnly) {
                        runCatching { portPublisher.publish(boundPort) }.onFailure { e ->
                            DiagnosticLogger.warn(LogCategory.MYWHOOSH, "$logTag could not advertise port $boundPort: ${e.message}")
                        }
                    }
                    val stillCurrentAfter = synchronized(lock) {
                        if (run != runGeneration) {
                            false
                        } else {
                            _isServerRunningFlow.value = true
                            _boundPortFlow.value = boundPort
                            _lastServerErrorFlow.value = null
                            true
                        }
                    }
                    if (!stillCurrentAfter && !bindLocalhostOnly) {
                        runCatching { portPublisher.unpublish() }
                    }
                    !stillCurrentAfter
                }
            }
            if (stoppedDuringPublish) {
                return
            }
            coroutineScope {
                val heartbeat = launch { heartbeatLoop() }
                try {
                    acceptLoop(server, run)
                } finally {
                    heartbeat.cancel()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (run == runGeneration) {
                val message = "$logTag could not listen on port $port, nor on any free port " +
                    "(${e.message}). Change the port in Settings."
                _lastServerErrorFlow.value = message
                DiagnosticLogger.error(LogCategory.MYWHOOSH, message)
            }
        } finally {
            onScopeDeath?.dispose()
            runCatching { owned?.close() }
            finishRun(run)
        }
    }

    /**
     * Binds [port], or any free port when the requested one is unavailable: another program holds
     * it (EADDRINUSE), it is privileged (EACCES), or Windows keeps it in an excluded range
     * (WSAEACCES, as with Hyper-V, WSL and Docker). Each of these surfaces as a [BindException].
     */
    private fun bind(port: Int, bindLocalhostOnly: Boolean): ServerSocket {
        val address = InetAddress.getByName(if (bindLocalhostOnly) "127.0.0.1" else "0.0.0.0")
        return try {
            ServerSocket(port, BACKLOG, address)
        } catch (e: BindException) {
            if (port == 0) throw e
            ServerSocket(0, BACKLOG, address)
        }
    }

    private suspend fun acceptLoop(server: ServerSocket, run: Long) {
        while (true) {
            currentCoroutineContext().ensureActive()
            val client = withContext(Dispatchers.IO) {
                server.accept().also { accepted ->
                    // Stopped while this connection was coming in: nobody will take it, and a
                    // blocking accept() cannot be interrupted, so see it closed here.
                    if (!isActive) runCatching { accepted.close() }
                }
            }
            admit(run, client)
        }
    }

    /** Repeats the status packet to everyone, so a dead link surfaces as a failed write rather than a silent client. */
    private suspend fun heartbeatLoop() {
        while (true) {
            delay(options.heartbeatIntervalMs)
            val targets = sessions.toList()
            if (targets.isEmpty()) continue
            coroutineScope {
                // One client that stopped reading must not hold up the others.
                targets.map { client -> async { writeWithin(client, OpenBikeProtocol.heartbeatPacket()) } }.awaitAll()
            }
        }
    }

    private fun admit(run: Long, socket: Socket) {
        val peerHost = runCatching {
            LanAddressValidator.normalizeIpv4MappedHost(socket.inetAddress?.hostAddress.orEmpty())
        }.getOrDefault("")
        var evicted: Session? = null

        /**
         * Takes the newcomer in, or returns null to have it refused; every refusal ends with the
         * socket being closed by [admit], so none of these paths may return out of that function.
         */
        fun takeIn(): Session? {
            if (run != runGeneration || serverSocket == null) {
                return null // stopped while this connection was coming in
            }
            if (!LanAddressValidator.isLocalOrLanAddress(peerHost)) {
                DiagnosticLogger.warn(LogCategory.MYWHOOSH, "Rejected non-LAN socket from $peerHost")
                return null
            }
            if (!configureSocket(socket)) {
                return null
            }
            sessions.removeAll { it.closed }
            if (sessions.size >= options.maxClients) {
                // Make room by closing the oldest client that is not the game; never MyWhoosh.
                val spare = sessions.filter { !it.isMyWhoosh }.minByOrNull { it.joinedAtMs }
                if (spare == null) {
                    DiagnosticLogger.warn(
                        LogCategory.MYWHOOSH,
                        "Connection refused from $peerHost: too many clients (${sessions.size})"
                    )
                    return null
                }
                DiagnosticLogger.warn(
                    LogCategory.MYWHOOSH,
                    "Too many clients: closing the oldest one that is not MyWhoosh (${spare.peerHost})"
                )
                evicted = spare
            }
            val now = clockMs()
            return Session(socket, peerHost, now, now + options.identifyTimeoutMs).also { session ->
                sessions.add(session)
                evicted?.let { spare ->
                    sessions.remove(spare)
                    detachLocked(spare)
                }
                publishClientCountLocked()
                session.readerJob = scope.launch { runSession(session) }
            }
        }

        val admitted = synchronized(lock) { takeIn() }
        evicted?.let { spare ->
            runCatching { spare.socket.close() }
            DiagnosticLogger.info(
                LogCategory.MYWHOOSH,
                "MyWhoosh client ${spare.peerHost} disconnected: replaced to make room for $peerHost"
            )
        }
        if (admitted == null) {
            runCatching { socket.close() }
        } else {
            DiagnosticLogger.info(
                LogCategory.MYWHOOSH,
                "MyWhoosh client connected from $peerHost (clients=${sessions.size})"
            )
        }
    }

    private fun configureSocket(socket: Socket): Boolean = try {
        socket.tcpNoDelay = true
        socket.keepAlive = true
        socket.soTimeout = OpenBikeProtocol.CLIENT_SO_TIMEOUT_MS
        true
    } catch (_: SocketException) {
        false
    }

    /** Reads one client's frames until it disconnects, fails to name itself in time, or is dropped. */
    private suspend fun runSession(session: Session) {
        var reason: String? = null
        try {
            withContext(Dispatchers.IO) { sessionLoop(session) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: OpenBikeFrameTimeoutException) {
            reason = e.message
        } catch (e: OpenBikeProtocolException) {
            reason = "it sent ${e.message}, so its framing could no longer be trusted"
            DiagnosticLogger.warn(
                LogCategory.MYWHOOSH,
                "MyWhoosh client ${session.peerHost} closed: ${e.message}"
            )
        } catch (e: IOException) {
            reason = if (e is EOFException) "it closed the connection" else "its connection broke (${e.message})"
        } finally {
            dropSession(session, reason)
        }
    }

    private suspend fun sessionLoop(session: Session) {
        if (session.closed) {
            return
        }
        val log = SessionLog(clockMs)
        if (!writeWithin(session, OpenBikeProtocol.heartbeatPacket())) {
            throw IOException("the status packet could not be written")
        }
        val reader = OpenBikeFrameReader(SocketOpenBikeByteSource(session.socket), clockMs, options.frameTimeoutMs)
        while (true) {
            currentCoroutineContext().ensureActive()
            // A client that has not named itself gets one deadline for everything it sends; once
            // it has, it may stay silent for as long as it likes.
            val identifyDeadlineMs = if (session.appInfo == null) session.identifyDeadlineMs else null
            val frame = reader.nextFrame(identifyDeadlineMs)
            session.lastReceivedAtMs = clockMs()
            when (frame) {
                OpenBikeInboundFrame.Keepalive -> Unit
                is OpenBikeInboundFrame.AppInfo -> identified(session, frame.info, log)
                is OpenBikeInboundFrame.Haptic ->
                    log.info("MyWhoosh confirmed action with 0x03 Haptic packet: [${hex(frame.payload)}]")
                is OpenBikeInboundFrame.Unknown ->
                    log.warn("Unknown MyWhoosh message type 0x%02X from ${session.peerHost} ignored".format(frame.type))
            }
        }
    }

    private fun identified(session: Session, info: OpenBikeAppInfo, log: SessionLog) {
        val replaced: List<Session> = synchronized(lock) {
            if (session.closed || !sessions.contains(session)) {
                return
            }
            val wasIdentified = session.appInfo != null
            session.appInfo = info
            // MyWhoosh restarting on the same device replaces its stale connection. Another device
            // naming itself MyWhoosh must not be able to disconnect the game: both stay connected.
            val stale = if (info.isMyWhoosh) {
                sessions.filter { it !== session && it.isMyWhoosh && it.peerHost == session.peerHost }
            } else {
                emptyList()
            }
            if (!wasIdentified && info.isMyWhoosh) {
                commandGeneration++
                _lastServerErrorFlow.value = null
            }
            publishClientCountLocked()
            stale
        }
        replaced.forEach { stale ->
            dropSession(stale, "replaced by a new MyWhoosh connection from ${stale.peerHost}")
        }
        log.info(
            "Application ${info.appId} (${info.appVersion}) from ${session.peerHost}, buttons: " +
                "[${info.buttons.sorted().joinToString(" ") { "%02X".format(it) }}]"
        )
    }

    /** Removes a client and closes it. [reason] is logged only when this call is what ended the session. */
    private fun dropSession(session: Session, reason: String?) {
        synchronized(lock) {
            if (!sessions.remove(session)) {
                return
            }
            detachLocked(session)
            publishClientCountLocked()
        }
        runCatching { session.socket.close() }
        if (reason != null) {
            DiagnosticLogger.info(LogCategory.MYWHOOSH, "MyWhoosh client ${session.peerHost} disconnected: $reason")
        }
    }

    private fun detachLocked(session: Session) {
        session.closed = true
        session.readerJob?.cancel()
    }

    /**
     * Publishes the client count and the named application. Called with [lock] held, as the last
     * step of every change to [sessions], and the count goes out last: once a caller sees a new
     * count, everything else about the clients already reflects that change.
     */
    private fun publishClientCountLocked() {
        val named = sessions.firstOrNull { it.isMyWhoosh } ?: sessions.firstOrNull { it.appInfo != null }
        _connectedAppInfo.value = named?.appInfo?.display
        _connectedClientCountFlow.value = sessions.size
    }

    /**
     * Puts everything away when a run ends on its own. A run that was ended by [stopServer], or
     * replaced by a newer start, was already put away there.
     */
    private fun finishRun(run: Long) {
        val leftover: List<Session>
        synchronized(lock) {
            if (run != runGeneration) {
                return
            }
            serverSocket = null
            requestedPort = null
            commandGeneration++
            _isServerRunningFlow.value = false
            _boundPortFlow.value = null
            leftover = sessions.toList()
            leftover.forEach { detachLocked(it) }
            sessions.clear()
            publishClientCountLocked()
        }
        synchronized(publishLock) {
            runCatching { portPublisher.unpublish() }
        }
        leftover.forEach { runCatching { it.socket.close() } }
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString(" ") { "%02X".format(it) }

    private companion object {
        const val BACKLOG = 50
    }
}
