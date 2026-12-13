// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * The link to Face ID's library in SpringBoard (guest/faceid): over the socket it serves in
 * the root (/private/var/mobile/idroid-faceid.sock), "U" unlocks iOS's lock screen and "L"
 * locks it; it answers "S1" when the lock screen comes up and "S0" when it goes. FaceLock
 * decides when to unlock (Android's BiometricPrompt); this only carries the word.
 * A match that came before SpringBoard could hear it (at boot) is kept for a minute and
 * sent once the lock screen says it is up.
 */
final class FaceIdLink {
    interface Listener {
        /** iOS's lock screen came up (true) or went (false); on the main thread. */
        void iosLocked(boolean locked);
    }

    private static final long PENDING_MS = 60_000;
    private static Thread thread;
    private static volatile OutputStream out;
    private static volatile boolean iosLocked;
    private static volatile long pendingUntil;  // a match waiting for the lock screen (elapsed realtime)
    private static volatile Listener listener;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private FaceIdLink() { }

    static synchronized void start(Context c, File root) {
        if (thread != null || !Daily.iosFaceId(c)) return;
        final File socket = new File(root, "private/var/mobile/idroid-faceid.sock");
        thread = new Thread(() -> loop(socket), "FaceIdLink");
        thread.setDaemon(true);
        thread.start();
    }

    static void listen(Listener l) {
        listener = l;
    }

    static boolean connected() {
        return out != null;
    }

    static boolean iosLocked() {
        return out != null && iosLocked;
    }

    /** The phone's face unlock matched: put iOS's lock screen away, now or when it is up. */
    static void unlock() {
        pendingUntil = SystemClock.elapsedRealtime() + PENDING_MS;
        if (iosLocked) send('U');
    }

    /** The phone's screen went off: iOS locks too. */
    static void lock() {
        pendingUntil = 0;
        send('L');
    }

    private static void send(char what) {
        OutputStream o = out;
        if (o == null) return;
        new Thread(() -> {
            try {
                synchronized (FaceIdLink.class) {
                    o.write(what);
                    o.flush();
                }
            } catch (IOException ignored) {
                // The link is going: the reader below sees it end.
            }
        }, "FaceIdLink-send").start();
    }

    private static void loop(File socket) {
        while (true) {
            if (socket.exists()) {
                try (LocalSocket s = new LocalSocket()) {
                    s.connect(new LocalSocketAddress(socket.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
                    InputStream in = s.getInputStream();
                    out = s.getOutputStream();
                    int prev = -1;
                    for (int b; (b = in.read()) >= 0; ) {
                        if (prev == 'S' && (b == '0' || b == '1')) state(b == '1');
                        prev = b;
                    }
                } catch (IOException e) {
                    // iOS stopped, or SpringBoard is not up yet: tried again below.
                } finally {
                    out = null;
                }
            }
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private static void state(boolean locked) {
        iosLocked = locked;
        if (!locked) pendingUntil = 0;
        else if (SystemClock.elapsedRealtime() < pendingUntil) {
            send('U');
            return;
        }
        MAIN.post(() -> {
            Listener l = listener;
            if (l != null) l.iosLocked(locked);
        });
    }
}
