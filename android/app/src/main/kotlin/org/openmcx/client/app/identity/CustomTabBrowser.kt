//
// OpenMCS Licence Information : AGPL-3.0-or-later
//

package org.openmcx.client.app.identity

import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.app.NotificationCompat
import org.openmcx.client.app.R
import org.openmcx.client.client.BrowserLauncher

private const val CHANNEL = "sign-in"
private const val NOTIFICATION_ID = 7001

/**
 * Opens the IdMS login in a Custom Tab (RFC 8252 §8.12: an external user-agent, not a WebView). Android opens no
 * activity for an app in the background (at boot, or with the screen off), and does not say so: the user then gets a
 * notification that opens the page.
 */
fun customTabBrowser(context: Context) = BrowserLauncher { url ->
    val tab = CustomTabsIntent.Builder().build().apply { intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); intent.data = Uri.parse(url) }
    val manager = context.getSystemService(NotificationManager::class.java)
    if (inForeground()) {
        manager.cancel(NOTIFICATION_ID)
        context.startActivity(tab.intent, tab.startAnimationBundle)
    } else {
        manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.channel_sign_in), NotificationManager.IMPORTANCE_HIGH))
        manager.notify(NOTIFICATION_ID, NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(context.getString(R.string.sign_in_needed))
            .setContentText(context.getString(R.string.sign_in_tap))
            .setContentIntent(PendingIntent.getActivity(context, NOTIFICATION_ID, tab.intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setAutoCancel(true)
            .build())
    }
}

/** An activity of this app is in front (a foreground service alone has a lower importance). */
internal fun inForeground(): Boolean = ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState)
    .importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
