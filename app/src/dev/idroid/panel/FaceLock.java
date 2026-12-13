// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Face unlock (Daily, off unless turned on): an opaque cover over iOS's screen that only the
 * phone's own unlock takes away. Android's BiometricPrompt asks for a weak biometric (the
 * camera's face unlock of Xiaomi's phones is one, where the phone offers it to apps) or the
 * phone's PIN, pattern or password; before Android 10 the phone's own screen for its PIN.
 * It locks when the app starts, when it comes back after the screen was off, and when it
 * comes back after being away for longer than the settings say (0, 1 or 5 minutes). A cancel
 * leaves it locked, with a button to ask again.
 *
 * With Face ID on iOS's lock screen (Daily.iosFaceId) the cover is clear: iOS's own lock
 * screen shows through it, no touch reaches iOS until the phone's unlock matches, a tap asks
 * again, and a match puts iOS's lock screen away (FaceIdLink). The phone's screen going off
 * locks iOS as well, and iOS locking by itself (its side button or auto-lock) brings the
 * cover back, which then asks at the first tap.
 */
final class FaceLock extends LinearLayout {
    static final int REQUEST = 73;
    private final Activity activity;
    private final TextView message;
    private boolean locked, prompting, ever;
    private boolean screenOff;  // the screen went off while away
    private long awaySince;     // when the activity stopped (elapsed realtime), 0 while here
    private CancellationSignal cancel;
    private boolean ios;        // Face ID on iOS's lock screen: the clear cover
    private boolean here;       // the activity is resumed

    FaceLock(Activity a) {
        super(a);
        activity = a;
        float dp = a.getResources().getDisplayMetrics().density;
        setOrientation(VERTICAL);
        setGravity(Gravity.CENTER);
        setBackgroundColor(Color.BLACK);
        setClickable(true);  // every touch is the cover's: none reaches iOS under it
        setVisibility(GONE);
        ImageView icon = new ImageView(a);
        icon.setImageResource(R.drawable.ic_face_lock);
        addView(icon);
        TextView title = new TextView(a);
        title.setText(R.string.lock_title);
        title.setTextColor(0xFFF5F5F7);
        title.setTextSize(22);
        title.setPadding(0, (int) (20 * dp), 0, (int) (6 * dp));
        addView(title);
        message = new TextView(a);
        message.setTextColor(0xFF8E8E93);
        message.setTextSize(15);
        message.setGravity(Gravity.CENTER);
        message.setPadding((int) (32 * dp), 0, (int) (32 * dp), (int) (24 * dp));
        addView(message);
        TextView retry = new TextView(a);
        retry.setText(R.string.lock_unlock);
        retry.setTextColor(Color.BLACK);
        retry.setTextSize(17);
        retry.setPadding((int) (28 * dp), (int) (12 * dp), (int) (28 * dp), (int) (12 * dp));
        GradientDrawable pill = new GradientDrawable();
        pill.setColor(0xFFF5F5F7);
        pill.setCornerRadius(24 * dp);
        retry.setBackground(pill);
        retry.setOnClickListener(v -> ask());
        addView(retry);
        setOnClickListener(v -> { if (ios) ask(); });
        FaceIdLink.listen(iosLocked -> {
            if (iosLocked && ios && here && !locked) cover();
        });
    }

    /** Locked: the cover up (clear over iOS's lock screen, or opaque), with nothing asked yet. */
    private void cover() {
        locked = true;
        message.setText(null);
        setBackgroundColor(ios ? Color.TRANSPARENT : Color.BLACK);
        for (int i = 0; i < getChildCount(); i++) getChildAt(i).setVisibility(ios ? INVISIBLE : VISIBLE);
        setAlpha(1);
        setVisibility(VISIBLE);
    }

    boolean locked() {
        return locked;
    }

    /** The activity stopped: away from now on, unless it is the phone's own screen for its PIN. */
    void away() {
        if (prompting) return;  // the phone's own PIN screen over the app: not away
        here = false;
        if (awaySince == 0) awaySince = SystemClock.elapsedRealtime();
        PowerManager pm = activity.getSystemService(PowerManager.class);
        if (pm != null && !pm.isInteractive()) {
            screenOff = true;
            if (ios) FaceIdLink.lock();
        }
    }

    /** The activity resumed: locks if it is time to, and asks to unlock. */
    void back() {
        long away = awaySince == 0 ? 0 : SystemClock.elapsedRealtime() - awaySince;
        boolean wasAway = awaySince != 0, off = screenOff;
        awaySince = 0;
        screenOff = false;
        here = true;
        ios = Daily.iosFaceId(activity);
        if (!(Daily.faceLock(activity) || ios) || !secure(activity)) {
            if (locked) unlock();
            return;
        }
        if (!locked && (!ever || off || FaceIdLink.iosLocked() && ios
                || (wasAway && away >= Daily.faceLockDelay(activity) * 60_000L))) cover();
        if (locked && !prompting) post(this::ask);
    }

    /** Whether the phone has a screen lock (a PIN, pattern or password) to fall back on. */
    static boolean secure(android.content.Context c) {
        KeyguardManager km = c.getSystemService(KeyguardManager.class);
        return km != null && km.isDeviceSecure();
    }

    private void ask() {
        if (!locked || prompting || activity.isFinishing()) return;
        message.setText(null);
        String title = activity.getString(R.string.lock_prompt);
        if (Build.VERSION.SDK_INT >= 29) {
            BiometricPrompt.Builder b = new BiometricPrompt.Builder(activity).setTitle(title)
                    .setSubtitle(activity.getString(R.string.lock_prompt_detail));
            if (Build.VERSION.SDK_INT >= 30)
                b.setAllowedAuthenticators(android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_WEAK
                        | android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL);
            else
                allowCredential(b);
            cancel = new CancellationSignal();
            prompting = true;
            try {
                b.build().authenticate(cancel, activity.getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                        prompting = false;
                        unlock();
                    }

                    @Override
                    public void onAuthenticationError(int code, CharSequence why) {
                        prompting = false;
                        message.setText(why);
                    }
                });
            } catch (RuntimeException e) {
                prompting = false;
                message.setText(e.getMessage());
            }
            return;
        }
        // Before Android 10: the phone's own screen for its PIN, pattern or password.
        KeyguardManager km = activity.getSystemService(KeyguardManager.class);
        Intent i = km != null ? km.createConfirmDeviceCredentialIntent(title, null) : null;
        if (i == null) { unlock(); return; }
        prompting = true;
        activity.startActivityForResult(i, REQUEST);
    }

    @SuppressWarnings("deprecation")
    @android.annotation.TargetApi(29)
    private static void allowCredential(BiometricPrompt.Builder b) {
        b.setDeviceCredentialAllowed(true);
    }

    /** The answer of the phone's own PIN screen (before Android 10), from the activity. */
    void result(boolean ok) {
        prompting = false;
        if (ok) unlock();
    }

    private void unlock() {
        locked = false;
        ever = true;
        if (ios) FaceIdLink.unlock();
        animate().alpha(0).setDuration(220).withLayer().withEndAction(() -> {
            if (!locked) setVisibility(GONE);
        });
    }
}
