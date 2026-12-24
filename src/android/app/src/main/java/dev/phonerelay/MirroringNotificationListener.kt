package dev.phonerelay

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class MirroringNotificationListener : NotificationListenerService() {
    override fun onDestroy() {
        val runtime = MirroringRuntime.get(applicationContext)
        if (runtime.platform.listener === this) {
            runtime.platform.listener = null
            runtime.changed()
        }
        super.onDestroy()
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        val runtime = MirroringRuntime.get(applicationContext)
        runtime.platform.listener = this
        runtime.changed()
    }

    override fun onListenerDisconnected() {
        val runtime = MirroringRuntime.get(applicationContext)
        runtime.platform.listener = null
        runtime.changed()
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(notification: StatusBarNotification) = changed(notification)

    override fun onNotificationRemoved(notification: StatusBarNotification) = changed(notification)

    /** An app that is turned off sends nothing, so its notifications don't start a sync either. */
    private fun changed(notification: StatusBarNotification) {
        val runtime = MirroringRuntime.get(applicationContext)
        if (notification.packageName !in runtime.platform.excludedPackages) runtime.changed()
    }

    override fun onNotificationRankingUpdate(rankingMap: RankingMap) {
        val runtime = MirroringRuntime.get(applicationContext)
        // Fence an uncommitted observation and rebuild from current effective ranking, not alert suppression.
        runtime.changed()
    }
}
