// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;
import android.telecom.Call;
import android.telecom.CallAudioState;
import android.telecom.InCallService;
import android.telecom.VideoProfile;

import java.util.ArrayList;
import java.util.List;

/**
 * Android's calls, while this app is the default phone app (Calls.requestDefaultDialer):
 * Telecom binds this service for every call, and this app shows them (CallActivity) and rings
 * for them itself (the manifest's IN_CALL_SERVICE_RINGING).
 */
public final class CallService extends InCallService {
    private static final String CH_INCOMING = "calls_incoming", CH_ONGOING = "calls_ongoing";
    private static final int NOTE = 7310;
    static final String ANSWER = "dev.idroid.panel.call.ANSWER", DECLINE = "dev.idroid.panel.call.DECLINE",
            HANG_UP = "dev.idroid.panel.call.HANG_UP";

    static CallService instance;
    static final List<Call> calls = new ArrayList<>();
    /** CallActivity's refresh, run on the main thread whenever a call or the audio changes. */
    static Runnable listener;

    private Ringtone ringtone;
    private Vibrator vibrator;

    private final Call.Callback callback = new Call.Callback() {
        @Override public void onStateChanged(Call call, int state) {
            CallLink.changed(call);
            changed();
        }
        @Override public void onDetailsChanged(Call call, Call.Details details) { changed(); }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel in = new NotificationChannel(CH_INCOMING, getString(R.string.call_channel_incoming),
                NotificationManager.IMPORTANCE_HIGH);
        in.setSound(null, null); // the ringtone is this service's own (ring)
        in.enableVibration(false);
        nm.createNotificationChannel(in);
        nm.createNotificationChannel(new NotificationChannel(CH_ONGOING, getString(R.string.call_channel_ongoing),
                NotificationManager.IMPORTANCE_LOW));
    }

    @Override
    public void onDestroy() {
        stopRinging();
        getSystemService(NotificationManager.class).cancel(NOTE);
        calls.clear();
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override
    public void onCallAdded(Call call) {
        calls.add(call);
        call.registerCallback(callback);
        CallLink.added(call);
        changed();
        // While iOS's call screen can show it (CallLink), Android's opens only if iOS does not.
        if (!CallLink.connected()) showScreen();
        else new android.os.Handler(getMainLooper()).postDelayed(() -> showScreenFor(call), CallLink.SHOWN_WAIT_MS);
    }

    @Override
    public void onCallRemoved(Call call) {
        call.unregisterCallback(callback);
        calls.remove(call);
        CallLink.removed(call);
        changed();
    }

    @Override
    public void onCallAudioStateChanged(CallAudioState state) {
        CallLink.route(state);
        if (listener != null) listener.run();
    }

    /**
     * The call screen. It starts in this app's own task (same affinity as MainActivity), so it
     * opens even while iOS is pinned to the screen (Daily.pinned), where Android lets no other
     * task start. The notification's full-screen intent is the way in where Android refuses this.
     */
    private void showScreen() {
        try {
            startActivity(new Intent(this, CallActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException ignored) { }
    }

    /** Android's call screen for a call still going that iOS's screen does not show. */
    static void showScreenFor(Call call) {
        if (instance != null && calls.contains(call) && !CallLink.shown(call)) instance.showScreen();
    }

    /** The call the screen and the notification are about: a ringing one first, a held one last. */
    @SuppressWarnings("deprecation")
    static Call primary() {
        Call held = null, other = null;
        for (Call c : calls) {
            int s = c.getState();
            if (s == Call.STATE_RINGING) return c;
            if (s == Call.STATE_HOLDING) held = c;
            else if (s != Call.STATE_DISCONNECTED && other == null) other = c;
        }
        return other != null ? other : held;
    }

    static String number(Call c) {
        Uri h = c.getDetails().getHandle();
        return h == null ? "" : h.getSchemeSpecificPart();
    }

    @SuppressWarnings("deprecation")
    private void changed() {
        Call p = primary();
        boolean ringing = p != null && p.getState() == Call.STATE_RINGING;
        if (ringing) ring(calls.size() > 1);
        else stopRinging();
        notifyCall(p, ringing);
        if (listener != null) listener.run();
    }

    // ---- ringing ----

    /** The default ringtone and a vibration, as the ringer mode and Do Not Disturb allow. */
    private void ring(boolean waiting) {
        if (ringtone != null || vibrator != null) return;
        AudioManager am = getSystemService(AudioManager.class);
        int mode = am.getRingerMode();
        if (mode == AudioManager.RINGER_MODE_SILENT) return;
        // ponytail: Do Not Disturb by its filter alone; "priority" rings for everyone, not only
        // its starred contacts. NotificationManager.matchesCallFilter where that matters.
        int filter = getSystemService(NotificationManager.class).getCurrentInterruptionFilter();
        if (filter == NotificationManager.INTERRUPTION_FILTER_NONE
                || filter == NotificationManager.INTERRUPTION_FILTER_ALARMS) return;
        AudioAttributes aa = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build();
        vibrator = getSystemService(Vibrator.class);
        if (vibrator != null && vibrator.hasVibrator())
            vibrator.vibrate(VibrationEffect.createWaveform(new long[]{0, 800, 800}, 1), aa);
        // A second call while one goes on: a vibration only, not the ringtone over the call.
        if (mode != AudioManager.RINGER_MODE_NORMAL || waiting) return;
        try {
            ringtone = RingtoneManager.getRingtone(this, Settings.System.DEFAULT_RINGTONE_URI);
            if (ringtone != null) {
                ringtone.setAudioAttributes(aa);
                if (Build.VERSION.SDK_INT >= 28) ringtone.setLooping(true);
                ringtone.play();
            }
        } catch (RuntimeException e) {
            ringtone = null;
        }
    }

    /** Also for the volume keys on the call screen, which silence a ringing call. */
    void stopRinging() {
        if (ringtone != null) {
            try { ringtone.stop(); } catch (RuntimeException ignored) { }
            ringtone = null;
        }
        if (vibrator != null) {
            vibrator.cancel();
            vibrator = null;
        }
    }

    // ---- the notification ----

    private void notifyCall(Call c, boolean ringing) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (c == null) {
            nm.cancel(NOTE);
            return;
        }
        String number = number(c);
        String name = c.getDetails().getCallerDisplayName();
        if (name == null || name.isEmpty()) name = Calls.nameFor(this, number);
        String who = name != null && !name.isEmpty() ? name
                : number.isEmpty() ? getString(R.string.call_unknown) : number;
        PendingIntent screen = PendingIntent.getActivity(this, 0, new Intent(this, CallActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = new Notification.Builder(this, ringing ? CH_INCOMING : CH_ONGOING)
                .setSmallIcon(android.R.drawable.stat_sys_phone_call)
                .setContentTitle(who)
                .setContentIntent(screen)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_CALL)
                .setVisibility(Notification.VISIBILITY_PUBLIC);
        if (ringing) {
            b.setContentText(getString(R.string.call_incoming))
                    .setFullScreenIntent(screen, true)
                    .addAction(new Notification.Action.Builder(null, getString(R.string.call_decline), action(DECLINE)).build())
                    .addAction(new Notification.Action.Builder(null, getString(R.string.call_answer), action(ANSWER)).build());
        } else {
            long since = c.getDetails().getConnectTimeMillis();
            b.setContentText(getString(R.string.call_ongoing))
                    .addAction(new Notification.Action.Builder(null, getString(R.string.call_end), action(HANG_UP)).build());
            if (since > 0) b.setWhen(since).setUsesChronometer(true).setShowWhen(true);
        }
        try {
            nm.notify(NOTE, b.build());
        } catch (RuntimeException ignored) { } // no POST_NOTIFICATIONS: the screen still opens (showScreen)
    }

    private PendingIntent action(String what) {
        return PendingIntent.getBroadcast(this, what.hashCode(),
                new Intent(this, Action.class).setAction(what), PendingIntent.FLAG_IMMUTABLE);
    }

    /** The answer for the primary call, from the notification's buttons or the call screen. */
    @SuppressWarnings("deprecation")
    static void act(String what) {
        Call c = primary();
        if (c == null) return;
        if (instance != null) instance.stopRinging();
        if (ANSWER.equals(what)) c.answer(VideoProfile.STATE_AUDIO_ONLY);
        else if (DECLINE.equals(what) && c.getState() == Call.STATE_RINGING) c.reject(false, null);
        else c.disconnect();
    }

    /** The notification's buttons. */
    public static final class Action extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            act(intent.getAction());
        }
    }
}
