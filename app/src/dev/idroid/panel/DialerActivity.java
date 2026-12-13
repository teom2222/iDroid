// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.text.Editable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.format.DateUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The phone: a keypad, the recent calls and the contacts, calling through Android's telephony
 * (Calls.place). Android's "dial" and tel: links open here once this app is the phone app.
 */
public final class DialerActivity extends Activity {
    private static final int WHITE = 0xFFF5F5F7, GREY = 0xFF8E8E93, CARD = 0xFF1C1C1E, KEY = 0xFF2A2A2D,
            GREEN = 0xFF2EB85C, RED = 0xFFE5484D, ACCENT = 0xFF5AA9FF;
    private static final String KEYS = "123456789*0#";
    private static final String[] LETTERS = {"", "ABC", "DEF", "GHI", "JKL", "MNO", "PQRS", "TUV", "WXYZ", "", "+", ""};

    private static final class Entry {
        final String title, sub, number;
        final boolean missed;
        Entry(String title, String sub, String number, boolean missed) {
            this.title = title; this.sub = sub; this.number = number; this.missed = missed;
        }
    }

    private final List<Entry> recents = new ArrayList<>(), contacts = new ArrayList<>(), shownContacts = new ArrayList<>();
    private BaseAdapter recentsAdapter, contactsAdapter;
    private TextView number, banner;
    private final View[] pages = new View[3];
    private final TextView[] tabs = new TextView[3];
    private String filter = "";

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);
        root.setFitsSystemWindows(true);

        banner = new TextView(this);
        banner.setText(R.string.call_make_default);
        banner.setTextColor(ACCENT);
        banner.setTextSize(15);
        banner.setGravity(Gravity.CENTER);
        banner.setPadding(dp(16), dp(12), dp(16), dp(12));
        banner.setBackgroundColor(CARD);
        banner.setOnClickListener(v -> Calls.requestDefaultDialer(this));
        root.addView(banner);

        FrameLayout content = new FrameLayout(this);
        pages[0] = keypadPage();
        recentsAdapter = adapter(recents);
        pages[1] = listPage(R.string.call_recents, null, recentsAdapter, recents);
        EditText search = new EditText(this);
        search.setHint(R.string.call_search);
        search.setHintTextColor(GREY);
        search.setTextColor(WHITE);
        search.setSingleLine();
        search.setBackgroundColor(CARD);
        search.setPadding(dp(12), dp(10), dp(12), dp(10));
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) {
                filter = s.toString().trim().toLowerCase(Locale.ROOT);
                refilter();
            }
        });
        contactsAdapter = adapter(shownContacts);
        pages[2] = listPage(R.string.call_contacts, search, contactsAdapter, shownContacts);
        for (View p : pages) content.addView(p);
        root.addView(content, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        LinearLayout bar = new LinearLayout(this);
        bar.setBackgroundColor(CARD);
        int[] labels = {R.string.call_keypad, R.string.call_recents, R.string.call_contacts};
        for (int i = 0; i < 3; i++) {
            final int page = i;
            TextView t = new TextView(this);
            t.setText(labels[i]);
            t.setTextSize(14);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, dp(14), 0, dp(14));
            t.setOnClickListener(v -> show(page));
            tabs[i] = t;
            bar.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        }
        root.addView(bar);
        setContentView(root);
        show(0);
        Calls.requestPermissions(this);
        take(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        take(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        banner.setVisibility(Calls.isDefaultDialer(this) ? View.GONE : View.VISIBLE);
        load();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        load();
    }

    /** Android's "dial" (ACTION_DIAL, tel: links): the number on the keypad, not yet called. */
    private void take(Intent i) {
        if (i == null) return;
        Uri data = i.getData();
        if (data != null && "tel".equals(data.getScheme())) {
            number.setText(data.getSchemeSpecificPart());
            show(0);
        }
    }

    private void call(String n) {
        if (!Calls.granted(this, Manifest.permission.CALL_PHONE)) {
            Calls.requestPermissions(this);
            return;
        }
        if (Calls.place(this, n)) number.setText("");
        else Toast.makeText(this, R.string.call_failed, Toast.LENGTH_SHORT).show();
    }

    private void show(int page) {
        for (int i = 0; i < 3; i++) {
            pages[i].setVisibility(i == page ? View.VISIBLE : View.GONE);
            tabs[i].setTextColor(i == page ? WHITE : GREY);
            tabs[i].setTypeface(i == page ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        }
    }

    // ---- the keypad ----

    private View keypadPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setGravity(Gravity.CENTER_HORIZONTAL);
        page.setPadding(dp(16), dp(24), dp(16), dp(16));

        LinearLayout line = new LinearLayout(this);
        line.setGravity(Gravity.CENTER_VERTICAL);
        number = new TextView(this);
        number.setTextSize(36);
        number.setTextColor(WHITE);
        number.setGravity(Gravity.CENTER);
        number.setSingleLine();
        number.setEllipsize(android.text.TextUtils.TruncateAt.START);
        line.addView(new View(this), new LinearLayout.LayoutParams(dp(48), 1));
        line.addView(number, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView back = new TextView(this);
        back.setText("⌫");
        back.setTextSize(26);
        back.setTextColor(GREY);
        back.setGravity(Gravity.CENTER);
        back.setOnClickListener(v -> {
            CharSequence s = number.getText();
            if (s.length() > 0) number.setText(s.subSequence(0, s.length() - 1));
        });
        back.setOnLongClickListener(v -> { number.setText(""); return true; });
        line.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));
        page.addView(line, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        page.addView(new View(this), new LinearLayout.LayoutParams(1, 0, 1));
        GridLayout grid = new GridLayout(this);
        grid.setColumnCount(3);
        for (int i = 0; i < KEYS.length(); i++) {
            final String key = String.valueOf(KEYS.charAt(i));
            SpannableString label = new SpannableString(LETTERS[i].isEmpty() ? key : key + "\n" + LETTERS[i]);
            if (!LETTERS[i].isEmpty()) {
                int from = key.length() + 1;
                label.setSpan(new RelativeSizeSpan(0.32f), from, label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                label.setSpan(new ForegroundColorSpan(GREY), from, label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            TextView k = new TextView(this);
            k.setText(label);
            k.setTextSize(32);
            k.setTextColor(WHITE);
            k.setGravity(Gravity.CENTER);
            k.setLineSpacing(0, 0.85f);
            k.setBackground(Calls.round(KEY));
            k.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                number.append(key);
            });
            if (key.equals("0")) k.setOnLongClickListener(v -> { number.append("+"); return true; });
            GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
            lp.width = lp.height = dp(78);
            lp.setMargins(dp(12), dp(8), dp(12), dp(8));
            grid.addView(k, lp);
        }
        page.addView(grid);

        TextView call = new TextView(this);
        call.setText(R.string.call_call);
        call.setTextSize(15);
        call.setTextColor(WHITE);
        call.setGravity(Gravity.CENTER);
        call.setBackground(Calls.round(GREEN));
        call.setOnClickListener(v -> {
            String n = number.getText().toString();
            if (n.isEmpty() && !recents.isEmpty()) number.setText(recents.get(0).number); // the last number, as phones do
            else call(n);
        });
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(dp(78), dp(78));
        cp.topMargin = dp(14);
        page.addView(call, cp);
        page.addView(new View(this), new LinearLayout.LayoutParams(1, 0, 1));
        return page;
    }

    // ---- recents and contacts ----

    private View listPage(int title, View header, BaseAdapter adapter, List<Entry> items) {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(16), dp(12), dp(16), 0);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(28);
        t.setTextColor(WHITE);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        page.addView(t);
        if (header != null) {
            LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            hp.topMargin = dp(12);
            hp.bottomMargin = dp(8);
            page.addView(header, hp);
        }
        ListView list = new ListView(this);
        list.setDivider(null);
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, i, id) -> call(items.get(i).number));
        list.setOnItemLongClickListener((p, v, i, id) -> {
            number.setText(items.get(i).number);
            show(0);
            return true;
        });
        page.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        return page;
    }

    private BaseAdapter adapter(List<Entry> items) {
        return new BaseAdapter() {
            @Override public int getCount() { return items.size(); }
            @Override public Object getItem(int i) { return items.get(i); }
            @Override public long getItemId(int i) { return i; }
            @Override public View getView(int i, View reuse, ViewGroup parent) {
                LinearLayout row;
                if (reuse instanceof LinearLayout) row = (LinearLayout) reuse;
                else {
                    row = new LinearLayout(DialerActivity.this);
                    row.setOrientation(LinearLayout.VERTICAL);
                    row.setPadding(dp(4), dp(10), dp(4), dp(10));
                    TextView a = new TextView(DialerActivity.this);
                    a.setTextSize(17);
                    a.setSingleLine();
                    row.addView(a);
                    TextView b = new TextView(DialerActivity.this);
                    b.setTextSize(13);
                    b.setTextColor(GREY);
                    b.setSingleLine();
                    row.addView(b);
                }
                Entry e = items.get(i);
                TextView a = (TextView) row.getChildAt(0);
                a.setText(e.title);
                a.setTextColor(e.missed ? RED : WHITE);
                ((TextView) row.getChildAt(1)).setText(e.sub);
                return row;
            }
        };
    }

    /** The call log and the contacts, read again each time the screen comes back. */
    private void load() {
        final boolean log = Calls.granted(this, Manifest.permission.READ_CALL_LOG);
        final boolean people = Calls.granted(this, Manifest.permission.READ_CONTACTS);
        if (!log && !people) return;
        new Thread(() -> {
            final List<Entry> r = log ? readRecents() : new ArrayList<>();
            final List<Entry> c = people ? readContacts() : new ArrayList<>();
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                recents.clear();
                recents.addAll(r);
                recentsAdapter.notifyDataSetChanged();
                contacts.clear();
                contacts.addAll(c);
                refilter();
            });
        }, "dialer").start();
    }

    private List<Entry> readRecents() {
        List<Entry> out = new ArrayList<>();
        String[] cols = {CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE, CallLog.Calls.DATE};
        try (Cursor c = getContentResolver().query(CallLog.Calls.CONTENT_URI, cols, null, null,
                CallLog.Calls.DATE + " DESC")) {
            long now = System.currentTimeMillis();
            while (c != null && c.moveToNext() && out.size() < 300) {
                String n = c.getString(0) == null ? "" : c.getString(0);
                String name = c.getString(1);
                int type = c.getInt(2);
                int kind = type == CallLog.Calls.MISSED_TYPE ? R.string.call_missed
                        : type == CallLog.Calls.OUTGOING_TYPE ? R.string.call_outgoing
                        : type == CallLog.Calls.REJECTED_TYPE || type == CallLog.Calls.BLOCKED_TYPE ? R.string.call_declined
                        : R.string.call_incoming_log;
                String when = DateUtils.getRelativeTimeSpanString(c.getLong(3), now, DateUtils.MINUTE_IN_MILLIS).toString();
                String title = name != null && !name.isEmpty() ? name : n.isEmpty() ? getString(R.string.call_unknown) : n;
                out.add(new Entry(title, getString(kind) + " · " + when, n, type == CallLog.Calls.MISSED_TYPE));
            }
        } catch (RuntimeException ignored) { }
        return out;
    }

    private List<Entry> readContacts() {
        List<Entry> out = new ArrayList<>();
        String[] cols = {ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER};
        try (Cursor c = getContentResolver().query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, cols, null, null,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " COLLATE LOCALIZED ASC")) {
            while (c != null && c.moveToNext()) {
                String n = c.getString(1);
                if (n == null || n.isEmpty()) continue;
                String name = c.getString(0);
                out.add(new Entry(name == null || name.isEmpty() ? n : name, n, n, false));
            }
        } catch (RuntimeException ignored) { }
        return out;
    }

    /** By name, or by the digits of the number. */
    private void refilter() {
        shownContacts.clear();
        String digits = filter.replaceAll("[^0-9+]", "");
        for (Entry e : contacts) {
            if (filter.isEmpty() || e.title.toLowerCase(Locale.ROOT).contains(filter)
                    || (!digits.isEmpty() && e.number.replaceAll("[^0-9+]", "").contains(digits)))
                shownContacts.add(e);
        }
        contactsAdapter.notifyDataSetChanged();
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
