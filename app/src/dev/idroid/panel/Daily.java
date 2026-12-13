// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;

/**
 * The choices that make iOS here a phone to use every day (SettingsActivity, "Daily use"):
 * iOS kept running with its sound when the app is in the background (IosService), the
 * screen's sleep, and the app as Android's Home screen (HomeAlias), so that Android's Home
 * gesture and button bring iOS's Home Screen instead of Android's launcher.
 */
final class Daily {
    private static final String PREFS = "daily", BACKGROUND = "background", KEEP_SCREEN_ON = "keep-screen-on", PIN = "pin",
            STATUS_BAR = "status-bar", ISLAND = "island", IOS_CALLS = "ios-calls", CAMERA_60 = "camera-60",
            FACE_LOCK = "face-lock", FACE_LOCK_DELAY = "face-lock-delay", GPU_COMPRESSED = "gpu-compressed", HZ_60 = "hz-60", LIGHT_GRAPHICS = "light-graphics", OWN_KERNEL = "own-kernel", DIAGNOSTICS = "diagnostics", UI_FIRST = "ui-first", IOS_FACE_ID = "ios-face-id", WIFI = "wifi";
    /** The activity alias that answers Android's Home intent (AndroidManifest.xml). */
    static final String HOME_ALIAS = "dev.idroid.panel.HomeAlias";

    private Daily() { }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** iOS and its sound go on while the app is in the background: on unless turned off. */
    static boolean background(Context c) {
        return prefs(c).getBoolean(BACKGROUND, true);
    }

    static void setBackground(Context c, boolean on) {
        prefs(c).edit().putBoolean(BACKGROUND, on).apply();
    }

    /** The screen stays on while iOS shows: off, so Android's own sleep timer applies. */
    static boolean keepScreenOn(Context c) {
        return prefs(c).getBoolean(KEEP_SCREEN_ON, false);
    }

    static void setKeepScreenOn(Context c, boolean on) {
        prefs(c).edit().putBoolean(KEEP_SCREEN_ON, on).apply();
    }

    /**
     * iOS is pinned to the screen (Android's screen pinning): Android's Home and Recents
     * gestures do nothing until it is unpinned. Off unless turned on.
     */
    static boolean pinned(Context c) {
        return prefs(c).getBoolean(PIN, false);
    }

    static void setPinned(Context c, boolean on) {
        prefs(c).edit().putBoolean(PIN, on).apply();
    }

    /** The top island over iOS's screen (Island): on unless turned off. */
    static boolean island(Context c) {
        return prefs(c).getBoolean(ISLAND, true);
    }

    static void setIsland(Context c, boolean on) {
        prefs(c).edit().putBoolean(ISLAND, on).apply();
    }

    /** Face unlock over iOS (FaceLock): off unless turned on. */
    static boolean faceLock(Context c) {
        return prefs(c).getBoolean(FACE_LOCK, false);
    }

    static void setFaceLock(Context c, boolean on) {
        prefs(c).edit().putBoolean(FACE_LOCK, on).apply();
    }

    /**
     * Face ID on iOS's own lock screen (FaceIdLink, guest/faceid): iOS keeps its lock screen,
     * which the phone's face unlock (or its PIN) puts away. Off unless turned on; takes effect
     * at the next start of iOS.
     */
    static boolean iosFaceId(Context c) {
        return prefs(c).getBoolean(IOS_FACE_ID, false);
    }

    static void setIosFaceId(Context c, boolean on) {
        prefs(c).edit().putBoolean(IOS_FACE_ID, on).apply();
    }

    /** Minutes away after which face unlock asks again: 0, 1 or 5 (a screen turned off always). */
    static int faceLockDelay(Context c) {
        return prefs(c).getInt(FACE_LOCK_DELAY, 0);
    }

    static void setFaceLockDelay(Context c, int minutes) {
        prefs(c).edit().putInt(FACE_LOCK_DELAY, minutes).apply();
    }

    private static ComponentName homeAlias(Context c) {
        return new ComponentName(c.getPackageName(), HOME_ALIAS);
    }

    /** Whether the app offers itself as Android's Home screen (the alias is enabled). */
    static boolean homeOffered(Context c) {
        int s = c.getPackageManager().getComponentEnabledSetting(homeAlias(c));
        return s == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
    }

    static void setHomeOffered(Context c, boolean on) {
        c.getPackageManager().setComponentEnabledSetting(homeAlias(c),
                on ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED : PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP);
    }

    /** Whether Android now takes this app as its Home screen. */
    static boolean isHome(Context c) {
        android.content.Intent home = new android.content.Intent(android.content.Intent.ACTION_MAIN)
                .addCategory(android.content.Intent.CATEGORY_HOME);
        android.content.pm.ResolveInfo r = c.getPackageManager().resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
        return r != null && r.activityInfo != null && c.getPackageName().equals(r.activityInfo.packageName);
    }

    /** iOS's status bar shows Android's Wi-Fi, mobile network and Bluetooth (guest/statusd). On unless turned off. */
    static boolean statusBar(Context c) {
        return prefs(c).getBoolean(STATUS_BAR, true);
    }

    static void setStatusBar(Context c, boolean on) {
        prefs(c).edit().putBoolean(STATUS_BAR, on).apply();
    }

    /**
     * Android's calls in iOS's own call screen (guest/calls, CallLink), with iOS's call service
     * back on. Off unless turned on: it is not tried on a phone yet, and Android's call screen
     * stays the way in for any call iOS does not show.
     */
    static boolean iosCalls(Context c) {
        return prefs(c).getBoolean(IOS_CALLS, false);
    }

    static void setIosCalls(Context c, boolean on) {
        prefs(c).edit().putBoolean(IOS_CALLS, on).apply();
    }

    /**
     * iOS's camera at up to 60 frames a second, 1080p60 video and the ultra-wide lens, through
     * Daily OS's own camera provider (guest/camera, CameraProfile). Off unless turned on: it is
     * not tried on a phone yet.
     */
    static boolean camera60(Context c) {
        return prefs(c).getBoolean(CAMERA_60, false);
    }

    static void setCamera60(Context c, boolean on) {
        prefs(c).edit().putBoolean(CAMERA_60, on).apply();
    }

    /**
     * Turnip keeps its pictures UBWC-compressed, with TP_UBWC_FLAG_HINT set as the system
     * drivers of recent firmware set it (docs/gpu/adreno-740-turnip.md, run E3: 71 to 101
     * frames a second while scrolling where uncompressed gave up to 87, and less memory traffic,
     * so less heat). On unless turned off; off where the firmware's driver differs, which shows
     * as diamond-shaped black dots. Only Turnip's use of the GPU changes.
     */
    static boolean gpuCompressed(Context c) {
        return prefs(c).getBoolean(GPU_COMPRESSED, true);
    }

    static void setGpuCompressed(Context c, boolean on) {
        prefs(c).edit().putBoolean(GPU_COMPRESSED, on).apply();
    }

    /** iOS draws at 60 frames a second at most, for the battery and the heat: off unless turned on. */
    static boolean hz60(Context c) {
        return prefs(c).getBoolean(HZ_60, false);
    }

    static void setHz60(Context c, boolean on) {
        prefs(c).edit().putBoolean(HZ_60, on).apply();
    }

    /** iOS's interface ahead of its background daemons on the phone's processors (Priorities): on unless turned off. */
    static boolean uiFirst(Context c) {
        return prefs(c).getBoolean(UI_FIRST, true);
    }

    static void setUiFirst(Context c, boolean on) {
        prefs(c).edit().putBoolean(UI_FIRST, on).apply();
    }

    /**
     * Lighter iOS graphics: iOS's own Reduce Transparency, so its glass and blurs are drawn
     * solid. Those are most of the GPU's work in a frame here: off unless turned on.
     */
    static boolean lightGraphics(Context c) {
        return prefs(c).getBoolean(LIGHT_GRAPHICS, false);
    }

    static void setLightGraphics(Context c, boolean on) {
        prefs(c).edit().putBoolean(LIGHT_GRAPHICS, on).apply();
    }

    /**
     * Daily OS's own build of ikernel (libikernel_daily.so, scripts/build-ikernel-linux.sh),
     * from this branch's kernel sources, in place of the official libikernel.so: off unless
     * turned on, while it is new.
     */
    static boolean ownKernel(Context c) {
        return prefs(c).getBoolean(OWN_KERNEL, true);
    }

    static void setOwnKernel(Context c, boolean on) {
        prefs(c).edit().putBoolean(OWN_KERNEL, on).apply();
    }

    /**
     * ikernel logs what iOS asks of hardware it does not emulate (--log missing): the drivers
     * for Face ID, Wi-Fi and the modem are written from these logs. Slower: off unless turned on.
     */
    /**
     * The phone's Wi-Fi shown to iOS as its own (kernel/wifi.h): en0 becomes an 802.11
     * interface and wifid runs. Needs Daily OS's own kernel. On unless turned off, so it can be
     * turned off if iOS does not start with it.
     */
    static boolean wifi(Context c) {
        return prefs(c).getBoolean(WIFI, true);
    }

    static void setWifi(Context c, boolean on) {
        prefs(c).edit().putBoolean(WIFI, on).apply();
    }

    static boolean diagnostics(Context c) {
        return prefs(c).getBoolean(DIAGNOSTICS, false);
    }

    static void setDiagnostics(Context c, boolean on) {
        prefs(c).edit().putBoolean(DIAGNOSTICS, on).apply();
    }
}
