// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.app.Activity;
import android.app.role.RoleManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.provider.ContactsContract;
import android.telecom.TelecomManager;

import java.util.ArrayList;
import java.util.List;

/**
 * Phone calls through Android's own telephony, shown in this app (DialerActivity, CallActivity,
 * CallService): iOS here has no cellular of its own. Android hands the calls' screens to this app
 * only while it is the default phone app (requestDefaultDialer).
 */
final class Calls {
    static final int REQUEST_ROLE = 7301, REQUEST_PERMISSIONS = 7302;

    private Calls() { }

    static boolean isDefaultDialer(Context c) {
        if (Build.VERSION.SDK_INT >= 29) {
            RoleManager rm = c.getSystemService(RoleManager.class);
            return rm != null && rm.isRoleHeld(RoleManager.ROLE_DIALER);
        }
        TelecomManager tm = c.getSystemService(TelecomManager.class);
        return tm != null && c.getPackageName().equals(tm.getDefaultDialerPackage());
    }

    /**
     * Asks Android to make this app the phone app (its own dialog; the answer comes to
     * a.onActivityResult with REQUEST_ROLE). Returns the intent it started, or null when this
     * app is already the phone app or Android offers no way to ask.
     */
    static Intent requestDefaultDialer(Activity a) {
        if (isDefaultDialer(a)) return null;
        Intent i;
        if (Build.VERSION.SDK_INT >= 29) {
            RoleManager rm = a.getSystemService(RoleManager.class);
            if (rm == null || !rm.isRoleAvailable(RoleManager.ROLE_DIALER)) return null;
            i = rm.createRequestRoleIntent(RoleManager.ROLE_DIALER);
        } else {
            i = new Intent(TelecomManager.ACTION_CHANGE_DEFAULT_DIALER)
                    .putExtra(TelecomManager.EXTRA_CHANGE_DEFAULT_DIALER_PACKAGE_NAME, a.getPackageName());
        }
        try {
            a.startActivityForResult(i, REQUEST_ROLE);
            return i;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Asks for the permissions calls need that are not granted yet; true when none is missing. */
    static boolean requestPermissions(Activity a) {
        List<String> need = new ArrayList<>();
        need.add(Manifest.permission.CALL_PHONE);
        need.add(Manifest.permission.READ_CALL_LOG);
        need.add(Manifest.permission.READ_CONTACTS);
        if (Build.VERSION.SDK_INT >= 33) need.add(Manifest.permission.POST_NOTIFICATIONS);
        if (Daily.wifi(a)) {  // the Wi-Fi network's name (WifiLink): Android shows it only with location
            need.add(Manifest.permission.ACCESS_FINE_LOCATION);
            need.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        List<String> missing = new ArrayList<>();
        for (String p : need)
            if (a.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) missing.add(p);
        if (missing.isEmpty()) return true;
        a.requestPermissions(missing.toArray(new String[0]), REQUEST_PERMISSIONS);
        return false;
    }

    static boolean granted(Context c, String permission) {
        return c.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    /** Places a call (Android asks for the SIM, through CallService, where it needs one). */
    static boolean place(Context c, String number) {
        number = number == null ? "" : number.trim();
        if (number.isEmpty() || !granted(c, Manifest.permission.CALL_PHONE)) return false;
        TelecomManager tm = c.getSystemService(TelecomManager.class);
        try {
            tm.placeCall(Uri.fromParts("tel", number, null), null);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** The contact's name for a number, or null. */
    static String nameFor(Context c, String number) {
        if (number == null || number.isEmpty() || !granted(c, Manifest.permission.READ_CONTACTS)) return null;
        Uri uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number));
        try (Cursor cur = c.getContentResolver().query(uri,
                new String[]{ContactsContract.PhoneLookup.DISPLAY_NAME}, null, null, null)) {
            if (cur != null && cur.moveToFirst()) return cur.getString(0);
        } catch (RuntimeException ignored) { }
        return null;
    }

    /** A round button's background, with a ripple when pressed. */
    static Drawable round(int color) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        return new RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), g, null);
    }
}
