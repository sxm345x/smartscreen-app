package com.example.smartscreen

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.media.session.MediaSessionManager
import android.content.ComponentName
import android.util.Log

/**
 * Android 10+ 获取活跃媒体会话需要通知使用权。
 * 此服务监听到媒体播放时, 把 sessionToken 交给 MainActivity 建立 MediaController。
 *
 * AndroidManifest.xml 需注册:
 *   <service android:name=".MediaNotificationListener"
 *       android:label="SmartScreen 音乐控制"
 *       android:permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE">
 *     <intent-filter>
 *       <action android:name="android.service.notification.NotificationListenerService" />
 *     </intent-filter>
 *   </service>
 */
class MediaNotificationListener : NotificationListenerService() {

    companion object {
        private const val TAG = "SmartScreen"
        private const val WECHAT_PKG = "com.tencent.mm"
        @Volatile var lastWechatNotification: StatusBarNotification? = null
    }

    override fun onListenerConnected() {
        val sessions = getSystemService(MediaSessionManager::class.java)
            .getActiveSessions(ComponentName(this, MediaNotificationListener::class.java))
        val token = sessions.firstOrNull()?.sessionToken
        if (token != null) {
            MainActivity.instance?.bindMediaController(token)
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        // 微信消息
        if (sbn.packageName == WECHAT_PKG) {
            lastWechatNotification = sbn
            val extras = sbn.notification.extras
            val title = extras.getString("android.title") ?: ""
            val text  = extras.getCharSequence("android.text")?.toString() ?: ""

            // 语音/视频通话
            if (sbn.notification.category == android.app.Notification.CATEGORY_CALL ||
                title.contains("来电") || title.contains("通话") ||
                text.contains("语音通话") || text.contains("视频通话")) {
                MainActivity.instance?.onWechatCall(title, text)
            } else if (title.isNotEmpty() && text.isNotEmpty()) {
                MainActivity.instance?.onWechatMessage(title, text)
            }
        }
        // 音乐会话
        val sessions = getSystemService(MediaSessionManager::class.java)
            .getActiveSessions(ComponentName(this, MediaNotificationListener::class.java))
        val token = sessions.firstOrNull()?.sessionToken
        if (token != null) {
            MainActivity.instance?.bindMediaController(token)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn?.packageName == WECHAT_PKG) {
            // 通话结束
            if (sbn.notification.category == android.app.Notification.CATEGORY_CALL) {
                MainActivity.instance?.sendToWatch("WCE:")
            }
            if (lastWechatNotification?.key == sbn.key) {
                lastWechatNotification = null
            }
        }
    }
}
