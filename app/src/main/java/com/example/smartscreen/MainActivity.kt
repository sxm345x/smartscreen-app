package com.example.smartscreen

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.ParcelUuid
import android.provider.Settings
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraControl
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.Recorder
import androidx.camera.video.VideoCapture
import androidx.camera.video.Recording
import androidx.camera.video.MediaStoreOutputOptions
import android.graphics.Bitmap
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Size
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * SmartScreen 手机协同 App 参考代码
 *
 * 功能:
 *  1. BLE 连接手表(名称 SmartScreen, 服务 0xFFE0)
 *  2. GPS 定位 -> 写入 0xFFE1 (格式 "lat,lng")
 *  3. 音乐遥控: 订阅 0xFFE2 通知, 处理 toggle/next/prev/vol+/vol-/play:idx/search:kw
 *  4. 音量控制: 调系统媒体音量, 回传 "V:vol/max"
 *  5. 歌单/歌名回传: "M:歌名|歌手" / "L:歌名|歌手" / "LE:"
 *  6. 搜索: 酷狗公开接口(平台可配置, 见 platform 字段)
 *
 * 依赖: 一个用于获取活跃媒体会话的 NotificationListenerService(Android 10+)
 */
class MainActivity : AppCompatActivity() {

    companion object {
        var instance: MainActivity? = null
        private const val TAG = "SmartScreen"
    }

    // ---------- BLE UUID ----------
    private val SERVICE_UUID = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb")
    private val WRITE_UUID   = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb")
    private val NOTIFY_UUID  = UUID.fromString("0000ffe2-0000-1000-8000-00805f9b34fb")
    private val CAM_UUID     = UUID.fromString("0000ffe3-0000-1000-8000-00805f9b34fb")
    private val CCCD_UUID    = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    private var camChar: BluetoothGattCharacteristic? = null

    // ---------- 相机 ----------
    private var cameraProvider: ProcessCameraProvider? = null
    private var imageCapture: ImageCapture? = null
    private var imageAnalysis: ImageAnalysis? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var cameraControl: CameraControl? = null
    private var currentZoom = 1.0f
    private var cameraStreaming = false
    private val cameraExecutor = Executors.newSingleThreadExecutor()

    // ---------- 音乐/音量 ----------
    private var mediaController: MediaController? = null
    private lateinit var audioManager: AudioManager
    private lateinit var sessionManager: MediaSessionManager

    // ---------- GPS ----------
    private var locationManager: LocationManager? = null

    // ---------- 步数(手机计步传感器) ----------
    private var sensorManager: SensorManager? = null
    private var stepSensor: Sensor? = null
    private var stepBaseline = -1L   // 今日零点的累计步数基线(-1=待首次校准)
    private var totalSteps = 0L      // 传感器累计步数(开机以来)
    private var lastStepSent = 0L

    // 歌单(手机端缓存, 用于 play:index)
    private val playlist = mutableListOf<Pair<String, String>>() // (title, artist)

    // 搜索平台: "kugou" | "qishui" | "netease"
    private var platform = "kugou"

    // UI 状态
    private var tvStatus: android.widget.TextView? = null
    private fun setStatus(s: String) {
        tvStatus?.text = s
        Log.i(TAG, "状态: $s")
    }

    // 微信消息
    private val wechatChats = mutableMapOf<String, MutableList<Pair<Long, String>>>() // sender → [(time, msg)]
    data class WechatChat(val sender: String, val lastMsg: String, val count: Int)

    fun onWechatMessage(sender: String, msg: String) {
        val list = wechatChats.getOrPut(sender) { mutableListOf() }
        val now = System.currentTimeMillis()
        if (list.any { it.second == msg && now - it.first < 10000 }) return
        list.add(Pair(now, msg))
        if (list.size > 50) list.removeAt(0)
        sendToWatch("W:$sender|$msg")
    }

    private fun sendWechatChatList() {
        val chats = wechatChats.entries
            .map { WechatChat(it.key, it.value.lastOrNull()?.second ?: "", it.value.size) }
            .sortedByDescending { wechatChats[it.sender]?.lastOrNull()?.first ?: 0L }
        for (c in chats) {
            sendToWatch("WL:${c.sender}|${c.lastMsg}(${c.count})")
        }
        sendToWatch("WLE:")
    }

    // 微信通话
    fun onWechatCall(title: String, text: String) {
        sendToWatch("WC:$title|$text")  // WC:来电人|语音通话/视频通话
    }

    // 微信回复(调用通知的快捷回复)
    private fun replyWechat(data: String) {
        val parts = data.split("|", limit = 2)
        if (parts.size < 2) return
        val sender = parts[0]
        val text = parts[1]
        // 用最新的微信通知的 reply action
        val sbn = MediaNotificationListener.lastWechatNotification
        if (sbn != null) {
            val actions = sbn.notification.actions
            if (actions != null) {
                for (action in actions) {
                    val inputs = action.remoteInputs
                    if (inputs != null && inputs.isNotEmpty()) {
                        val reply = android.os.Bundle().apply {
                            putCharSequence(inputs[0].resultKey, text)
                        }
                        try {
                            action.actionIntent.send(this, 0, null, null, null, null, reply)
                            Log.i(TAG, "WeChat reply sent to $sender: $text")
                        } catch (e: Exception) {
                            Log.e(TAG, "WeChat reply failed: ${e.message}")
                        }
                        return
                    }
                }
            }
        }
        Log.w(TAG, "WeChat reply: no actionable notification found")
    }

    // 微信通话接听/拒绝
    private fun wechatCallAction(which: String) {
        val sbn = MediaNotificationListener.lastWechatNotification ?: run {
            Log.w(TAG, "WeChat call: no notification")
            return
        }
        val actions = sbn.notification.actions
        if (actions != null) {
            val keys = if (which == "ANSWER") arrayOf("接听", "answer", "accept", "接") 
                       else arrayOf("拒绝", "reject", "decline", "挂断", "拒")
            for (action in actions) {
                val label = action.title?.toString()?.lowercase() ?: ""
                if (keys.any { label.contains(it) }) {
                    try {
                        action.actionIntent.send()
                        Log.i(TAG, "WeChat call $which: ${action.title}")
                    } catch (e: Exception) {
                        Log.e(TAG, "WeChat call $which failed: ${e.message}")
                    }
                    return
                }
            }
        }
        Log.w(TAG, "WeChat call $which: no matching action")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        instance = this
        tvStatus = findViewById(R.id.tvStatus)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        sessionManager = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        requestPermissions()
        startCallListener()
        startStepCounter()

        // 界面上的「连接」按钮调用 connect()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopPhoneAdvertising()
    }

    @SuppressLint("MissingPermission")
    fun onConnectClick(view: android.view.View) {
        connect()
    }

    // ================= 权限 =================
    private fun requestPermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            perms += Manifest.permission.BLUETOOTH_SCAN
            perms += Manifest.permission.BLUETOOTH_CONNECT
        }
        perms += Manifest.permission.ACCESS_FINE_LOCATION
        perms += Manifest.permission.ACCESS_COARSE_LOCATION
        perms += Manifest.permission.READ_PHONE_STATE  // 来电状态
        perms += Manifest.permission.CAMERA  // 远程相机
        perms += Manifest.permission.RECORD_AUDIO  // 录视频(带声音)
        ActivityCompat.requestPermissions(this, perms.toTypedArray(), 100)
        // 通知使用权(Android 10+ 获取活跃媒体会话需要), 引导用户开启
        if (Build.VERSION.SDK_INT >= 29 && !isNotificationListenerEnabled()) {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
    }

    private fun isNotificationListenerEnabled(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
        return flat?.contains(packageName) == true
    }

    // ================= BLE =================
    @SuppressLint("MissingPermission")
    fun connect() {
        setStatus("扫描中...")
        try {
            val adapter = BluetoothAdapter.getDefaultAdapter()
            if (adapter == null) { setStatus("本机不支持蓝牙"); return }
            if (!adapter.isEnabled) { setStatus("请先开启蓝牙"); return }
            val scanner = adapter.bluetoothLeScanner
            scanner.startScan(object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    val name = result.scanRecord?.deviceName ?: result.device.name ?: "(无名称)"
                    val addr = result.device.address ?: ""
                    Log.d(TAG, "扫描: $name $addr RSSI:${result.rssi}")
                    if (name == "SmartScreen" || name.contains("Smart") || addr.equals("CC:68:C7:91:30:C2", true)) {
                        scanner.stopScan(this)
                        setStatus("找到 SmartScreen, 连接中...")
                        gatt = result.device.connectGatt(this@MainActivity, false, gattCallback)
                    }
                }
                override fun onScanFailed(errorCode: Int) {
                    setStatus("扫描失败 code=$errorCode")
                    Log.e(TAG, "BLE扫描失败! errorCode=$errorCode")
                }
            })
            Log.i(TAG, "BLE扫描已启动")
        } catch (e: SecurityException) {
            setStatus("缺少蓝牙/定位权限")
            Log.e(TAG, "权限不足: ${e.message}")
        } catch (e: Exception) {
            setStatus("连接异常: ${e.message}")
            Log.e(TAG, "连接异常: ${e.message}")
        }
    }

    // ================= BLE 广播 (让手表能扫到手机) =================
    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertising = false

    @SuppressLint("MissingPermission")
    private fun startPhoneAdvertising() {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        if (adapter == null || !adapter.isMultipleAdvertisementSupported) {
            Log.w(TAG, "BLE advertising not supported")
            return
        }
        advertiser = adapter.bluetoothLeAdvertiser

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(false)
            .setTimeout(0)
            .build()

        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()

        try {
            advertiser?.startAdvertising(settings, data, advertiseCallback)
            advertising = true
            Log.i(TAG, "Phone advertising started")
        } catch (e: SecurityException) {
            Log.e(TAG, "Advertising permission denied: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopPhoneAdvertising() {
        advertiser?.stopAdvertising(advertiseCallback)
        advertising = false
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            Log.i(TAG, "Phone advertising started successfully")
        }
        override fun onStartFailure(errorCode: Int) {
            Log.e(TAG, "Phone advertising failed: $errorCode")
            advertising = false
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                setStatus("已连接, 请求 MTU...")
                g.requestMtu(256)  // 先请求 MTU, 完成后再发现服务(见 onMtuChanged)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                setStatus("未连接")
                gatt = null
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val svc = g.getService(SERVICE_UUID) ?: run { setStatus("未找到 GATT 服务"); return }
            writeChar = svc.getCharacteristic(WRITE_UUID)
            notifyChar = svc.getCharacteristic(NOTIFY_UUID)
            camChar = svc.getCharacteristic(CAM_UUID)
            setStatus("已连接 ✓")
            notifyChar?.let { c ->
                g.setCharacteristicNotification(c, true)
                val d = c.getDescriptor(CCCD_UUID)
                d?.let {
                    it.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    g.writeDescriptor(it)
                }
            }
            startGps()
            refreshNowPlaying()
            sendStepsOnce()
            sendWechatChatList()
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (c.uuid == NOTIFY_UUID) {
                handleCommand(String(c.value ?: return))
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            // MTU 协商完成(无论成功与否), 再发起服务发现——标准做法: 不能在连接回调里连调 requestMtu+discoverServices
            setStatus("发现服务中...")
            g.discoverServices()
            Log.d("SmartScreen", "MTU negotiated: $mtu status=$status")
        }
    }

    @SuppressLint("MissingPermission")
    fun sendToWatch(data: String) {
        val c = writeChar ?: return
        c.value = data.toByteArray(Charsets.UTF_8)
        c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        gatt?.writeCharacteristic(c)
    }

    // ================= 手表指令处理 =================
    private fun handleCommand(cmd: String) {
        val tc = mediaController?.transportControls
        when {
            cmd == "toggle" -> tc?.let { if (isPlaying()) it.pause() else it.play() }
            cmd == "next" -> tc?.skipToNext()
            cmd == "prev" -> tc?.skipToPrevious()
            cmd == "vol+" -> changeVolume(+1)
            cmd == "vol-" -> changeVolume(-1)
            cmd.startsWith("play:") -> playSongAt(cmd.substringAfter("play:").toIntOrNull() ?: return)
            cmd.startsWith("search:") -> search(cmd.substringAfter("search:"))
            cmd == "call:answer" -> answerCall()
            cmd == "call:reject" -> rejectCall()
            cmd == "call:speaker" -> audioManager.isSpeakerphoneOn = true
            cmd == "call:earpiece" -> audioManager.isSpeakerphoneOn = false
            cmd == "cam:start" -> startCamera()
            cmd == "cam:shot" -> takePhoto()
            cmd == "cam:stop" -> stopCamera()
            cmd == "cam:zoom:in" -> zoomIn()
            cmd == "cam:zoom:out" -> zoomOut()
            cmd == "cam:recstart" -> startRecording()
            cmd == "cam:recstop" -> stopRecording()
            cmd == "wcl:" -> sendWechatChatList()
            cmd.startsWith("wr:") -> replyWechat(cmd.substringAfter("wr:"))
            cmd == "wcall:answer" -> wechatCallAction("ANSWER")
            cmd == "wcall:reject" -> wechatCallAction("REJECT")
        }
    }

    // ---------- 音量 ----------
    private fun changeVolume(delta: Int) {
        audioManager.adjustStreamVolume(
            AudioManager.STREAM_MUSIC,
            if (delta > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
            0
        )
        sendVolumeBack()
    }

    private fun sendVolumeBack() {
        val vol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        sendToWatch("V:$vol/$max") // 音量回传(手表可显示音量条)
    }

    private fun isPlaying(): Boolean =
        mediaController?.playbackState?.state == PlaybackState.STATE_PLAYING

    // ================= 音乐(MediaSession) =================
    /**
     * 获取当前活跃媒体会话。Android 10+ 需要 NotificationListenerService
     * (见 MediaNotificationListener.kt), 这里从服务拿 sessionToken 建立控制器。
     */
    fun bindMediaController(token: MediaSession.Token?) {
        if (token == null) return
        mediaController = MediaController(this, token)
        mediaController?.registerCallback(object : MediaController.Callback() {
            override fun onMetadataChanged(metadata: MediaMetadata?) {
                metadata?.let { m ->
                    val title = m.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "未知"
                    val artist = m.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: "未知"
                    sendToWatch("M:$title|$artist")
                }
            }
            override fun onPlaybackStateChanged(state: PlaybackState?) {
                sendVolumeBack()
            }
        })
    }

    private fun refreshNowPlaying() {
        val m = mediaController?.metadata
        if (m != null) {
            val title = m.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "未知"
            val artist = m.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: "未知"
            sendToWatch("M:$title|$artist")
        }
    }

    // ================= GPS =================
    @SuppressLint("MissingPermission")
    private fun startGps() {
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        locationManager?.requestLocationUpdates(
            LocationManager.GPS_PROVIDER, 2000L, 0f,
            object : LocationListener {
                override fun onLocationChanged(loc: Location) {
                    sendToWatch("${loc.latitude},${loc.longitude}")
                }
            }
        )
    }

    // ================= 步数(手机计步传感器) =================
    private fun startStepCounter() {
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        stepSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) ?: return
        val prefs = getSharedPreferences("smartscreen", Context.MODE_PRIVATE)
        val today = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
            .format(java.util.Date())
        val savedDate = prefs.getString("step_date", "")
        stepBaseline = if (savedDate == today) prefs.getLong("step_baseline", -1L) else -1L
        sensorManager?.registerListener(stepListener, stepSensor, SensorManager.SENSOR_DELAY_NORMAL)
        Log.i("SmartScreen", "step counter registered")
    }

    private val stepListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            totalSteps = event.values[0].toLong()
            val prefs = getSharedPreferences("smartscreen", Context.MODE_PRIVATE)
            if (stepBaseline < 0) {
                // 首次校准: 当前累计值作为今日基线
                stepBaseline = totalSteps
                val today = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
                    .format(java.util.Date())
                prefs.edit().putString("step_date", today).putLong("step_baseline", stepBaseline).apply()
            }
            val daily = totalSteps - stepBaseline
            val now = System.currentTimeMillis()
            if (daily >= 0 && now - lastStepSent > 10000) {  // 最多每 10 秒发一次
                lastStepSent = now
                sendToWatch("S:$daily")
            }
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    private fun sendStepsOnce() {
        if (stepBaseline >= 0 && totalSteps >= stepBaseline) {
            sendToWatch("S:${totalSteps - stepBaseline}")
        }
    }

    // ================= 搜索(酷狗公开接口示例) =================
    private fun search(keyword: String) {
        thread {
            try {
                playlist.clear()
                sendToWatch("LE:")
                when (platform) {
                    "kugou" -> searchKugou(keyword)
                    // TODO: 汽水音乐/网易云 私有接口在此补充
                }
            } catch (e: Exception) {
                sendToWatch("M:搜索失败")
            }
        }
    }

    private fun searchKugou(keyword: String) {
        val url = "http://mobilecdn.kugou.com/api/v3/search/song" +
            "?format=json&keyword=$keyword&page=1&pagesize=20"
        val json = JSONObject(URL(url).readText())
        val info = json.getJSONObject("data").getJSONArray("info")
        for (i in 0 until info.length()) {
            val s = info.getJSONObject(i)
            val title = s.getString("songname")
            val artist = s.getString("singername")
            playlist.add(title to artist)
            sendToWatch("L:$title|$artist")
        }
    }

    private fun playSongAt(idx: Int) {
        if (idx in playlist.indices) {
            val (title, artist) = playlist[idx]
            // 真正播放需平台播放接口(酷狗需 hash+album_id); 参考代码先回传歌名
            sendToWatch("M:$title|$artist")
            // TODO: 调平台播放接口播放该曲
        }
    }

    // ================= 来电接听/拒接 =================
    @SuppressLint("MissingPermission")
    private fun startCallListener() {
        val tm = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        tm.listen(object : PhoneStateListener() {
            override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                when (state) {
                    TelephonyManager.CALL_STATE_RINGING -> {
                        val name = phoneNumber ?: "未知号码"
                        sendToWatch("CALL:$name|${phoneNumber ?: ""}")
                    }
                    TelephonyManager.CALL_STATE_IDLE ->
                        sendToWatch("CALLEND:")
                }
            }
        }, PhoneStateListener.LISTEN_CALL_STATE)
    }

    /**
     * 接听: Android 10+ 第三方 App 无法直接 acceptRingingCall(),
     * 需以下任一方式:
     *  1. 设为默认电话 App + ANSWER_PHONE_CALLS 权限
     *  2. AccessibilityService 模拟点击系统接听按钮
     *  3. ConnectionService 自管电话账户
     * 参考代码留 TODO, 需按上述方式之一实现。
     */
    private fun answerCall() {
        // TODO: 用 AccessibilityService 或默认拨号 App 方式接听
    }

    private fun rejectCall() {
        // 挂断: 部分设备可用 TelecomManager.endCall(), 需 MODIFY_PHONE_STATE
        try {
            val tm = getSystemService(Context.TELECOM_SERVICE) as android.telecom.TelecomManager
            if (Build.VERSION.SDK_INT >= 28) {
                tm.endCall()
            }
        } catch (e: Exception) {
            // 无权限时静默失败
        }
    }

    // ================= 相机(远程相机) =================
    private fun startCamera() {
        if (cameraStreaming) return
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                cameraProvider = future.get()
                val analysis = ImageAnalysis.Builder()
                    .setTargetResolution(Size(320, 240))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                analysis.setAnalyzer(cameraExecutor) { image ->
                    if (cameraStreaming) {
                        try {
                            val bmp = imageProxyToBitmap(image)
                            val small = Bitmap.createScaledBitmap(bmp, 160, 120, true)
                            val baos = ByteArrayOutputStream()
                            small.compress(Bitmap.CompressFormat.JPEG, 40, baos)
                            sendFrame(baos.toByteArray())
                            small.recycle()
                            bmp.recycle()
                        } catch (e: Exception) {
                            Log.w("SmartScreen", "frame encode: ${e.message}")
                        }
                    }
                    image.close()
                }
                val capture = ImageCapture.Builder().build()
                val recorder = Recorder.Builder()
                    .setQualitySelector(
                        androidx.camera.video.QualitySelector.from(
                            androidx.camera.video.Quality.SD
                        )
                    ).build()
                val video = VideoCapture.withOutput(recorder)
                imageAnalysis = analysis
                imageCapture = capture
                videoCapture = video
                cameraProvider?.unbindAll()
                val camera = cameraProvider?.bindToLifecycle(
                    this, CameraSelector.DEFAULT_BACK_CAMERA, analysis, capture, video
                )
                cameraControl = camera?.cameraControl
                currentZoom = 1.0f
                cameraStreaming = true
                Log.i("SmartScreen", "camera started")
            } catch (e: Exception) {
                Log.e("SmartScreen", "startCamera: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun takePhoto() {
        val capture = imageCapture ?: return
        val dir = getExternalFilesDir(null) ?: return
        val file = java.io.File(dir, "shot_${System.currentTimeMillis()}.jpg")
        val output = ImageCapture.OutputFileOptions.Builder(file).build()
        capture.takePicture(output, ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(result: ImageCapture.OutputFileResults) {
                    Log.i("SmartScreen", "photo saved: ${file.absolutePath}")
                }
                override fun onError(exc: ImageCaptureException) {
                    Log.e("SmartScreen", "photo error: ${exc.message}")
                }
            })
    }

    private fun stopCamera() {
        cameraStreaming = false
        recording?.stop()
        recording = null
        cameraProvider?.unbindAll()
        imageAnalysis = null
        imageCapture = null
        videoCapture = null
        cameraControl = null
        currentZoom = 1.0f
        Log.i("SmartScreen", "camera stopped")
    }

    // ================= 相机变焦 / 录视频 =================
    private fun zoomIn() {
        val cc = cameraControl ?: return
        currentZoom = (currentZoom * 1.25f).coerceAtMost(8.0f)
        cc.setZoomRatio(currentZoom)
        Log.i("SmartScreen", "zoom -> $currentZoom")
    }

    private fun zoomOut() {
        val cc = cameraControl ?: return
        currentZoom = (currentZoom / 1.25f).coerceAtLeast(1.0f)
        cc.setZoomRatio(currentZoom)
        Log.i("SmartScreen", "zoom -> $currentZoom")
    }

    private fun startRecording() {
        val vc = videoCapture ?: return
        if (recording != null) return
        try {
            val name = "rec_${System.currentTimeMillis()}.mp4"
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            }
            val output = MediaStoreOutputOptions.Builder(
                contentResolver,
                android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            ).setContentValues(values).build()
            recording = vc.output.prepareRecording(this, output)
                .withAudioEnabled()
                .start(ContextCompat.getMainExecutor(this)) { event ->
                    Log.i("SmartScreen", "record event: ${event}")
                }
            Log.i("SmartScreen", "recording started")
        } catch (e: Exception) {
            Log.e("SmartScreen", "startRecording: ${e.message}")
        }
    }

    private fun stopRecording() {
        recording?.stop()
        recording = null
        Log.i("SmartScreen", "recording stopped")
    }

    private fun imageProxyToBitmap(image: ImageProxy): Bitmap {
        val buffer = image.planes[0].buffer
        val pixelStride = image.planes[0].pixelStride
        val rowStride = image.planes[0].rowStride
        val rowPadding = rowStride - pixelStride * image.width
        val padded = Bitmap.createBitmap(
            image.width + rowPadding / pixelStride, image.height, Bitmap.Config.ARGB_8888
        )
        padded.copyPixelsFromBuffer(buffer)
        return Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
    }

    // 帧分块发送: 帧头 0xCA 0xFE + 2字节大端长度, 之后每 200 字节一块
    @SuppressLint("MissingPermission")
    private fun sendFrame(jpeg: ByteArray) {
        val header = byteArrayOf(
            0xCA.toByte(), 0xFE.toByte(),
            ((jpeg.size shr 8) and 0xFF).toByte(),
            (jpeg.size and 0xFF).toByte()
        )
        if (jpeg.isEmpty()) {
            writeCamChunk(header)
            return
        }
        val CHUNK = 200
        val firstChunk = jpeg.copyOfRange(0, minOf(CHUNK, jpeg.size))
        writeCamChunk(header + firstChunk)
        var offset = firstChunk.size
        while (offset < jpeg.size) {
            val end = minOf(offset + CHUNK, jpeg.size)
            writeCamChunk(jpeg.copyOfRange(offset, end))
            offset = end
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeCamChunk(data: ByteArray) {
        val c = camChar ?: return
        c.value = data
        c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        gatt?.writeCharacteristic(c)
    }
}
