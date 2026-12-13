// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Notification;
import android.content.ComponentName;
import android.content.Context;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

/**
 * Notification access, for the top island (Island): what lets the app see the music other
 * apps play (MediaSessionManager asks for an enabled listener) and the caller of a call, as
 * the dialer's call notification names them. It keeps nothing else, and sends nothing on.
 */
public final class MediaListener extends NotificationListenerService {
    /** The caller of the call now on, as its notification names them; null with none. */
    static volatile String callTitle;
    private static String callKey;

    /** Whether the user gave the app notification access (Android's settings). */
    static boolean granted(Context c) {
        String on = android.provider.Settings.Secure.getString(c.getContentResolver(), "enabled_notification_listeners");
        return on != null && on.contains(new ComponentName(c, MediaListener.class).flattenToString());
    }

    @Override
    public void onListenerConnected() {
        try {
            for (StatusBarNotification n : getActiveNotifications()) onNotificationPosted(n);
        } catch (RuntimeException ignored) { }
    }

    @Override
    public void onNotificationPosted(StatusBarNotification n) {
        Notification x = n.getNotification();
        if (!Notification.CATEGORY_CALL.equals(x.category)) return;
        CharSequence title = x.extras.getCharSequence(Notification.EXTRA_TITLE);
        callKey = n.getKey();
        callTitle = title != null ? title.toString() : null;
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification n) {
        if (n.getKey().equals(callKey)) {
            callKey = null;
            callTitle = null;
        }
    }

    @Override
    public void onListenerDisconnected() {
        callKey = null;
        callTitle = null;
    }
}
