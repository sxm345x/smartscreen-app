package com.example.smartscreen

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.media.session.MediaSessionManager
import android.content.ComponentName
import android.util.Log

class MediaNotificationListener : NotificationListenerService() {

    companion object {
        private const val TAG = "SmartScreen"
        private const val WECHAT_PKG = "com.tencent.mm"
        @Volatile var lastWechatNotification: StatusBarNotification? = null
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        // 微信消息 → 通过 BleService 转发
        if (sbn.packageName == WECHAT_PKG) {
            lastWechatNotification = sbn
            val extras = sbn.notification.extras
            val title = extras.getString("android.title") ?: ""
            val text  = extras.getCharSequence("android.text")?.toString() ?: ""
            if (sbn.notification.category == android.app.Notification.CATEGORY_CALL ||
                title.contains("来电") || title.contains("通话") ||
                text.contains("语音通话") || text.contains("视频通话")) {
                BleService.send("WC:$title|$text")
            } else if (title.isNotEmpty() && text.isNotEmpty()) {
                BleService.send("W:$title|$text")
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn?.packageName == WECHAT_PKG) {
            if (sbn.notification.category == android.app.Notification.CATEGORY_CALL) {
                BleService.send("WCE:")
            }
            if (lastWechatNotification?.key == sbn.key) lastWechatNotification = null
        }
    }
}