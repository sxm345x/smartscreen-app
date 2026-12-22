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

    override fun onListenerConnected() {
        // 初次连接时, 把当前活跃会话交给 Activity
        val sessions = getSystemService(MediaSessionManager::class.java)
            .getActiveSessions(ComponentName(this, MediaNotificationListener::class.java))
        val token = sessions.firstOrNull()?.sessionToken
        if (token != null) {
            MainActivity.instance?.bindMediaController(token)
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        // 通知出现时刷新活跃会话(某些 App 播放才会注册会话)
        val sessions = getSystemService(MediaSessionManager::class.java)
            .getActiveSessions(ComponentName(this, MediaNotificationListener::class.java))
        val token = sessions.firstOrNull()?.sessionToken
        if (token != null) {
            MainActivity.instance?.bindMediaController(token)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {}
}
