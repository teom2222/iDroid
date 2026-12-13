// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.animation.TimeInterpolator;
import android.animation.ValueAnimator;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.telephony.PhoneStateListener;
import android.telephony.TelephonyCallback;
import android.telephony.TelephonyManager;
import android.text.TextUtils;
import android.view.DisplayCutout;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;

import java.util.List;

/**
 * The top island (Daily, "Top island"): a black pill drawn by the app over the iOS screen,
 * around the front camera's hole, that grows to show what goes on on the Android side: a
 * call (its caller and time), music any app plays (its title, how far it is, play and pause),
 * the charger plugged in (the battery for three seconds), and the 4K recorder recording.
 * Nothing goes on: it is not there, and every touch is iOS's. It takes touches inside its
 * own outline only. A tap opens it or closes it; open, a tap on the ring plays or pauses and
 * a tap on a call opens the call's screen.
 *
 * Calls come from Android's call state (TelephonyCallback, or PhoneStateListener before
 * Android 12), with READ_PHONE_STATE only; the caller's name or number from the call's own
 * notification where the app has notification access (MediaListener), which also gives the
 * music (MediaSessionManager). Without either, that part is skipped.
 */
final class Island extends View {
    private static final int NONE = 0, CALL = 1, RECORD = 2, CHARGE = 3, MEDIA = 4;
    private static final int GREEN = 0xFF3DDC84, RED = 0xFFFF453A, GREY = 0xFF8E8E93, TRACK = 0x33FFFFFF;
    private static final long CHARGE_MS = 3000, PAUSED_MS = 30_000, TICK_MS = 500;

    /** When the 4K recorder began recording (RecorderActivity; uptime), 0 while it does not. */
    static volatile long recordingSince;
    /**
     * The call as a dialer of this app would tell it (an InCallService with CallActivity: not
     * in this app yet). Its state wins over the phone's own while it is not idle.
     */
    static volatile int dialerState = TelephonyManager.CALL_STATE_IDLE;
    static volatile String dialerNumber;
    /** When the call was seen answered (elapsed realtime), kept across the activity's restarts. */
    private static long callStart;
    private static int phoneState = TelephonyManager.CALL_STATE_IDLE;
    private static String phoneNumber;

    /**
     * A spring: under-damped (0.75), settled by the end of the animation, a few per cent over
     * on the way. ValueAnimator takes it as its interpolator.
     */
    static final TimeInterpolator SPRING = t -> {
        double z = 0.75, w = 10, wd = w * Math.sqrt(1 - z * z);
        return (float) (1 - Math.exp(-z * w * t) * (Math.cos(wd * t) + z * w / wd * Math.sin(wd * t)));
    };

    private final boolean live;  // watches calls, music and the charger; false: recording only
    private final float dp;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Paint pillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shape = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint big = new Paint(Paint.ANTI_ALIAS_FLAG), small = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF hole = new RectF(), compact = new RectF(), open = new RectF(), pill = new RectF(), r = new RectF();
    private final Path triangle = new Path();

    // What is shown, made outside onDraw (refresh), so that drawing makes nothing.
    private int kind = NONE;
    private String line1 = "", line2 = "", side = "";
    private boolean ringing, playing;
    private float progress, battery;
    private float shown, expand;  // 0 to 1, as animated
    private boolean expanded;
    private final ValueAnimator shownAnim = ValueAnimator.ofFloat(0, 1), expandAnim = ValueAnimator.ofFloat(0, 1);
    private float downX, downY;

    private boolean started;
    private Object callWatch;  // TelephonyCallback or PhoneStateListener
    private MediaSessionManager sessions;
    private MediaController media;
    private long pausedAt;
    private long chargeUntil;

    Island(Context c, boolean live) {
        super(c);
        this.live = live;
        dp = c.getResources().getDisplayMetrics().density;
        pillPaint.setColor(Color.BLACK);
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeCap(Paint.Cap.ROUND);
        big.setColor(Color.WHITE);
        big.setTextSize(15 * dp);
        big.setFakeBoldText(true);
        small.setColor(GREY);
        small.setTextSize(13 * dp);
        small.setFakeBoldText(true);
        triangle.moveTo(-0.35f, -0.5f);
        triangle.lineTo(0.55f, 0);
        triangle.lineTo(-0.35f, 0.5f);
        triangle.close();
        for (ValueAnimator a : new ValueAnimator[] {shownAnim, expandAnim}) {
            a.setInterpolator(SPRING);
            a.setDuration(480);
        }
        shownAnim.addUpdateListener(a -> { shown = (float) a.getAnimatedValue(); invalidate(); });
        expandAnim.addUpdateListener(a -> { expand = (float) a.getAnimatedValue(); invalidate(); });
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
    }

    // ---- where it is ----

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        place();
    }

    @Override
    public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        place();
        return super.onApplyWindowInsets(insets);
    }

    /**
     * The front camera's hole, from the display's cutout (the one at the top nearest the
     * middle), or the top centre where there is none; the pill's two sizes around it.
     */
    private void place() {
        int w = getWidth();
        if (w == 0) return;
        float cx = w / 2f;
        hole.set(cx - 12 * dp, 10 * dp, cx + 12 * dp, 34 * dp);
        WindowInsets insets = getRootWindowInsets();
        if (Build.VERSION.SDK_INT >= 28 && insets != null) {
            DisplayCutout cutout = insets.getDisplayCutout();
            if (cutout != null) {
                Rect best = null;
                int[] at = new int[2];
                getLocationInWindow(at);
                for (Rect b : cutout.getBoundingRects())
                    if (b.top <= at[1] + 1 && (best == null || Math.abs(b.exactCenterX() - cx) < Math.abs(best.exactCenterX() - cx)))
                        best = b;
                if (best != null && best.width() < w / 2)
                    hole.set(best.left - at[0], best.top - at[1], best.right - at[0], best.bottom - at[1]);
            }
        }
        float height = Math.max(hole.height() + 14 * dp, 36 * dp);
        float top = Math.max(2 * dp, hole.centerY() - height / 2);
        float half = hole.width() / 2 + 84 * dp;
        compact.set(hole.centerX() - half, top, hole.centerX() + half, top + height);
        open.set(10 * dp, top, w - 10 * dp, top + Math.max(92 * dp, height + 56 * dp));
        refresh();
    }

    // ---- what it shows ----

    /** Begins watching calls, music and the charger (the activity's start). */
    void start() {
        if (started) return;
        started = true;
        main.post(tick);
        if (!live) return;
        Context c = getContext();
        IntentFilter f = new IntentFilter(Intent.ACTION_POWER_CONNECTED);
        if (Build.VERSION.SDK_INT >= 33) c.registerReceiver(power, f, Context.RECEIVER_NOT_EXPORTED);
        else c.registerReceiver(power, f);
        watchCalls();
        watchMedia();
    }

    /** Stops watching (the activity's stop). */
    void stop() {
        if (!started) return;
        started = false;
        main.removeCallbacks(tick);
        if (!live) return;
        Context c = getContext();
        c.unregisterReceiver(power);
        TelephonyManager tm = c.getSystemService(TelephonyManager.class);
        if (callWatch != null && tm != null) {
            if (Build.VERSION.SDK_INT >= 31) tm.unregisterTelephonyCallback((TelephonyCallback) callWatch);
            else tm.listen((PhoneStateListener) callWatch, PhoneStateListener.LISTEN_NONE);
        }
        callWatch = null;
        if (sessions != null) sessions.removeOnActiveSessionsChangedListener(sessionsChanged);
        sessions = null;
        follow(null);
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refresh();
            if (started) main.postDelayed(this, TICK_MS);
        }
    };

    private final BroadcastReceiver power = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            chargeUntil = SystemClock.uptimeMillis() + CHARGE_MS;
            refresh();
        }
    };

    private void watchCalls() {
        Context c = getContext();
        TelephonyManager tm = c.getSystemService(TelephonyManager.class);
        if (tm == null || c.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED)
            return;
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                CallState cb = new CallState();
                tm.registerTelephonyCallback(c.getMainExecutor(), cb);
                callWatch = cb;
            } else {
                PhoneStateListener l = new PhoneStateListener() {
                    @Override
                    public void onCallStateChanged(int state, String number) {
                        onCall(state, number);
                    }
                };
                tm.listen(l, PhoneStateListener.LISTEN_CALL_STATE);
                callWatch = l;
            }
        } catch (RuntimeException e) {  // a phone without telephony, or the permission taken back
            callWatch = null;
        }
    }

    @android.annotation.TargetApi(31)
    private final class CallState extends TelephonyCallback implements TelephonyCallback.CallStateListener {
        @Override
        public void onCallStateChanged(int state) {
            onCall(state, null);
        }
    }

    private void onCall(int state, String number) {
        if (state == TelephonyManager.CALL_STATE_OFFHOOK && callStart == 0) callStart = SystemClock.elapsedRealtime();
        if (state != TelephonyManager.CALL_STATE_OFFHOOK) callStart = 0;
        phoneState = state;
        phoneNumber = TextUtils.isEmpty(number) ? null : number;
        refresh();
    }

    private void watchMedia() {
        Context c = getContext();
        if (!MediaListener.granted(c)) return;
        sessions = c.getSystemService(MediaSessionManager.class);
        if (sessions == null) return;
        ComponentName listener = new ComponentName(c, MediaListener.class);
        try {
            sessions.addOnActiveSessionsChangedListener(sessionsChanged, listener, main);
            sessionsChanged.onActiveSessionsChanged(sessions.getActiveSessions(listener));
        } catch (SecurityException e) {  // access taken back since
            sessions = null;
        }
    }

    /** The session to show: one that plays, else the one already shown, else none. */
    private final MediaSessionManager.OnActiveSessionsChangedListener sessionsChanged = list -> {
        MediaController pick = null;
        if (list != null) {
            for (MediaController m : list) {
                PlaybackState s = m.getPlaybackState();
                if (s != null && s.getState() == PlaybackState.STATE_PLAYING) { pick = m; break; }
                if (media != null && m.getSessionToken().equals(media.getSessionToken())) pick = m;
            }
        }
        follow(pick);
    };

    private void follow(MediaController m) {
        if (media != null && m != null && media.getSessionToken().equals(m.getSessionToken())) return;
        if (media != null) media.unregisterCallback(mediaChanged);
        media = m;
        if (m != null) m.registerCallback(mediaChanged, main);
        refresh();
    }

    private final MediaController.Callback mediaChanged = new MediaController.Callback() {
        @Override public void onPlaybackStateChanged(PlaybackState state) { refresh(); }
        @Override public void onMetadataChanged(MediaMetadata metadata) { refresh(); }
        @Override public void onSessionDestroyed() { follow(null); }
    };

    /** Works out what to show, now: the one thing that matters most. */
    private void refresh() {
        long now = SystemClock.uptimeMillis();
        Context c = getContext();
        int was = kind;
        boolean wasRinging = ringing;
        ringing = false;
        int call = dialerState != TelephonyManager.CALL_STATE_IDLE ? dialerState : phoneState;
        PlaybackState ps = media != null ? media.getPlaybackState() : null;
        MediaMetadata md = media != null ? media.getMetadata() : null;
        boolean plays = ps != null && ps.getState() == PlaybackState.STATE_PLAYING;
        if (plays) pausedAt = 0;
        else if (pausedAt == 0 && ps != null) pausedAt = now;
        boolean music = md != null && ps != null && (plays || now - pausedAt < PAUSED_MS)
                && !TextUtils.isEmpty(md.getString(MediaMetadata.METADATA_KEY_TITLE));
        float textWidth = open.width() - 140 * dp;
        if (live && call != TelephonyManager.CALL_STATE_IDLE) {
            kind = CALL;
            ringing = call == TelephonyManager.CALL_STATE_RINGING;
            String who = dialerNumber != null ? dialerNumber : MediaListener.callTitle != null ? MediaListener.callTitle : phoneNumber;
            String time = callStart == 0 ? "" : clock((SystemClock.elapsedRealtime() - callStart) / 1000);
            side = ringing ? c.getString(R.string.island_ringing) : time;
            line1 = ellipsize(who != null ? who : c.getString(ringing ? R.string.island_incoming : R.string.island_call), big, textWidth);
            line2 = ringing ? c.getString(R.string.island_incoming) : time;
        } else if (recordingSince != 0) {
            kind = RECORD;
            side = line2 = clock((now - recordingSince) / 1000);
            line1 = c.getString(R.string.island_recording);
        } else if (live && now < chargeUntil) {
            kind = CHARGE;
            android.os.BatteryManager bm = c.getSystemService(android.os.BatteryManager.class);
            int pct = bm != null ? bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) : -1;
            battery = Math.max(0, Math.min(100, pct)) / 100f;
            side = line2 = pct >= 0 ? c.getString(R.string.island_percent, pct) : "";
            line1 = c.getString(R.string.island_charging);
        } else if (live && music) {
            kind = MEDIA;
            playing = plays;
            long duration = md.getLong(MediaMetadata.METADATA_KEY_DURATION);
            long position = ps.getPosition();
            if (plays && ps.getLastPositionUpdateTime() > 0)
                position += (long) ((SystemClock.elapsedRealtime() - ps.getLastPositionUpdateTime()) * ps.getPlaybackSpeed());
            progress = duration > 0 ? Math.max(0, Math.min(1, position / (float) duration)) : 0;
            line1 = ellipsize(md.getString(MediaMetadata.METADATA_KEY_TITLE), big, textWidth);
            String artist = md.getString(MediaMetadata.METADATA_KEY_ARTIST);
            line2 = ellipsize(artist != null ? artist : "", small, textWidth);
            side = "";
        } else {
            kind = NONE;
        }
        // Something new comes in small (a ringing call open); a call that starts ringing opens it.
        if (kind != was) {
            if (kind == NONE || was == NONE) animate(shownAnim, shown, kind == NONE ? 0 : 1);
            setExpanded(ringing);
        } else if (ringing && !wasRinging) {
            setExpanded(true);
        }
        setContentDescription(kind == NONE ? null : line1);
        if (kind != NONE) invalidate();
    }

    private static String ellipsize(String s, Paint p, float width) {
        return TextUtils.ellipsize(s, new android.text.TextPaint(p), Math.max(width, 0), TextUtils.TruncateAt.END).toString();
    }

    static String clock(long seconds) {
        long h = seconds / 3600, m = seconds / 60 % 60, s = seconds % 60;
        return h > 0 ? String.format(java.util.Locale.ROOT, "%d:%02d:%02d", h, m, s)
                : String.format(java.util.Locale.ROOT, "%d:%02d", m, s);
    }

    private void setExpanded(boolean on) {
        if (expanded == on) return;
        expanded = on;
        animate(expandAnim, expand, on ? 1 : 0);
    }

    private static void animate(ValueAnimator a, float from, float to) {
        a.cancel();
        a.setFloatValues(from, to);
        a.start();
    }

    // ---- touch ----

    /** Only touches inside the pill are its own: the rest go on to iOS under it. */
    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (kind == NONE || shown < 0.5f) return false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (!pill.contains(e.getX(), e.getY())) return false;
                downX = e.getX();
                downY = e.getY();
                return true;
            case MotionEvent.ACTION_UP:
                if (Math.hypot(e.getX() - downX, e.getY() - downY) < 24 * dp) tap(e.getX(), e.getY());
                return true;
            default:
                return true;
        }
    }

    private void tap(float x, float y) {
        if (expand > 0.5f && kind == MEDIA && media != null
                && Math.hypot(x - ringX(), y - rowY()) < 34 * dp) {
            if (playing) media.getTransportControls().pause();
            else media.getTransportControls().play();
            return;
        }
        if (expand > 0.5f && kind == CALL) {
            openCall();
            setExpanded(false);
            return;
        }
        setExpanded(!expanded);
    }

    /**
     * The call's screen: this app's own (CallActivity) where it has one, else the phone's
     * dialer's (TelecomManager, which needs READ_PHONE_STATE, the permission calls are seen with).
     */
    private void openCall() {
        Context c = getContext();
        ComponentName own = new ComponentName(c.getPackageName(), "dev.idroid.panel.CallActivity");
        try {
            c.getPackageManager().getActivityInfo(own, 0);
            c.startActivity(new Intent().setComponent(own).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return;
        } catch (PackageManager.NameNotFoundException | RuntimeException ignored) { }
        try {
            android.telecom.TelecomManager tm = c.getSystemService(android.telecom.TelecomManager.class);
            if (tm != null) tm.showInCallScreen(false);
        } catch (RuntimeException ignored) { }  // SecurityException: no permission; then it only shows
    }

    // ---- drawing (nothing made here) ----

    private float ringX() { return open.right - 38 * dp; }
    private float rowY() { return open.bottom - 34 * dp; }

    private static float mix(float a, float b, float t) { return a + (b - a) * t; }

    @Override
    protected void onDraw(Canvas canvas) {
        if (kind == NONE && shown <= 0.01f) { pill.setEmpty(); return; }
        // From the hole (hidden) to the small pill, and from there to the open one.
        float s = Math.max(0, shown), e = Math.max(0, expand);
        pill.set(mix(hole.left, compact.left, s), mix(hole.top, compact.top, s),
                mix(hole.right, compact.right, s), mix(hole.bottom, compact.bottom, s));
        pill.set(mix(pill.left, open.left, e), mix(pill.top, open.top, e),
                mix(pill.right, open.right, e), mix(pill.bottom, open.bottom, e));
        float radius = Math.min(pill.height() / 2, mix(pill.height() / 2, 30 * dp, Math.min(1, e)));
        canvas.drawRoundRect(pill, radius, radius, pillPaint);
        if (kind == NONE) return;
        int small = (int) (255 * clamp(s * (1 - 2 * e)));
        int large = (int) (255 * clamp(s * (2 * e - 1)));
        if (small > 0) drawCompact(canvas, small);
        if (large > 0) drawOpen(canvas, large);
    }

    private static float clamp(float v) { return v < 0 ? 0 : v > 1 ? 1 : v; }

    private void drawCompact(Canvas c, int alpha) {
        float cy = compact.centerY(), lx = compact.left + compact.height() / 2 + 4 * dp;
        drawIcon(c, lx, cy, 9 * dp, alpha);
        big.setAlpha(alpha);
        big.setTextAlign(Paint.Align.RIGHT);
        if (kind == MEDIA) drawPlayPause(c, compact.right - compact.height() / 2 - 4 * dp, cy, 7 * dp, alpha, !playing);
        else c.drawText(side, compact.right - 16 * dp, cy + big.getTextSize() / 3, big);
        big.setTextAlign(Paint.Align.LEFT);
    }

    private void drawOpen(Canvas c, int alpha) {
        float y = rowY(), x = open.left + 38 * dp;
        drawIcon(c, x, y, 18 * dp, alpha);
        big.setAlpha(alpha);
        small.setAlpha(alpha);
        c.drawText(line1, open.left + 70 * dp, y - 4 * dp, big);
        c.drawText(line2, open.left + 70 * dp, y + 16 * dp, small);
        if (kind == MEDIA) {
            float rx = ringX(), rr = 18 * dp;
            r.set(rx - rr, y - rr, rx + rr, y + rr);
            ring.setStrokeWidth(3.5f * dp);
            ring.setColor(TRACK);
            ring.setAlpha(alpha * 0x33 / 255);
            c.drawOval(r, ring);
            ring.setColor(Color.WHITE);
            ring.setAlpha(alpha);
            c.drawArc(r, -90, 360 * progress, false, ring);
            drawPlayPause(c, rx, y, 8 * dp, alpha, !playing);
        }
    }

    /** The icon of what is shown, centred on (x, y), `size` its half-size. */
    private void drawIcon(Canvas c, float x, float y, float size, int alpha) {
        switch (kind) {
            case CALL: {  // a handset: a thick arc with round ends, green
                ring.setColor(GREEN);
                ring.setAlpha(alpha);
                ring.setStrokeWidth(size * 0.42f);
                r.set(x - size * 0.75f, y - size * 0.75f, x + size * 0.75f, y + size * 0.75f);
                c.drawArc(r, 100, 160, false, ring);
                if (ringing) {  // and a wave beside it while it rings
                    ring.setStrokeWidth(size * 0.16f);
                    r.set(x - size * 0.1f, y - size * 1.05f, x + size * 1.1f, y + size * 0.15f);
                    c.drawArc(r, -80, 70, false, ring);
                }
                break;
            }
            case RECORD:
                shape.setColor(RED);
                shape.setAlpha(alpha);
                c.drawCircle(x, y, size * 0.55f, shape);
                break;
            case CHARGE: {  // a battery, filled as charged, with its cap
                float w = size * 1.7f, h = size * 0.9f, left = x - w / 2 - size * 0.1f;
                ring.setColor(Color.WHITE);
                ring.setAlpha(alpha * 0x99 / 255);
                ring.setStrokeWidth(size * 0.14f);
                r.set(left, y - h / 2, left + w, y + h / 2);
                c.drawRoundRect(r, h * 0.28f, h * 0.28f, ring);
                shape.setColor(GREEN);
                shape.setAlpha(alpha);
                float in = size * 0.2f;
                r.set(left + in, y - h / 2 + in, left + in + (w - 2 * in) * Math.max(0.08f, battery), y + h / 2 - in);
                c.drawRoundRect(r, h * 0.12f, h * 0.12f, shape);
                shape.setColor(Color.WHITE);
                shape.setAlpha(alpha * 0x99 / 255);
                r.set(left + w + size * 0.12f, y - h * 0.2f, left + w + size * 0.3f, y + h * 0.2f);
                c.drawRoundRect(r, size * 0.1f, size * 0.1f, shape);
                break;
            }
            case MEDIA: {  // a ring of how far the track is; open, a note (the ring is at the right)
                if (size < 12 * dp) {
                    r.set(x - size, y - size, x + size, y + size);
                    ring.setStrokeWidth(size * 0.3f);
                    ring.setColor(TRACK);
                    ring.setAlpha(alpha * 0x33 / 255);
                    c.drawOval(r, ring);
                    ring.setColor(GREEN);
                    ring.setAlpha(alpha);
                    c.drawArc(r, -90, 360 * progress, false, ring);
                } else {
                    shape.setColor(GREEN);
                    shape.setAlpha(alpha);
                    c.drawCircle(x - size * 0.3f, y + size * 0.45f, size * 0.38f, shape);
                    r.set(x + size * 0.0f, y - size * 0.75f, x + size * 0.16f, y + size * 0.45f);
                    c.drawRect(r, shape);
                    r.set(x + size * 0.0f, y - size * 0.75f, x + size * 0.6f, y - size * 0.5f);
                    c.drawRect(r, shape);
                }
                break;
            }
        }
    }

    /** A play triangle (`play`) or two pause bars, white, centred on (x, y). */
    private void drawPlayPause(Canvas c, float x, float y, float size, int alpha, boolean play) {
        shape.setColor(Color.WHITE);
        shape.setAlpha(alpha);
        if (play) {
            c.save();
            c.translate(x, y);
            c.scale(size * 1.6f, size * 1.6f);
            c.drawPath(triangle, shape);
            c.restore();
        } else {
            float bw = size * 0.38f, bh = size * 0.85f;
            r.set(x - size * 0.6f, y - bh, x - size * 0.6f + bw, y + bh);
            c.drawRoundRect(r, bw / 2, bw / 2, shape);
            r.set(x + size * 0.6f - bw, y - bh, x + size * 0.6f, y + bh);
            c.drawRoundRect(r, bw / 2, bw / 2, shape);
        }
    }
}
