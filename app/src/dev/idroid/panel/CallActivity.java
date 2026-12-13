// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.os.PowerManager;
import android.telecom.Call;
import android.telecom.CallAudioState;
import android.telecom.PhoneAccount;
import android.telecom.PhoneAccountHandle;
import android.telecom.TelecomManager;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * The call screen: the primary call of CallService (a ringing one first), with answer and
 * decline, or end, mute, speaker, hold, a keypad for tones, and the SIM to call from where
 * Android asks for one. It opens over the lock screen and turns the screen on.
 */
public final class CallActivity extends Activity {
    private static final int WHITE = 0xFFF5F5F7, GREY = 0xFF8E8E93, KEY = 0xFF2A2A2D,
            GREEN = 0xFF2EB85C, RED = 0xFFE5484D;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView name, status, holdLine;
    private LinearLayout simChoice;
    private GridLayout controls, keypad;
    private LinearLayout ringButtons, endButtons;
    private TextView mute, speaker, hold;
    private final StringBuilder tones = new StringBuilder();
    private String lookedUp, lookedUpName;
    private boolean ended;
    private PowerManager.WakeLock proximity;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            refresh();
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        PowerManager pm = getSystemService(PowerManager.class);
        if (pm != null && pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK))
            proximity = pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "dailyos:call");

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setBackgroundColor(Color.BLACK);
        root.setFitsSystemWindows(true);
        root.setPadding(dp(24), dp(56), dp(24), dp(40));

        name = text(34, WHITE);
        name.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
        name.setGravity(Gravity.CENTER);
        name.setMaxLines(2);
        root.addView(name);
        status = text(17, GREY);
        status.setGravity(Gravity.CENTER);
        status.setPadding(0, dp(6), 0, 0);
        root.addView(status);
        holdLine = text(15, GREY);
        holdLine.setPadding(0, dp(14), 0, 0);
        holdLine.setOnClickListener(v -> swap());
        root.addView(holdLine);

        simChoice = new LinearLayout(this);
        simChoice.setOrientation(LinearLayout.VERTICAL);
        simChoice.setPadding(0, dp(24), 0, 0);
        root.addView(simChoice, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(new View(this), new LinearLayout.LayoutParams(1, 0, 1));

        controls = grid();
        mute = control(R.string.call_mute, v -> {
            CallService s = CallService.instance;
            CallAudioState a = s == null ? null : s.getCallAudioState();
            if (a != null) s.setMuted(!a.isMuted());
        });
        control(R.string.call_keypad, v -> showKeypad(true));
        speaker = control(R.string.call_speaker, v -> nextRoute());
        hold = control(R.string.call_hold, v -> toggleHold());
        control(R.string.call_add, v -> startActivity(new Intent(this, DialerActivity.class)));
        root.addView(controls);

        keypad = grid();
        String digits = "123456789*0#";
        for (int i = 0; i < digits.length(); i++) {
            final char ch = digits.charAt(i);
            TextView k = roundKey(String.valueOf(ch), KEY, 72);
            k.setOnTouchListener((v, e) -> {
                Call c = CallService.primary();
                if (c == null) return false;
                if (e.getAction() == MotionEvent.ACTION_DOWN) {
                    c.playDtmfTone(ch);
                    tones.append(ch);
                    refresh();
                } else if (e.getAction() == MotionEvent.ACTION_UP || e.getAction() == MotionEvent.ACTION_CANCEL) {
                    c.stopDtmfTone();
                }
                return false;
            });
            k.setOnClickListener(v -> { });
            keypad.addView(k, cell(72));
        }
        TextView hide = text(17, WHITE);
        hide.setText(R.string.call_hide_keypad);
        hide.setGravity(Gravity.CENTER);
        hide.setOnClickListener(v -> showKeypad(false));
        GridLayout.LayoutParams hp = new GridLayout.LayoutParams(GridLayout.spec(GridLayout.UNDEFINED), GridLayout.spec(0, 3));
        hp.setGravity(Gravity.CENTER_HORIZONTAL);
        hp.topMargin = dp(8);
        keypad.addView(hide, hp);
        keypad.setVisibility(View.GONE);
        root.addView(keypad);

        ringButtons = new LinearLayout(this);
        ringButtons.setGravity(Gravity.CENTER);
        ringButtons.setPadding(0, dp(32), 0, 0);
        TextView decline = roundKey(getString(R.string.call_decline), RED, 76);
        decline.setTextSize(14);
        decline.setOnClickListener(v -> CallService.act(CallService.DECLINE));
        TextView answer = roundKey(getString(R.string.call_answer), GREEN, 76);
        answer.setTextSize(14);
        answer.setOnClickListener(v -> CallService.act(CallService.ANSWER));
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(dp(76), dp(76));
        bp.leftMargin = bp.rightMargin = dp(40);
        ringButtons.addView(decline, bp);
        ringButtons.addView(answer, new LinearLayout.LayoutParams(bp));
        root.addView(ringButtons);

        endButtons = new LinearLayout(this);
        endButtons.setGravity(Gravity.CENTER);
        endButtons.setPadding(0, dp(32), 0, 0);
        TextView end = roundKey(getString(R.string.call_end), RED, 76);
        end.setTextSize(14);
        end.setOnClickListener(v -> CallService.act(CallService.HANG_UP));
        endButtons.addView(end, new LinearLayout.LayoutParams(dp(76), dp(76)));
        root.addView(endButtons);

        setContentView(root);
        if (Build.VERSION.SDK_INT >= 33)
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::back);
    }

    @Override
    protected void onResume() {
        super.onResume();
        CallService.listener = this::refresh;
        handler.post(tick);
    }

    @Override
    protected void onPause() {
        if (CallService.listener != null) CallService.listener = null;
        handler.removeCallbacks(tick);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        proximity(false);
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        back();
    }

    /** Back leaves the call going (its notification brings this screen back), but not a ringing one. */
    @SuppressWarnings("deprecation")
    private void back() {
        Call c = CallService.primary();
        if (keypad.getVisibility() == View.VISIBLE) showKeypad(false);
        else if (c == null || c.getState() != Call.STATE_RINGING) finish();
    }

    @SuppressWarnings("deprecation")
    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        Call c = CallService.primary();
        if ((code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN)
                && c != null && c.getState() == Call.STATE_RINGING && CallService.instance != null) {
            CallService.instance.stopRinging();
            return true;
        }
        return super.onKeyDown(code, e);
    }

    @SuppressWarnings("deprecation")
    private void refresh() {
        Call c = CallService.primary();
        if (c == null) {
            if (!ended) {
                ended = true;
                status.setText(R.string.call_ended);
                ringButtons.setVisibility(View.GONE);
                endButtons.setVisibility(View.GONE);
                controls.setVisibility(View.GONE);
                keypad.setVisibility(View.GONE);
                holdLine.setVisibility(View.GONE);
                proximity(false);
                handler.postDelayed(() -> { if (CallService.primary() == null) finish(); }, 1200);
            }
            return;
        }
        ended = false;
        int state = c.getState();
        name.setText(who(c));
        if (state == Call.STATE_ACTIVE) {
            long since = c.getDetails().getConnectTimeMillis();
            String time = since > 0 ? DateUtils.formatElapsedTime((System.currentTimeMillis() - since) / 1000) : "";
            status.setText(tones.length() > 0 ? tones : time);
        } else {
            status.setText(stateText(state));
        }

        boolean ringing = state == Call.STATE_RINGING;
        ringButtons.setVisibility(ringing ? View.VISIBLE : View.GONE);
        endButtons.setVisibility(ringing ? View.GONE : View.VISIBLE);
        if (ringing) {
            controls.setVisibility(View.GONE);
            keypad.setVisibility(View.GONE);
        } else if (keypad.getVisibility() != View.VISIBLE) {
            controls.setVisibility(View.VISIBLE);
        }

        CallService s = CallService.instance;
        CallAudioState a = s == null ? null : s.getCallAudioState();
        boolean muted = a != null && a.isMuted();
        int route = a == null ? CallAudioState.ROUTE_EARPIECE : a.getRoute();
        lit(mute, muted);
        lit(speaker, route == CallAudioState.ROUTE_SPEAKER || route == CallAudioState.ROUTE_BLUETOOTH);
        speaker.setText(route == CallAudioState.ROUTE_BLUETOOTH ? R.string.call_bluetooth : R.string.call_speaker);
        boolean canHold = c.getDetails().can(Call.Details.CAPABILITY_HOLD)
                || c.getDetails().can(Call.Details.CAPABILITY_SUPPORT_HOLD);
        hold.setEnabled(canHold || state == Call.STATE_HOLDING);
        hold.setAlpha(hold.isEnabled() ? 1f : 0.35f);
        lit(hold, state == Call.STATE_HOLDING);

        Call other = null;
        for (Call o : CallService.calls) if (o != c && o.getState() != Call.STATE_DISCONNECTED) other = o;
        if (other != null) {
            holdLine.setVisibility(View.VISIBLE);
            holdLine.setText(getString(other.getState() == Call.STATE_HOLDING ? R.string.call_on_hold_other
                    : R.string.call_other, who(other)));
        } else {
            holdLine.setVisibility(View.GONE);
        }

        sims(c, state);
        // The screen goes dark at the ear: only for the earpiece, on a call that is going on.
        proximity(!ringing && state != Call.STATE_HOLDING && route != CallAudioState.ROUTE_SPEAKER
                && route != CallAudioState.ROUTE_BLUETOOTH && keypad.getVisibility() != View.VISIBLE);
    }

    private String stateText(int state) {
        switch (state) {
            case Call.STATE_RINGING: return getString(R.string.call_incoming);
            case Call.STATE_HOLDING: return getString(R.string.call_on_hold);
            case Call.STATE_SELECT_PHONE_ACCOUNT: return getString(R.string.call_choose_sim);
            case Call.STATE_DISCONNECTING:
            case Call.STATE_DISCONNECTED: return getString(R.string.call_ended);
            default: return getString(R.string.call_calling);
        }
    }

    /** The name Android or the contacts give the caller, or the number. */
    private String who(Call c) {
        String n = c.getDetails().getCallerDisplayName();
        if ((n == null || n.isEmpty()) && Build.VERSION.SDK_INT >= 30) n = c.getDetails().getContactDisplayName();
        if (n != null && !n.isEmpty()) return n;
        String number = CallService.number(c);
        if (number.isEmpty()) return getString(R.string.call_unknown);
        if (!number.equals(lookedUp)) {
            lookedUp = number;
            lookedUpName = Calls.nameFor(this, number);
        }
        return lookedUpName != null ? lookedUpName : number;
    }

    /** Android asks which SIM to call from (dual SIM, "ask every time"): one button each. */
    @SuppressWarnings("deprecation")
    private void sims(Call c, int state) {
        if (state != Call.STATE_SELECT_PHONE_ACCOUNT) {
            simChoice.removeAllViews();
            return;
        }
        if (simChoice.getChildCount() > 0) return;
        List<PhoneAccountHandle> handles = new ArrayList<>();
        for (Bundle b : new Bundle[]{c.getDetails().getIntentExtras(), c.getDetails().getExtras()}) {
            if (b == null || !handles.isEmpty()) continue;
            ArrayList<Parcelable> list = b.getParcelableArrayList(Call.AVAILABLE_PHONE_ACCOUNTS);
            if (list != null) for (Parcelable p : list) if (p instanceof PhoneAccountHandle) handles.add((PhoneAccountHandle) p);
        }
        TelecomManager tm = getSystemService(TelecomManager.class);
        for (final PhoneAccountHandle h : handles) {
            PhoneAccount account = null;
            try { account = tm.getPhoneAccount(h); } catch (RuntimeException ignored) { }
            TextView b = text(18, WHITE);
            b.setText(account != null && account.getLabel() != null ? account.getLabel() : h.getId());
            b.setGravity(Gravity.CENTER);
            b.setPadding(dp(16), dp(14), dp(16), dp(14));
            android.graphics.drawable.GradientDrawable pill = new android.graphics.drawable.GradientDrawable();
            pill.setColor(KEY);
            pill.setCornerRadius(dp(26));
            b.setBackground(new android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(0x40FFFFFF), pill, null));
            b.setOnClickListener(v -> c.phoneAccountSelected(h, false));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(10);
            simChoice.addView(b, lp);
        }
    }

    @SuppressWarnings("deprecation")
    private void toggleHold() {
        Call c = CallService.primary();
        if (c == null) return;
        if (c.getState() == Call.STATE_HOLDING) c.unhold();
        else c.hold();
    }

    /** The held call back; Android holds the other one. */
    @SuppressWarnings("deprecation")
    private void swap() {
        for (Call o : CallService.calls) if (o.getState() == Call.STATE_HOLDING) { o.unhold(); return; }
    }

    /** Earpiece, speaker, Bluetooth (where there is one), and round again. */
    private void nextRoute() {
        CallService s = CallService.instance;
        CallAudioState a = s == null ? null : s.getCallAudioState();
        if (a == null) return;
        boolean bt = (a.getSupportedRouteMask() & CallAudioState.ROUTE_BLUETOOTH) != 0;
        int next;
        if (a.getRoute() == CallAudioState.ROUTE_SPEAKER) next = bt ? CallAudioState.ROUTE_BLUETOOTH : CallAudioState.ROUTE_WIRED_OR_EARPIECE;
        else if (a.getRoute() == CallAudioState.ROUTE_BLUETOOTH) next = CallAudioState.ROUTE_WIRED_OR_EARPIECE;
        else next = CallAudioState.ROUTE_SPEAKER;
        s.setAudioRoute(next);
    }

    private void showKeypad(boolean show) {
        keypad.setVisibility(show ? View.VISIBLE : View.GONE);
        controls.setVisibility(show ? View.GONE : View.VISIBLE);
        if (!show) tones.setLength(0);
        refresh();
    }

    private void proximity(boolean on) {
        if (proximity == null) return;
        if (on && !proximity.isHeld()) proximity.acquire();
        else if (!on && proximity.isHeld()) proximity.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY);
    }

    // ---- views ----

    private GridLayout grid() {
        GridLayout g = new GridLayout(this);
        g.setColumnCount(3);
        g.setPadding(0, dp(16), 0, 0);
        return g;
    }

    private TextView control(int label, View.OnClickListener click) {
        TextView t = roundKey(getString(label), KEY, 78);
        t.setTextSize(13);
        t.setOnClickListener(click);
        controls.addView(t, cell(78));
        return t;
    }

    private GridLayout.LayoutParams cell(int size) {
        GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
        lp.width = lp.height = dp(size);
        lp.setMargins(dp(14), dp(10), dp(14), dp(10));
        return lp;
    }

    private TextView roundKey(String label, int color, int size) {
        TextView t = text(28, WHITE);
        t.setText(label);
        t.setGravity(Gravity.CENTER);
        t.setBackground(Calls.round(color));
        t.setMinimumWidth(dp(size));
        t.setMinimumHeight(dp(size));
        return t;
    }

    /** A control that is on: light with dark text. */
    private void lit(TextView t, boolean on) {
        t.setBackground(Calls.round(on ? WHITE : KEY));
        t.setTextColor(on ? Color.BLACK : WHITE);
    }

    private TextView text(float size, int color) {
        TextView t = new TextView(this);
        t.setTextSize(size);
        t.setTextColor(color);
        return t;
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
