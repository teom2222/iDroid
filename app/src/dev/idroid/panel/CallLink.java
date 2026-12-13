// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.telecom.Call;
import android.telecom.CallAudioState;
import android.telecom.TelecomManager;
import android.telecom.VideoProfile;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Android's calls in iOS's own call screen: the app's end of the link to the CallKit provider
 * in iOS (guest/calls/idroid-calls.m), a stream socket the app listens on at
 * /private/var/idroid/calls.sock inside the root, which the daemon reaches by that path.
 * One line a message, its fields split by tabs.
 *
 * To iOS: "incoming id number name", "outgoing id number", "state id active|held|ended",
 * "route speaker|other". From iOS: "hello 1", "shown id", "failed id", "answer id", "end id",
 * "mute id 0|1", "hold id 0|1", "dtmf id digits", "start number", "speaker 0|1", "reset".
 *
 * Android's call screen (CallActivity) stays the way in: it opens for a call iOS has not said
 * it shows within a moment, for one iOS could not show, and for every call while the setting
 * is off or the daemon is not there.
 */
final class CallLink {
    private static final String TAG = "iDroid";
    /** How long a new call waits for iOS's "shown" before Android's own screen opens. */
    static final long SHOWN_WAIT_MS = 1500;

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final ExecutorService writer = Executors.newSingleThreadExecutor();
    private static final Map<Call, Integer> ids = new IdentityHashMap<>();
    private static final Set<Integer> shown = new HashSet<>();
    private static Context app;
    private static Thread thread;
    private static volatile OutputStream out;
    private static int nextId = 1;

    private CallLink() { }

    /** Listens while iOS runs and the setting is on. Main thread. */
    static synchronized void start(Context c, File root) {
        if (thread != null || !Daily.iosCalls(c)) return;
        app = c.getApplicationContext();
        File socket = new File(root, "private/var/idroid/calls.sock");
        thread = new Thread(() -> serve(socket), "CallLink");
        thread.setDaemon(true);
        thread.start();
    }

    /** Whether iOS's call screen shows the call. Main thread. */
    static boolean shown(Call call) {
        Integer id = ids.get(call);
        return id != null && shown.contains(id);
    }

    /** Whether the daemon in iOS is connected, so a new call may wait for it. */
    static boolean connected() {
        return out != null;
    }

    private static void serve(File socket) {
        socket.getParentFile().mkdirs();
        socket.delete();
        LocalSocket bound = new LocalSocket();
        LocalServerSocket server;
        try {
            bound.bind(new LocalSocketAddress(socket.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            socket.setReadable(true, false);
            socket.setWritable(true, false);
            server = new LocalServerSocket(bound.getFileDescriptor());
        } catch (IOException e) {
            Log.w(TAG, "calls' link: cannot listen at " + socket, e);
            return;
        }
        while (true) {
            try (LocalSocket s = server.accept()) {
                out = s.getOutputStream();
                read(s.getInputStream());
            } catch (IOException e) {
                Log.i(TAG, "calls' link closed: " + e.getMessage());
            }
            out = null;
            main.post(CallLink::lost);
        }
    }

    private static void read(InputStream in) throws IOException {
        byte[] buf = new byte[4096];
        StringBuilder line = new StringBuilder();
        for (int n; (n = in.read(buf)) > 0; ) {
            String chunk = new String(buf, 0, n, StandardCharsets.UTF_8);
            for (int i = 0; i < chunk.length(); i++) {
                char ch = chunk.charAt(i);
                if (ch != '\n') {
                    if (line.length() < 1024) line.append(ch);
                    continue;
                }
                String l = line.toString();
                line.setLength(0);
                main.post(() -> handle(l));
            }
        }
    }

    // ---- to iOS ----

    private static void send(String line) {
        OutputStream o = out;
        if (o == null) return;
        writer.execute(() -> {
            try {
                o.write(line.getBytes(StandardCharsets.UTF_8));
                o.flush();
            } catch (IOException e) {
                Log.i(TAG, "calls' link: " + e.getMessage());
            }
        });
    }

    private static String clean(String s) {
        return s == null ? "" : s.replace('\t', ' ').replace('\n', ' ');
    }

    private static int id(Call call) {
        Integer id = ids.get(call);
        if (id == null) {
            id = nextId++;
            ids.put(call, id);
        }
        return id;
    }

    /** A call Telecom gave CallService. Main thread. */
    @SuppressWarnings("deprecation")
    static void added(Call call) {
        if (!connected()) return;
        int id = id(call);
        String number = clean(CallService.number(call));
        if (call.getState() == Call.STATE_RINGING) {
            String name = call.getDetails().getCallerDisplayName();
            if (name == null || name.isEmpty()) name = Calls.nameFor(app, CallService.number(call));
            send("incoming\t" + id + "\t" + number + "\t" + clean(name) + "\n");
        } else {
            send("outgoing\t" + id + "\t" + number + "\n");
        }
        changed(call);
    }

    /** A call's state changed (or it was added). Main thread. */
    @SuppressWarnings("deprecation")
    static void changed(Call call) {
        Integer id = ids.get(call);
        if (id == null) return;
        int s = call.getState();
        if (s == Call.STATE_ACTIVE) send("state\t" + id + "\tactive\n");
        else if (s == Call.STATE_HOLDING) send("state\t" + id + "\theld\n");
        else if (s == Call.STATE_DISCONNECTED) removed(call);
    }

    /** Telecom took the call away. Main thread. */
    static void removed(Call call) {
        Integer id = ids.remove(call);
        if (id == null) return;
        shown.remove(id);
        send("state\t" + id + "\tended\n");
    }

    /** Android's audio route, for iOS's speaker button. */
    static void route(CallAudioState state) {
        if (state == null || ids.isEmpty()) return;
        send("route\t" + (state.getRoute() == CallAudioState.ROUTE_SPEAKER ? "speaker" : "other") + "\n");
    }

    // ---- from iOS ----

    private static Call call(String id) {
        for (Map.Entry<Call, Integer> e : ids.entrySet())
            if (String.valueOf(e.getValue()).equals(id)) return e.getKey();
        return null;
    }

    @SuppressWarnings("deprecation")
    private static void handle(String line) {
        String[] f = line.split("\t", -1);
        String what = f[0], a = f.length > 1 ? f[1] : "", b = f.length > 2 ? f[2] : "";
        CallService svc = CallService.instance;
        Call c = call(a);
        switch (what) {
            case "hello":
                for (Call call : CallService.calls) if (!ids.containsKey(call)) added(call);
                break;
            case "shown":
                if (c != null) shown.add(ids.get(c));
                break;
            case "failed":
                if (c != null) {
                    shown.remove(ids.get(c));
                    CallService.showScreenFor(c);
                }
                break;
            case "answer":
                if (c != null) {
                    if (svc != null) svc.stopRinging();
                    c.answer(VideoProfile.STATE_AUDIO_ONLY);
                }
                break;
            case "end":
                if (c != null) {
                    if (svc != null) svc.stopRinging();
                    if (c.getState() == Call.STATE_RINGING) c.reject(false, null);
                    else c.disconnect();
                }
                break;
            case "mute":
                if (svc != null) svc.setMuted("1".equals(b));
                break;
            case "hold":
                if (c != null) {
                    if ("1".equals(b)) c.hold();
                    else c.unhold();
                }
                break;
            case "dtmf":
                if (c != null)
                    for (char d : b.toCharArray()) {
                        c.playDtmfTone(d);
                        c.stopDtmfTone();
                    }
                break;
            case "speaker":
                if (svc != null)
                    svc.setAudioRoute("1".equals(a) ? CallAudioState.ROUTE_SPEAKER : CallAudioState.ROUTE_WIRED_OR_EARPIECE);
                break;
            case "start":
                place(a);
                break;
            case "reset":
                shown.clear();
                for (Call call : CallService.calls) CallService.showScreenFor(call);
                break;
            default:
                break;
        }
    }

    /** A call iOS started (its Recents, Contacts, the hidden app): Android's telephony places it. */
    private static void place(String number) {
        if (number.isEmpty() || app == null) return;
        try {
            app.getSystemService(TelecomManager.class).placeCall(Uri.fromParts("tel", number, null), new Bundle());
        } catch (SecurityException e) {
            Log.w(TAG, "calls' link: no permission to call", e);
        }
    }

    /** The daemon went away: Android's screen shows what iOS showed. Main thread. */
    private static void lost() {
        boolean any = !shown.isEmpty();
        shown.clear();
        ids.clear();
        if (any) for (Call call : CallService.calls) CallService.showScreenFor(call);
    }
}
