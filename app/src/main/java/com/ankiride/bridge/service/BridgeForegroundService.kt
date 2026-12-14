package com.ankiride.bridge.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.ankiride.bridge.anki.AnkiActionDispatcherImpl
import com.ankiride.bridge.ble.ZwiftBleController
import com.ankiride.bridge.ble.PodKeepAlivePolicy
import com.ankiride.bridge.core.*
import com.ankiride.bridge.mywhoosh.MyWhooshNetworkDispatcherImpl
import com.ankiride.bridge.mywhoosh.OpenBikeControlClient
import com.ankiride.bridge.ui.MainActivity
import com.ankiride.bridge.ui.PresetSwitchActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

class BridgeForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "ankiride_bridge_channel"
        const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.ankiride.bridge.START"
        const val ACTION_UPDATE_CONFIG = "com.ankiride.bridge.UPDATE_CONFIG"
        const val ACTION_STOP = "com.ankiride.bridge.STOP"

        private val _isRunningFlow = MutableStateFlow(false)
        val isRunningFlow: StateFlow<Boolean> = _isRunningFlow.asStateFlow()

        private val _connectionStateFlow = MutableStateFlow(BleConnectionState.DISCONNECTED)
        val connectionStateFlow: StateFlow<BleConnectionState> = _connectionStateFlow.asStateFlow()

        private val _openBikeConnectedClientsFlow = MutableStateFlow(0)
        val openBikeConnectedClientsFlow: StateFlow<Int> = _openBikeConnectedClientsFlow.asStateFlow()

        private val _openBikeServerRunningFlow = MutableStateFlow(false)
        val openBikeServerRunningFlow: StateFlow<Boolean> = _openBikeServerRunningFlow.asStateFlow()

        private val _openBikeServerErrorFlow = MutableStateFlow<String?>(null)
        val openBikeServerErrorFlow: StateFlow<String?> = _openBikeServerErrorFlow.asStateFlow()

        private val _controllerNoticeFlow = MutableStateFlow<PodKeepAlivePolicy.Notice?>(null)
        /** Why the connected 4-Arrow controller does not work as expected; null while it does. */
        val controllerNoticeFlow: StateFlow<PodKeepAlivePolicy.Notice?> = _controllerNoticeFlow.asStateFlow()

        private val _presetSwitch = MutableStateFlow<String?>(null)
        val presetSwitch: StateFlow<String?> = _presetSwitch.asStateFlow()

        fun selectPreset(context: Context, id: String) {
            val config = if (_isRunningFlow.value) currentConfig else ButtonMappingStore.loadFullConfiguration(context)
            if (config.presets.none { it.id == id }) return
            val next = config.copy(activePresetId = id)
            ButtonMappingStore.saveFullConfiguration(context, next)
            if (_isRunningFlow.value) startService(context, next)
            _presetSwitch.value = id
        }

        fun consumePresetSwitch(id: String) {
            _presetSwitch.compareAndSet(id, null)
        }

        @Volatile var currentConfig: AppConfiguration = AppConfiguration()
            private set

        private var activeServiceInstance: BridgeForegroundService? = null

        fun startService(context: Context, config: AppConfiguration) {
            currentConfig = config
            val active = activeServiceInstance
            if (_isRunningFlow.value && active != null) {
                active.bleController?.updateConfiguration(config)
                active.syncOpenBikeServer()
                active.startForegroundWithNotification()
                val activeTarget = PresetStore.active(config)?.ankiTarget?.name ?: "NONE"
                DiagnosticLogger.info(
                    LogCategory.SYSTEM,
                    "Updated live configuration (preset='${PresetStore.activePresetName(config)}', ankiTarget=$activeTarget, mode=${config.podAssignment.name})"
                )
                return
            }
            val intent = Intent(context, BridgeForegroundService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopService(context: Context) {
            val intent = Intent(context, BridgeForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun triggerTestShift(action: MyWhooshAction) {
            val svc = activeServiceInstance ?: run {
                DiagnosticLogger.warn(LogCategory.MYWHOOSH, "Start Bridge first before testing $action")
                return
            }
            svc.serviceScope.launch {
                svc.myWhooshDispatcher?.dispatch(action, currentConfig)
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var bleController: ZwiftBleController? = null
    private var openBikeServer: OpenBikeControlClient? = null
    private var openBikeBoundLocalhostOnly: Boolean? = null
    private var myWhooshDispatcher: MyWhooshNetworkDispatcherImpl? = null
    private var ankiDispatcher: AnkiActionDispatcherImpl? = null
    private var actionRouter: ActionRouter? = null
    private val collectJobs = mutableListOf<Job>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        DiagnosticLogger.configureLogFile(File(filesDir, "logs/clickcontrol.log"))
        activeServiceInstance = this
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            stopBridge()
            stopSelf()
            return START_NOT_STICKY
        }

        if (_isRunningFlow.value && bleController != null) {
            bleController?.updateConfiguration(currentConfig)
            syncOpenBikeServer()
            return START_STICKY
        }

        if (intent == null) currentConfig = ButtonMappingStore.loadFullConfiguration(this)
        startForegroundWithNotification()
        startBridge()
        return START_STICKY
    }

    internal fun syncOpenBikeServer() {
        val server = openBikeServer ?: return
        val shouldServe = _isRunningFlow.value && PresetStore.activePresetUsesMyWhoosh(currentConfig)
        val bindLocalhostOnly = currentConfig.myWhooshLocation == MyWhooshLocation.ON_THIS_DEVICE
        if (!shouldServe) {
            if (server.isServerRunningFlow.value) {
                DiagnosticLogger.info(LogCategory.MYWHOOSH, "Stopping OpenBikeControl server (preset does not use MyWhoosh)")
                server.stopServer()
                openBikeBoundLocalhostOnly = null
            }
        } else if (
            !server.isServerRunningFlow.value ||
            server.requestedPort() != currentConfig.openBikeServerPort ||
            openBikeBoundLocalhostOnly != bindLocalhostOnly
        ) {
            // Compared against the requested port, not the bound one: when the configured port
            // is taken the server listens on a free one, and that is not a reason to rebind again.
            server.stopServer()
            server.startServer(currentConfig.openBikeServerPort, bindLocalhostOnly = bindLocalhostOnly)
            openBikeBoundLocalhostOnly = bindLocalhostOnly
        }
    }

    private fun startForegroundWithNotification() {
        val launchIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val switchIntent = PendingIntent.getActivity(this, 1,
            Intent(this, PresetSwitchActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("ClickControl Active")
            .setContentText("Controller bridge running (${PresetStore.activePresetName(currentConfig)})")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(pendingIntent)
            .addAction(0, "Switch Preset", switchIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startBridge() {
        stopBridge()
        _isRunningFlow.value = true

        val server = OpenBikeControlClient(this, serviceScope)
        openBikeServer = server

        val whoosh = MyWhooshNetworkDispatcherImpl(
            client = server,
            accessibilityServiceSupplier = { BridgeAccessibilityService.activeInstance }
        )
        val anki = AnkiActionDispatcherImpl(
            configSupplier = { currentConfig },
            serviceProvider = { BridgeAccessibilityService.activeInstance }
        )
        val ble = ZwiftBleController(this, serviceScope)
        val router = ActionRouter(
            context = this,
            scope = serviceScope,
            configSupplier = { currentConfig },
            ankiDispatcher = anki,
            myWhooshDispatcher = whoosh,
            routingEnabled = { _isRunningFlow.value && bleController === ble }
        )

        bleController = ble
        myWhooshDispatcher = whoosh
        ankiDispatcher = anki
        actionRouter = router

        collectJobs += serviceScope.launch {
            ble.connectionState.collect { state -> _connectionStateFlow.value = state }
        }
        collectJobs += serviceScope.launch {
            ble.controllerNotice.collect { notice -> _controllerNoticeFlow.value = notice }
        }
        collectJobs += serviceScope.launch {
            server.connectedClientCountFlow.collect { count -> _openBikeConnectedClientsFlow.value = count }
        }
        collectJobs += serviceScope.launch {
            server.isServerRunningFlow.collect { running -> _openBikeServerRunningFlow.value = running }
        }
        collectJobs += serviceScope.launch {
            server.lastServerErrorFlow.collect { err -> _openBikeServerErrorFlow.value = err }
        }
        collectJobs += serviceScope.launch {
            ble.gestureEvents.collect { event -> router.routeGesture(event) }
        }
        collectJobs += serviceScope.launch {
            ble.holdEvents.collect { event -> router.routeHold(event) }
        }

        syncOpenBikeServer()
        ble.startScanAndConnect(currentConfig)
    }

    private fun stopBridge() {
        synchronized(AndroidGenericInputDispatcher.routingLock) {
            _isRunningFlow.value = false
            AndroidGenericInputDispatcher.cancelAllPending()
        }
        collectJobs.forEach { it.cancel() }
        collectJobs.clear()

        bleController?.disconnect()
        actionRouter?.releaseAllHolds()
        openBikeServer?.stopServer()
        openBikeBoundLocalhostOnly = null

        bleController = null
        openBikeServer = null
        myWhooshDispatcher = null
        ankiDispatcher?.ioExecutor?.shutdownNow()
        ankiDispatcher = null
        actionRouter = null

        _connectionStateFlow.value = BleConnectionState.DISCONNECTED
        _controllerNoticeFlow.value = null
        _openBikeConnectedClientsFlow.value = 0
        _openBikeServerRunningFlow.value = false
        _openBikeServerErrorFlow.value = null
    }

    override fun onDestroy() {
        if (activeServiceInstance == this) {
            activeServiceInstance = null
        }
        stopBridge()
        FeedbackCueManager.release()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "ClickControl Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps ClickControl OpenBikeControl server and BLE routing alive in background"
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }
}
