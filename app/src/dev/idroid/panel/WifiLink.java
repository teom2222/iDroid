// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.net.TransportInfo;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSuggestion;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import java.io.File;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The client end of ikernel's Wi-Fi link (kernel/hostlink.h): mirrors Android's live
 * Wi-Fi state, link properties, and signal metrics into iOS's en0 bridge (kernel/wifi.h).
 */
final class WifiLink {
    private static final String TAG = "DailyWifi";
    private static final int MAGIC = 0x46574449;       // 'IDWF': the current network
    private static final int MAGIC_SCAN = 0x53574449;  // 'IDWS': the networks around
    private static final int ASK_SCAN = 0x51574449;    // 'IDWQ': iOS asks for a scan
    private static final int ASK_JOIN = 0x4a574449;    // 'IDWJ': iOS joins a network
    private static final int MAX_SCAN = 24;            // wifi::kMaxScan
    private static final int SCAN_ENTRY = 52;          // sizeof(wifi::ScanEntry)
    private static final int JOIN_SIZE = 112;          // sizeof(wifi::JoinRequest)
    private static final byte[] FALLBACK_SSID = "Android Wi-Fi".getBytes(StandardCharsets.UTF_8);
    private static final byte[] FALLBACK_BSSID = {0x02, (byte) 0xd2, 0x7a, 0x00, 0x00, 0x02};

    private static WifiLink instance;

    private final Context app;
    private final Object lock = new Object();
    private byte[] last;
    private boolean fresh;
    private byte[] lastScan;
    private boolean scanFresh;
    /** Security of each network name of the last scan, as the kernel's ScanEntry has it. */
    private final Map<String, Integer> securityOf = new HashMap<>();
    private LocalSocket socket;
    private boolean started;

    private volatile Network activeWifiNetwork;
    private volatile NetworkCapabilities activeCaps;
    private volatile LinkProperties activeProps;

    private WifiLink(Context c) {
        app = c;
    }

    static File socketPath(Context c) {
        return new File(Kernel.home(c), "wifi.sock");
    }

    /** Location access changed: the network names and the scan are readable now. */
    static synchronized void locationChanged() {
        if (instance == null) return;
        instance.publish();
        instance.publishScan();
        instance.scan();
    }

    static synchronized void start(Context c) {
        if (instance == null) instance = new WifiLink(c.getApplicationContext());
        instance.begin();
    }

    private void begin() {
        if (started) return;
        started = true;

        ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
        if (cm != null) {
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build();
            ConnectivityManager.NetworkCallback cb;
            if (Build.VERSION.SDK_INT >= 31) {
                cb = new ConnectivityManager.NetworkCallback(
                        ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
                    @Override
                    public void onAvailable(Network network) {
                        activeWifiNetwork = network;
                        activeCaps = cm.getNetworkCapabilities(network);
                        activeProps = cm.getLinkProperties(network);
                        publish();
                    }

                    @Override
                    public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                        activeWifiNetwork = network;
                        activeCaps = caps;
                        publish();
                    }

                    @Override
                    public void onLinkPropertiesChanged(Network network, LinkProperties props) {
                        activeWifiNetwork = network;
                        activeProps = props;
                        publish();
                    }

                    @Override
                    public void onLost(Network network) {
                        if (network.equals(activeWifiNetwork)) {
                            activeWifiNetwork = null;
                            activeCaps = null;
                            activeProps = null;
                            publish();
                        }
                    }
                };
            } else {
                cb = new ConnectivityManager.NetworkCallback() {
                    @Override
                    public void onAvailable(Network network) {
                        activeWifiNetwork = network;
                        activeCaps = cm.getNetworkCapabilities(network);
                        activeProps = cm.getLinkProperties(network);
                        publish();
                    }

                    @Override
                    public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                        activeWifiNetwork = network;
                        activeCaps = caps;
                        publish();
                    }

                    @Override
                    public void onLinkPropertiesChanged(Network network, LinkProperties props) {
                        activeWifiNetwork = network;
                        activeProps = props;
                        publish();
                    }

                    @Override
                    public void onLost(Network network) {
                        if (network.equals(activeWifiNetwork)) {
                            activeWifiNetwork = null;
                            activeCaps = null;
                            activeProps = null;
                            publish();
                        }
                    }
                };
            }
            try {
                cm.registerNetworkCallback(req, cb);
            } catch (SecurityException ignored) {
            }

            // Seed initial snapshot from the current active network if it is Wi-Fi.
            try {
                Network cur = cm.getActiveNetwork();
                if (cur != null) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(cur);
                    if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                        activeWifiNetwork = cur;
                        activeCaps = caps;
                        activeProps = cm.getLinkProperties(cur);
                    }
                }
            } catch (SecurityException ignored) {
            }
        }

        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                publish();
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
        filter.addAction(WifiManager.RSSI_CHANGED_ACTION);
        filter.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
        if (Build.VERSION.SDK_INT >= 33)
            app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else
            app.registerReceiver(receiver, filter);

        // The networks around, for iOS's Wi-Fi list: Android's scans, whoever asked for them.
        BroadcastReceiver scans = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                publishScan();
            }
        };
        IntentFilter scanFilter = new IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION);
        if (Build.VERSION.SDK_INT >= 33)
            app.registerReceiver(scans, scanFilter, Context.RECEIVER_EXPORTED);
        else
            app.registerReceiver(scans, scanFilter);

        publish();
        publishScan();
        scan();
        new Thread(this::run, "wifi-link").start();
    }

    @SuppressWarnings("deprecation")
    private WifiInfo currentWifiInfo(NetworkCapabilities caps) {
        if (Build.VERSION.SDK_INT >= 29 && caps != null) {
            TransportInfo ti = caps.getTransportInfo();
            if (ti instanceof WifiInfo) return (WifiInfo) ti;
        }
        WifiManager wm = app.getSystemService(WifiManager.class);
        if (wm != null) {
            try {
                return wm.getConnectionInfo();
            } catch (SecurityException ignored) {
            }
        }
        return null;
    }

    private void publish() {
        WifiManager wm = app.getSystemService(WifiManager.class);
        boolean powered = false;
        if (wm != null) {
            try {
                powered = wm.isWifiEnabled();
            } catch (SecurityException ignored) {
            }
        }
        NetworkCapabilities caps = activeCaps;
        LinkProperties props = activeProps;
        boolean associated = activeWifiNetwork != null && caps != null &&
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        if (associated) powered = true;

        int rssi = -52;
        int freq = 5180;
        int speed = 866;
        byte[] ssidBytes = FALLBACK_SSID;
        byte[] bssidBytes = FALLBACK_BSSID;

        WifiInfo info = currentWifiInfo(caps);
        if (info != null) {
            int r = info.getRssi();
            if (r > -120 && r < 0) rssi = r;
            int f = info.getFrequency();
            if (f >= 2400 && f <= 7200) freq = f;
            int s = Build.VERSION.SDK_INT >= 29 ? info.getTxLinkSpeedMbps() : info.getLinkSpeed();
            if (s <= 0) s = info.getLinkSpeed();
            if (s > 0) speed = s;
            String rawSsid = info.getSSID();
            if (rawSsid != null && !rawSsid.isEmpty() && !"<unknown ssid>".equals(rawSsid)) {
                if (rawSsid.length() >= 2 && rawSsid.startsWith("\"") && rawSsid.endsWith("\"")) {
                    rawSsid = rawSsid.substring(1, rawSsid.length() - 1);
                }
                if (!rawSsid.isEmpty()) {
                    byte[] utf8 = rawSsid.getBytes(StandardCharsets.UTF_8);
                    if (utf8.length <= 32) ssidBytes = utf8;
                }
            }
            byte[] parsedBssid = parseMac(info.getBSSID());
            if (parsedBssid != null) bssidBytes = parsedBssid;
        }

        byte[] ip4 = new byte[4];
        byte[] mask4 = new byte[4];
        byte[] gw4 = new byte[4];
        if (associated && props != null) {
            for (LinkAddress la : props.getLinkAddresses()) {
                InetAddress addr = la.getAddress();
                if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                    ip4 = addr.getAddress();
                    int prefix = Math.max(0, Math.min(32, la.getPrefixLength()));
                    int m = prefix == 0 ? 0 : (int) (0xffffffffL << (32 - prefix));
                    mask4[0] = (byte) ((m >>> 24) & 0xff);
                    mask4[1] = (byte) ((m >>> 16) & 0xff);
                    mask4[2] = (byte) ((m >>> 8) & 0xff);
                    mask4[3] = (byte) (m & 0xff);
                    break;
                }
            }
            for (RouteInfo ri : props.getRoutes()) {
                InetAddress gw = ri.getGateway();
                if (ri.isDefaultRoute() && gw instanceof Inet4Address) {
                    gw4 = gw.getAddress();
                    break;
                }
            }
        }

        // 88-byte little-endian record: u32 'IDWF' + wifi::Report (84 bytes).
        ByteBuffer b = ByteBuffer.allocate(88).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(MAGIC);
        b.putInt(powered ? 1 : 0);
        b.putInt(associated ? 1 : 0);
        b.putInt(rssi);
        b.putInt(freq);
        b.putInt(speed);
        b.put(ip4);    // network byte order
        b.put(mask4);  // network byte order
        b.put(gw4);    // network byte order
        int slen = associated ? Math.min(ssidBytes.length, 32) : 0;
        b.putInt(slen);
        byte[] ssidField = new byte[32];
        if (slen > 0) System.arraycopy(ssidBytes, 0, ssidField, 0, slen);
        b.put(ssidField);
        b.put(bssidBytes, 0, 6);
        b.put(new byte[10]);  // reserved

        synchronized (lock) {
            last = b.array();
            fresh = true;
            lock.notifyAll();
        }
    }

    /** Asks Android for a scan (it may refuse: four scans in two minutes at most). */
    @SuppressWarnings("deprecation")
    private void scan() {
        WifiManager wm = app.getSystemService(WifiManager.class);
        if (wm == null) return;
        try {
            wm.startScan();
        } catch (SecurityException ignored) {
        }
    }

    /** 0 open, 1 WEP, 2 WPA/WPA2 personal, 3 WPA3 personal, 4 enterprise, 5 WPA2/WPA3. */
    private static int security(String caps) {
        if (caps == null) return 0;
        boolean sae = caps.contains("SAE");
        boolean psk = caps.contains("PSK");
        if (caps.contains("EAP")) return 4;
        if (sae && psk) return 5;
        if (sae) return 3;
        if (psk || caps.contains("WPA")) return 2;
        if (caps.contains("WEP")) return 1;
        return 0;
    }

    @SuppressWarnings("deprecation")
    private void publishScan() {
        WifiManager wm = app.getSystemService(WifiManager.class);
        if (wm == null) return;
        List<ScanResult> results;
        try {
            results = wm.getScanResults();
        } catch (SecurityException e) {
            return;  // no location access: iOS lists the joined network alone
        }
        if (results == null) return;
        // One entry per name, the strongest (the kernel sorts and checks again).
        Map<String, ScanResult> best = new HashMap<>();
        for (ScanResult r : results) {
            if (r.SSID == null || r.SSID.isEmpty()) continue;
            byte[] utf8 = r.SSID.getBytes(StandardCharsets.UTF_8);
            if (utf8.length > 32) continue;
            ScanResult had = best.get(r.SSID);
            if (had == null || r.level > had.level) best.put(r.SSID, r);
        }
        List<ScanResult> list = new ArrayList<>(best.values());
        list.sort((a, b) -> Integer.compare(b.level, a.level));
        int n = Math.min(list.size(), MAX_SCAN);
        ByteBuffer b = ByteBuffer.allocate(8 + MAX_SCAN * SCAN_ENTRY).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(MAGIC_SCAN);
        b.putInt(n);
        Map<String, Integer> sec = new HashMap<>();
        for (int i = 0; i < MAX_SCAN; i++) {
            if (i >= n) {
                b.put(new byte[SCAN_ENTRY]);
                continue;
            }
            ScanResult r = list.get(i);
            byte[] ssid = r.SSID.getBytes(StandardCharsets.UTF_8);
            int s = security(r.capabilities);
            sec.put(r.SSID, s);
            b.put((byte) ssid.length);
            b.put((byte) s);
            b.putShort((short) 0);
            b.putInt(r.level);
            b.putInt(r.frequency);
            byte[] mac = parseMac(r.BSSID);
            b.put(mac != null ? mac : new byte[6]);
            b.put(new byte[2]);
            byte[] field = new byte[32];
            System.arraycopy(ssid, 0, field, 0, ssid.length);
            b.put(field);
        }
        synchronized (lock) {
            securityOf.clear();
            securityOf.putAll(sec);
            lastScan = b.array();
            scanFresh = true;
            lock.notifyAll();
        }
    }

    /**
     * iOS chose a network in its Wi-Fi settings. Android lets an app join a network for the
     * whole phone only through its own "save this network?" sheet (Android 11 on), so that
     * sheet comes up with the name and password iOS took; Android's Wi-Fi panel otherwise.
     * The password is never logged or kept.
     */
    private void join(byte[] rec) {
        ByteBuffer b = ByteBuffer.wrap(rec).order(ByteOrder.LITTLE_ENDIAN);
        int ssidLen = Math.min(32, Math.max(0, b.getInt()));
        byte[] ssidField = new byte[32];
        b.get(ssidField);
        b.getInt();  // security as iOS saw it
        int keyKind = b.getInt();
        int keyLen = Math.min(64, Math.max(0, b.getInt()));
        byte[] key = new byte[64];
        b.get(key);
        java.util.Arrays.fill(rec, (byte) 0);
        String ssid = new String(ssidField, 0, ssidLen, StandardCharsets.UTF_8);
        String pass = keyKind == 1 ? new String(key, 0, keyLen, StandardCharsets.US_ASCII) : null;
        java.util.Arrays.fill(key, (byte) 0);
        Integer known;
        synchronized (lock) {
            known = securityOf.get(ssid);
        }
        int sec = known != null ? known : (pass != null ? 2 : 0);
        Log.i(TAG, "join from iOS: security " + sec + ", key kind " + keyKind);
        new Handler(Looper.getMainLooper()).post(() -> show(ssid, sec, pass));
    }

    private void show(String ssid, int sec, String pass) {
        Intent intent = null;
        if (Build.VERSION.SDK_INT >= 30 && sec != 1 && sec != 4 && (sec == 0 || pass != null)) {
            try {
                WifiNetworkSuggestion.Builder nb = new WifiNetworkSuggestion.Builder().setSsid(ssid);
                if (sec == 3) nb.setWpa3Passphrase(pass);
                else if (sec != 0) nb.setWpa2Passphrase(pass);
                ArrayList<WifiNetworkSuggestion> list = new ArrayList<>();
                list.add(nb.build());
                intent = new Intent(Settings.ACTION_WIFI_ADD_NETWORKS);
                intent.putParcelableArrayListExtra(Settings.EXTRA_WIFI_NETWORK_LIST, list);
            } catch (IllegalArgumentException e) {
                Log.i(TAG, "join from iOS: Android refused the network's settings");
                intent = null;
            }
        }
        if (intent == null) {
            intent = Build.VERSION.SDK_INT >= 29 ? new Intent(Settings.Panel.ACTION_WIFI)
                                                 : new Intent(Settings.ACTION_WIFI_SETTINGS);
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            app.startActivity(intent);
        } catch (RuntimeException e) {
            Log.i(TAG, "join from iOS: no Wi-Fi screen to show: " + e.getClass().getSimpleName());
        }
    }

    private static byte[] parseMac(String s) {
        if (s == null || "02:00:00:00:00:00".equals(s)) return null;
        String[] parts = s.split(":");
        if (parts.length != 6) return null;
        byte[] out = new byte[6];
        try {
            for (int i = 0; i < 6; i++) out[i] = (byte) Integer.parseInt(parts[i], 16);
        } catch (NumberFormatException e) {
            return null;
        }
        return out;
    }

    private void run() {
        while (true) {
            byte[] report;
            byte[] scanList;
            LocalSocket s;
            synchronized (lock) {
                while (!fresh && !scanFresh) {
                    try {
                        lock.wait();
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                report = fresh ? last : null;
                scanList = scanFresh ? lastScan : null;
                fresh = false;
                scanFresh = false;
                s = socket;
            }
            try {
                if (s == null) {
                    s = connect();
                    // A new connection (the kernel started again): it knows nothing yet.
                    synchronized (lock) {
                        report = last;
                        scanList = lastScan;
                    }
                }
                OutputStream out = s.getOutputStream();
                if (report != null) out.write(report);
                if (scanList != null) out.write(scanList);
                out.flush();
            } catch (IOException e) {
                lost(s);
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException x) {
                    return;
                }
            }
        }
    }

    private LocalSocket connect() throws IOException {
        LocalSocket s = new LocalSocket();
        try {
            s.connect(new LocalSocketAddress(socketPath(app).getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            if (s.getPeerCredentials().getUid() != android.os.Process.myUid())
                throw new IOException("unexpected wifi socket peer");
        } catch (IOException e) {
            s.close();
            throw e;
        }
        synchronized (lock) {
            socket = s;
        }
        new Thread(() -> {
            try {
                DataInputStream in = new DataInputStream(s.getInputStream());
                byte[] tag = new byte[4];
                while (true) {
                    in.readFully(tag);
                    int t = ByteBuffer.wrap(tag).order(ByteOrder.LITTLE_ENDIAN).getInt();
                    if (t == ASK_SCAN) {
                        scan();
                        publishScan();  // what Android has now, until the new scan comes
                    } else if (t == ASK_JOIN) {
                        byte[] rec = new byte[JOIN_SIZE];
                        in.readFully(rec);
                        join(rec);
                    } else {
                        break;
                    }
                }
            } catch (IOException ignored) {
            }
            lost(s);
        }, "wifi-link-watch").start();
        return s;
    }

    private void lost(LocalSocket s) {
        synchronized (lock) {
            if (socket != s) return;
            socket = null;
            fresh = true;
            scanFresh = lastScan != null;
            lock.notifyAll();
        }
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }
}
