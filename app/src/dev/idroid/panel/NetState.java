// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.wifi.WifiManager;
import android.telephony.SignalStrength;
import android.telephony.TelephonyManager;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Android's Wi-Fi, mobile network, carrier and Bluetooth, for iOS's own status bar: one line
 * to the status bar daemon (guest/statusd) whenever they change, over the socket it serves in
 * the root (/private/var/mobile/idroid-status.sock, the host path under the root):
 * "IDST1 wifi wifiBars cell cellBars net bt airplane carrier ssid", tab-separated.
 * Looked at every 2 seconds while iOS runs; nothing is sent while the daemon is not there.
 */
final class NetState {
    private static final String TAG = "iDroid";
    private static Thread thread;

    private NetState() { }

    static synchronized void start(Context c, File root) {
        if (thread != null || !Daily.statusBar(c)) return;
        final Context app = c.getApplicationContext();
        final File socket = new File(root, "private/var/mobile/idroid-status.sock");
        thread = new Thread(() -> loop(app, socket), "NetState");
        thread.setDaemon(true);
        thread.start();
    }

    private static void loop(Context c, File socket) {
        while (true) {
            if (Daily.statusBar(c) && socket.exists()) {
                try (LocalSocket s = new LocalSocket()) {
                    s.connect(new LocalSocketAddress(socket.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
                    OutputStream out = s.getOutputStream();
                    String last = null;
                    while (Daily.statusBar(c)) {
                        String line = line(c);
                        if (!line.equals(last)) {
                            out.write(line.getBytes(StandardCharsets.UTF_8));
                            out.flush();
                            last = line;
                        }
                        Thread.sleep(2000);
                    }
                } catch (IOException e) {
                    // iOS stopped, or the daemon is not up yet: tried again below.
                } catch (InterruptedException e) {
                    return;
                } catch (RuntimeException e) {
                    Log.w(TAG, "status bar from Android", e);
                }
            }
            try {
                Thread.sleep(3000);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** The current state as the daemon's line. */
    static String line(Context c) {
        int wifi = 0, wifiBars = 0, cell = 0, cellBars = 0, bt = 0, airplane = 0;
        String net = "", carrier = "";
        try {
            airplane = android.provider.Settings.Global.getInt(c.getContentResolver(),
                    android.provider.Settings.Global.AIRPLANE_MODE_ON, 0) != 0 ? 1 : 0;
        } catch (RuntimeException ignored) { }
        try {
            ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) wifi = 1;
            }
            if (wifi == 1) {
                WifiManager wm = c.getApplicationContext().getSystemService(WifiManager.class);
                @SuppressWarnings("deprecation") int rssi = wm.getConnectionInfo().getRssi();
                @SuppressWarnings("deprecation") int level = WifiManager.calculateSignalLevel(rssi, 4);
                wifiBars = Math.max(1, Math.min(3, level));
            }
        } catch (RuntimeException ignored) { }
        try {
            TelephonyManager tm = c.getSystemService(TelephonyManager.class);
            if (tm != null && tm.getSimState() == TelephonyManager.SIM_STATE_READY && airplane == 0) {
                cell = 1;
                SignalStrength ss = tm.getSignalStrength();
                if (ss != null) cellBars = Math.max(0, Math.min(4, ss.getLevel()));
                String op = tm.getNetworkOperatorName();
                carrier = op == null ? "" : op.replaceAll("[\\t\\n\\r]", " ").trim();
                if (cellBars > 0 || !carrier.isEmpty()) cell = 2;
                try {
                    net = badge(tm.getDataNetworkType());
                } catch (SecurityException e) {
                    net = "";  // READ_PHONE_STATE not granted: no badge
                }
            }
        } catch (RuntimeException ignored) { }
        try {
            @SuppressWarnings("deprecation") BluetoothAdapter ba = BluetoothAdapter.getDefaultAdapter();
            if (ba != null && ba.isEnabled()) {
                bt = 1;
                try {
                    if (ba.getProfileConnectionState(BluetoothProfile.A2DP) == BluetoothProfile.STATE_CONNECTED
                            || ba.getProfileConnectionState(BluetoothProfile.HEADSET) == BluetoothProfile.STATE_CONNECTED)
                        bt = 2;
                } catch (SecurityException ignored) { }
            }
        } catch (RuntimeException ignored) { }
        if (carrier.length() > 40) carrier = carrier.substring(0, 40);
        return "IDST1\t" + wifi + "\t" + wifiBars + "\t" + cell + "\t" + cellBars + "\t" + net + "\t" + bt
                + "\t" + airplane + "\t" + carrier + "\t\n";
    }

    private static String badge(int type) {
        switch (type) {
            case TelephonyManager.NETWORK_TYPE_NR: return "5g";
            case TelephonyManager.NETWORK_TYPE_LTE: return "lte";
            case TelephonyManager.NETWORK_TYPE_HSPAP:
            case TelephonyManager.NETWORK_TYPE_HSPA:
            case TelephonyManager.NETWORK_TYPE_HSDPA:
            case TelephonyManager.NETWORK_TYPE_HSUPA:
            case TelephonyManager.NETWORK_TYPE_UMTS: return "3g";
            case TelephonyManager.NETWORK_TYPE_EDGE:
            case TelephonyManager.NETWORK_TYPE_GPRS: return "2g";
            default: return "";
        }
    }
}
