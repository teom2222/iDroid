// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;

/**
 * Keeps iOS alive while the app is not on the screen. iOS's processes are children of the
 * app's process (Kernel), and Android ends a background app's process when it wants the
 * memory, or at once on phones that are strict about it, and iOS with it. A foreground
 * service, with its notification, tells Android that the app is in use. It also owns the
 * speaker's link (AudioLink) while it runs, so iOS's music, podcasts and calls go on being
 * heard with the app in the background or the screen off.
 *
 * Its notification opens iOS, opens the list of Android's apps (AppsActivity) and powers
 * iOS off.
 */
public final class IosService extends Service {
    static final String START = "dev.idroid.panel.ios.START", STOP = "dev.idroid.panel.ios.STOP";
    private static final String CHANNEL = "ios";
    private static final int NOTIFICATION = 2;

    private static volatile boolean running;
    private static AudioLink sound;   // the speaker's link, while the service has it
    private static int soundPort;     // the port it is connected to

    /** Starts the service for the system on `port` (its panel's; the speaker's is the next). */
    static boolean start(Context c, int port) {
        Intent i = new Intent(c, IosService.class).setAction(START).putExtra("port", port);
        try {
            c.startForegroundService(i);
            return true;
        } catch (RuntimeException e) {  // a start Android does not allow from the background
            android.util.Log.w("iDroid", "cannot start the background service", e);
            return false;
        }
    }

    static void stop(Context c) {
        c.stopService(new Intent(c, IosService.class));
    }

    /** Whether the service runs and has the speaker: then the activity leaves the sound to it. */
    static boolean running() {
        return running;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (STOP.equals(action)) {
            // Power off: iOS's processes end, and so does the service and its notification.
            new Thread(() -> {
                Kernel.shutdown();
                stopSelf();
            }, "power-off").start();
            return START_NOT_STICKY;
        }
        startForeground(NOTIFICATION, notification());
        running = true;
        int port = intent != null ? intent.getIntExtra("port", 0) : 0;
        if (port > 0) speaker(port);
        // Not restarted by Android after it ended the process: iOS went with it, and the next
        // start of the app boots it again.
        return START_NOT_STICKY;
    }

    /** The speaker's link for the system on `port`, once: a new port is a new system. */
    private static synchronized void speaker(int port) {
        if (sound != null && soundPort == port) return;
        if (sound != null) sound.stop();
        sound = new AudioLink();
        soundPort = port;
        sound.start(port + 1);
    }

    @Override
    public void onDestroy() {
        running = false;
        synchronized (IosService.class) {
            if (sound != null) sound.stop();
            sound = null;
            soundPort = 0;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private Notification notification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel(CHANNEL, getString(R.string.ios_channel),
                NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent apps = PendingIntent.getActivity(this, 1, new Intent(this, AppsActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent off = PendingIntent.getService(this, 2,
                new Intent(this, IosService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_ios)
                .setContentTitle(getString(R.string.ios_running))
                .setContentText(getString(R.string.ios_running_detail))
                .setContentIntent(open)
                .setOngoing(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .addAction(new Notification.Action.Builder(null, getString(R.string.ios_android_apps), apps).build())
                .addAction(new Notification.Action.Builder(null, getString(R.string.ios_power_off), off).build())
                .build();
    }
}
