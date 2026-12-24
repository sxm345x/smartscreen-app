package com.example.smartscreen

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.media.MediaMetadata
import android.net.Uri
import android.os.*
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.UUID

/**
 * 前台 Service: 后台自动扫描 SmartScreen、自动连接、自动推送 GPS 定位。
 * 手表开机后无需手动操作 App，Service 自动完成连接 + 数据同步。
 */
class BleService : Service() {

    companion object {
        const val TAG = "SmartScreenBle"
        const val CHANNEL_ID = "smartscreen_ble"
        const val NOTIFICATION_ID = 1

        const val ACTION_STATUS = "com.example.smartscreen.STATUS"
        const val EXTRA_STATUS = "status"

        private val SCAN_TIMEOUT_MS = 15000L
        private val RECONNECT_DELAY_MS = 5000L
        private val GPS_INTERVAL_MS = 10000L

        val SERVICE_UUID = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb")
        val WRITE_UUID   = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb")
        val NOTIFY_UUID  = UUID.fromString("0000ffe2-0000-1000-8000-00805f9b34fb")
        val CCCD_UUID    = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        // 供外部模块(MediaNotificationListener)调用的静态写入
        @Volatile private var instance: BleService? = null
        fun send(data: String) { instance?.sendToWatch(data) }
    }

    // ---------- BLE ----------
    private var bleScanner: BluetoothLeScanner? = null
    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var connected = false
    private var scanning = false

    // ---------- GPS ----------
    private var locationManager: LocationManager? = null
    private var gpsRunning = false

    // ---------- 音乐遥控 ----------
    private var mediaController: MediaController? = null
    private val mediaCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            if (metadata == null) return
            val title = metadata.getString(MediaMetadata.METADATA_KEY_TITLE) ?: return
            val artist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: ""
            sendToWatch("M:$title|$artist")
        }
    }
    private val mediaSessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        mediaController?.unregisterCallback(mediaCallback)
        mediaController = controllers?.firstOrNull()
        mediaController?.registerCallback(mediaCallback)
        Log.i(TAG, "活跃媒体会话: ${mediaController?.packageName}")
        // 推送当前歌名给手表
        mediaController?.metadata?.let { md ->
            val title = md.getString(MediaMetadata.METADATA_KEY_TITLE) ?: ""
            val artist = md.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: ""
            sendToWatch("M:$title|$artist")
        }
    }

    private val scanCallback = @SuppressLint("MissingPermission")
    object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val name = device.name ?: return
            if (name == "SmartScreen") {
                Log.i(TAG, "Found SmartScreen: ${device.address}")
                stopScanning()
                connectTo(device)
            }
        }
        override fun onScanFailed(errorCode: Int) {
            Log.e(TAG, "Scan failed: $errorCode")
            scheduleReconnect()
        }
    }

    private val gattCallback = @SuppressLint("MissingPermission")
    object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Log.i(TAG, "Connected")
                broadcastStatus("已连接, 协商 MTU 中...")
                // 标准流程: 连接后先 requestMtu, 完成后在 onMtuChanged 里再 discoverServices。
                // 绝不能在这里连续调 discoverServices —— MTU 协商未完成就发现服务会与配对竞争, 导致加密超时/反复连接
                g.requestMtu(247)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.i(TAG, "Disconnected")
                connected = false
                gatt = null
                writeChar = null
                broadcastStatus("未连接")
                scheduleReconnect()
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            Log.i(TAG, "MTU negotiated: $mtu (status=$status)")
            // MTU 协商完成后(无论成败)再发现服务
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val svc = g.getService(SERVICE_UUID) ?: run {
                broadcastStatus("未找到 GATT 服务"); return
            }
            saveDeviceAddress(g.device.address)
            writeChar = svc.getCharacteristic(WRITE_UUID)
            val notifyChar = svc.getCharacteristic(NOTIFY_UUID)
            connected = true
            broadcastStatus("已连接 ✓")
            notifyChar?.let { c ->
                g.setCharacteristicNotification(c, true)
                val d = c.getDescriptor(CCCD_UUID)
                d?.let {
                    it.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    g.writeDescriptor(it)
                }
            }
            startGps()
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (c.uuid == NOTIFY_UUID) {
                val cmd = String(c.value ?: return)
                Log.d(TAG, "Notify: $cmd")
                handleCommand(cmd)
            }
        }
    }

    // 配对状态监听: 仅记录状态, 重连由 DISCONNECTED 事件统一处理(避免反复配对循环)
    private val bondReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
            val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
            when (device?.bondState) {
                BluetoothDevice.BOND_BONDED -> {
                    Log.i(TAG, "已配对 ${device.address}")
                    broadcastStatus("已配对 ✓")
                }
                BluetoothDevice.BOND_NONE -> {
                    Log.i(TAG, "配对取消/失败")
                    broadcastStatus("配对未确认")
                }
            }
        }
    }

    // 蓝牙开关状态监听: 蓝牙重新打开后自动重连(用户"重启蓝牙后早点打开 App"的痛点)
    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            if (state == BluetoothAdapter.STATE_ON) {
                Log.i(TAG, "蓝牙已开启, 自动重连")
                connectToSaved()
            }
        }
    }

    // ---------- 命令处理(手表 -> 手机) ----------

    private fun handleCommand(cmd: String) {
        when {
            cmd.startsWith("dial:") -> {
                val number = cmd.removePrefix("dial:")
                dialNumber(number)
            }
            cmd == "toggle" -> musicToggle()
            cmd == "next" -> musicNext()
            cmd == "prev" -> musicPrev()
            cmd == "vol+" -> musicVolume(true)
            cmd == "vol-" -> musicVolume(false)
            cmd.startsWith("play:") -> musicPlay(cmd.removePrefix("play:").toIntOrNull())
            // 来电接听/挂断需系统权限(TelecomManager/root), 普通 App 受限, 后续研究
            else -> Log.d(TAG, "未处理的命令: $cmd")
        }
    }

    // ---------- 音乐遥控 ----------

    @SuppressLint("MissingPermission")
    private fun ensureMediaController() {
        try {
            val msm = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val cn = ComponentName(this, MediaNotificationListener::class.java)
            val sessions = msm.getActiveSessions(cn)
            mediaController = sessions?.firstOrNull()
            if (mediaController == null) Log.w(TAG, "无活跃媒体会话")
        } catch (e: Exception) {
            Log.e(TAG, "获取媒体会话失败: ${e.message}")
        }
    }

    private fun musicToggle() {
        ensureMediaController()
        val tc = mediaController?.transportControls ?: run { Log.w(TAG, "无媒体会话"); return }
        val playing = mediaController?.playbackState?.state == PlaybackState.STATE_PLAYING
        if (playing) tc.pause() else tc.play()
        Log.i(TAG, "音乐 ${if (playing) "暂停" else "播放"}")
    }

    private fun musicNext() {
        ensureMediaController()
        mediaController?.transportControls?.skipToNext()
    }

    private fun musicPrev() {
        ensureMediaController()
        mediaController?.transportControls?.skipToPrevious()
    }

    private fun musicVolume(up: Boolean) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.adjustStreamVolume(
            AudioManager.STREAM_MUSIC,
            if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
            0
        )
    }

    private fun musicPlay(idx: Int?) {
        ensureMediaController()
        val tc = mediaController?.transportControls ?: return
        if (idx != null) {
            val queue = mediaController?.queue
            if (queue != null && idx in queue.indices) {
                tc.skipToQueueItem(queue[idx].queueId)
                tc.play()
                return
            }
        }
        tc.play()
    }

    private fun dialNumber(number: String) {
        try {
            // ACTION_DIAL 跳转系统拨号界面(免权限, 用户确认后拨出)
            val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number"))
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            Log.i(TAG, "拨号请求: $number")
        } catch (e: Exception) {
            Log.e(TAG, "拨号失败: ${e.message}")
        }
    }

    // ---------- 连接管理 ----------

    @SuppressLint("MissingPermission")
    private fun startScanning() {
        if (scanning) return
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return
        if (!adapter.isEnabled) {
            scheduleReconnect()
            return
        }
        bleScanner = adapter.bluetoothLeScanner
        try {
            bleScanner?.startScan(scanCallback)
            scanning = true
            Log.i(TAG, "Scanning for SmartScreen...")
            broadcastStatus("扫描中...")
            // 超时后停止扫描并重试
            handler.postDelayed({
                if (scanning) {
                    stopScanning()
                    scheduleReconnect()
                }
            }, SCAN_TIMEOUT_MS)
        } catch (e: SecurityException) {
            Log.e(TAG, "Scan permission: ${e.message}")
            scheduleReconnect()
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScanning() {
        scanning = false
        try { bleScanner?.stopScan(scanCallback) } catch (_: Exception) {}
    }

    // 清除旧配对(removeBond 是隐藏 API, 用反射调用): 旧 SC bond 与手表 Legacy 模式冲突导致 1292 加密失败
    private fun clearBond(device: BluetoothDevice) {
        try {
            if (device.bondState == BluetoothDevice.BOND_BONDED) {
                val m = device.javaClass.getMethod("removeBond")
                m.invoke(device)
                Log.i(TAG, "已清除旧配对, 将重新配对")
            }
        } catch (e: Exception) { Log.e(TAG, "clearBond: ${e.message}") }
    }

    @SuppressLint("MissingPermission")
    private fun connectTo(device: BluetoothDevice) {
        Log.i(TAG, "Connecting to ${device.address}")
        saveDeviceAddress(device.address)
        broadcastStatus("连接中...")
        // autoConnect=false: 直接连接 + 断开后 scheduleReconnect 定时重连(后台可靠;
        // autoConnect=true 在后台服务里会挂起不真正连, 导致"重启后不自动连接")
        gatt = device.connectGatt(this, false, gattCallback)
    }

    @SuppressLint("MissingPermission")
    private fun connectToSaved() {
        val addr = getSavedDeviceAddress() ?: run { startScanning(); return }
        try {
            val adapter = BluetoothAdapter.getDefaultAdapter() ?: return
            val device = adapter.getRemoteDevice(addr)
            Log.i(TAG, "自动连接已保存设备 $addr")
            gatt = device.connectGatt(this, false, gattCallback)
        } catch (e: Exception) {
            Log.e(TAG, "自动连接失败: ${e.message}")
            startScanning()
        }
    }

    private fun saveDeviceAddress(addr: String) {
        getSharedPreferences("ble", Context.MODE_PRIVATE).edit().putString("addr", addr).apply()
    }

    private fun getSavedDeviceAddress(): String? {
        return getSharedPreferences("ble", Context.MODE_PRIVATE).getString("addr", null)
    }

    private fun scheduleReconnect() {
        stopGps()
        handler.removeCallbacks(reconnectRunnable)
        handler.postDelayed(reconnectRunnable, RECONNECT_DELAY_MS)
    }

    private val reconnectRunnable = Runnable { connectToSaved() }

    @SuppressLint("MissingPermission")
    fun sendToWatch(data: String) {
        val c = writeChar ?: run { Log.w(TAG, "writeChar null, skip"); return }
        c.value = data.toByteArray(Charsets.UTF_8)
        c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        gatt?.writeCharacteristic(c)
    }

    // ---------- GPS 定位推送 ----------

    @SuppressLint("MissingPermission")
    private fun startGps() {
        if (gpsRunning) return
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        try {
            // GPS 卫星定位(户外精确)
            locationManager?.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                GPS_INTERVAL_MS, 5f,
                gpsListener,
                mainLooper
            )
            // 网络定位(室内/WiFi/基站, 快速兜底)
            locationManager?.requestLocationUpdates(
                LocationManager.NETWORK_PROVIDER,
                GPS_INTERVAL_MS, 5f,
                gpsListener,
                mainLooper
            )
            gpsRunning = true
            Log.i(TAG, "GPS + 网络定位已启动 (interval=${GPS_INTERVAL_MS}ms)")
        } catch (e: SecurityException) {
            Log.e(TAG, "GPS permission: ${e.message}")
        }
    }

    private fun stopGps() {
        gpsRunning = false
        try { locationManager?.removeUpdates(gpsListener) } catch (_: Exception) {}
    }

    private val gpsListener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            // 4 位小数 ≈ 11 米精度; 加 bearing(方向角, 度) 供手表旋转定位箭头
            // 格式 lat,lng,bearing: "40.1012,116.3080,180" = 20 字节, MTU 256 足够
            val bearing = if (loc.hasBearing()) loc.bearing else 0f
            val latLng = "%.4f,%.4f,%.0f".format(loc.latitude, loc.longitude, bearing)
            sendToWatch(latLng)
            Log.d(TAG, "GPS sent: $latLng")
        }
        override fun onProviderDisabled(provider: String) {}
        override fun onProviderEnabled(provider: String) {}
    }

    // ---------- 状态广播 ----------

    private fun broadcastStatus(status: String) {
        val intent = Intent(ACTION_STATUS).putExtra(EXTRA_STATUS, status)
        sendBroadcast(intent)
        updateNotification(status)
    }

    private fun updateNotification(status: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("SmartScreen")
            .setContentText(status)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
        nm.notify(NOTIFICATION_ID, n)
    }

    // ---------- Handler ----------

    private val handler = Handler(Looper.getMainLooper())

    // ---------- Service 生命周期 ----------

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()
        registerReceiver(bondReceiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
        registerReceiver(bluetoothStateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        // 监听媒体会话(音乐遥控)
        try {
            val msm = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val cn = ComponentName(this, MediaNotificationListener::class.java)
            msm.addOnActiveSessionsChangedListener(mediaSessionsListener, cn)
        } catch (e: Exception) {
            Log.e(TAG, "注册媒体会话监听失败: ${e.message}")
        }
        // 前台 Service（防止系统杀）
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("SmartScreen")
            .setContentText("服务运行中")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION_ID, n)
        // 一次性清除旧配对(旧 SC bond 与手表 Just Works 冲突): 只在首次启动执行一次, 之后 bond 持久化自动重连不再删配对
        val prefs = getSharedPreferences("ble", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("bond_cleared_v1", false)) {
            val addr = getSavedDeviceAddress()
            if (addr != null) {
                try {
                    val d = BluetoothAdapter.getDefaultAdapter()?.getRemoteDevice(addr)
                    if (d?.bondState == BluetoothDevice.BOND_BONDED) clearBond(d)
                } catch (e: Exception) { Log.e(TAG, "clearBond once: ${e.message}") }
            }
            prefs.edit().putBoolean("bond_cleared_v1", true).apply()
        }
        // 优先连接已保存设备(autoConnect 后台可靠), 否则扫描
        connectToSaved()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 确保前台运行 + 服务被杀后系统重启
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 用户从最近任务划掉 APP 时, 重启前台服务保持后台运行
        try {
            val restartIntent = Intent(applicationContext, BleService::class.java)
            restartIntent.setPackage(packageName)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(restartIntent)
            } else {
                startService(restartIntent)
            }
            Log.i(TAG, "onTaskRemoved: 重启服务")
        } catch (e: Exception) {
            Log.e(TAG, "onTaskRemoved 重启失败: ${e.message}")
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        instance = null
        try { unregisterReceiver(bondReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(bluetoothStateReceiver) } catch (_: Exception) {}
        try {
            val msm = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            msm.removeOnActiveSessionsChangedListener(mediaSessionsListener)
        } catch (_: Exception) {}
        stopScanning()
        stopGps()
        gatt?.close()
        gatt = null
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "SmartScreen 连接",
                NotificationManager.IMPORTANCE_LOW
            )
            channel.description = "BLE 连接状态"
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }
}