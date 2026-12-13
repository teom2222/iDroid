// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Android's own apps, for when this app is Android's Home screen (Daily.setHomeOffered) and
 * Android's launcher is not there to open them: a list with a search, opened from iOS's
 * notification (IosService), the settings, or a long press on the app's icon.
 */
public final class AppsActivity extends Activity {
    private static final int WHITE = 0xFFF5F5F7, GREY = 0xFF8E8E93, CARD = 0xFF1C1C1E;

    private static final class App {
        final String label, pkg, cls;
        Drawable icon;
        App(String label, String pkg, String cls) { this.label = label; this.pkg = pkg; this.cls = cls; }
    }

    private final List<App> all = new ArrayList<>();
    private final List<App> shown = new ArrayList<>();
    private BaseAdapter adapter;
    private String filter = "";

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);
        root.setFitsSystemWindows(true);
        root.setPadding(dp(16), dp(12), dp(16), 0);

        TextView title = new TextView(this);
        title.setText(R.string.apps_title);
        title.setTextSize(28);
        title.setTextColor(WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        EditText search = new EditText(this);
        search.setHint(R.string.apps_search);
        search.setHintTextColor(GREY);
        search.setTextColor(WHITE);
        search.setSingleLine();
        search.setBackgroundColor(CARD);
        search.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sp.topMargin = dp(12);
        sp.bottomMargin = dp(8);
        root.addView(search, sp);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) {
                filter = s.toString().trim().toLowerCase(Locale.ROOT);
                refilter();
            }
        });

        ListView list = new ListView(this);
        list.setDivider(null);
        adapter = new BaseAdapter() {
            @Override public int getCount() { return shown.size(); }
            @Override public Object getItem(int i) { return shown.get(i); }
            @Override public long getItemId(int i) { return i; }
            @Override public View getView(int i, View view, ViewGroup parent) { return row(shown.get(i), view); }
        };
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, i, id) -> open(shown.get(i)));
        root.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);
        load();
    }

    /** The launcher's apps, without this one, in the order of their names; icons after. */
    private void load() {
        final PackageManager pm = getPackageManager();
        new Thread(() -> {
            Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> found = pm.queryIntentActivities(launcher, 0);
            final List<App> apps = new ArrayList<>();
            for (ResolveInfo r : found) {
                if (getPackageName().equals(r.activityInfo.packageName)) continue;
                apps.add(new App(String.valueOf(r.loadLabel(pm)), r.activityInfo.packageName, r.activityInfo.name));
            }
            final java.text.Collator order = java.text.Collator.getInstance();
            Collections.sort(apps, (a, b) -> order.compare(a.label, b.label));
            runOnUiThread(() -> {
                all.clear();
                all.addAll(apps);
                refilter();
            });
            for (App a : apps) {
                try {
                    a.icon = pm.getActivityIcon(new android.content.ComponentName(a.pkg, a.cls));
                } catch (PackageManager.NameNotFoundException ignored) { }
            }
            runOnUiThread(adapter::notifyDataSetChanged);
        }, "apps").start();
    }

    private void refilter() {
        shown.clear();
        for (App a : all)
            if (filter.isEmpty() || a.label.toLowerCase(Locale.ROOT).contains(filter)) shown.add(a);
        adapter.notifyDataSetChanged();
    }

    private View row(App a, View reuse) {
        LinearLayout row;
        ImageView icon;
        TextView name;
        if (reuse instanceof LinearLayout) {
            row = (LinearLayout) reuse;
            icon = (ImageView) row.getChildAt(0);
            name = (TextView) row.getChildAt(1);
        } else {
            row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(4), dp(8), dp(4), dp(8));
            icon = new ImageView(this);
            row.addView(icon, new LinearLayout.LayoutParams(dp(44), dp(44)));
            name = new TextView(this);
            name.setTextSize(17);
            name.setTextColor(WHITE);
            name.setPadding(dp(14), 0, 0, 0);
            row.addView(name);
        }
        icon.setImageDrawable(a.icon);
        name.setText(a.label);
        return row;
    }

    private void open(App a) {
        // A pinned screen (Daily.pinned) lets no other app's task start: Android would refuse it
        // with no word of why.
        android.app.ActivityManager am = getSystemService(android.app.ActivityManager.class);
        if (am != null && am.getLockTaskModeState() != android.app.ActivityManager.LOCK_TASK_MODE_NONE) {
            android.widget.Toast.makeText(this, R.string.apps_pinned, android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        try {
            startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    .setClassName(a.pkg, a.cls)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED));
            finish();
        } catch (RuntimeException e) {
            android.widget.Toast.makeText(this, getString(R.string.apps_cannot_open, a.label), android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
