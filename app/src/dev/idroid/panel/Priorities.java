// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * The phone's scheduler told which of iOS's processes the person waits on (Daily, "iOS
 * interface first"). ikernel keeps no thread priorities of iOS's (setpriority and QoS are
 * hints it drops), so on Android every iOS thread weighs the same: a daemon indexing photos
 * takes as much of a core as the thread that draws the screen. Every few seconds this looks at
 * this app's processes (each iOS process is one, named for its program) and sets the nice value
 * of each of their threads: the compositor (backboardd), the Home Screen (SpringBoard) and the
 * GPU's host a little above normal, known background daemons below it. Threads are only ever
 * set once, so iOS's own later changes (there are none here) are not fought.
 */
final class Priorities {
    private static final String TAG = "iDroid";
    private static final long EVERY_MS = 4000;
    /** Above normal, as Android's own display threads run (THREAD_PRIORITY_DISPLAY). */
    private static final int UI = -4;
    /** Below normal: they still run, at about a tenth of a busy core's share when it is contended. */
    private static final int BACKGROUND = 10;
    private static final String[] UI_PROGRAMS = {"backboardd", "SpringBoard", Gpu.HOST};
    // Daemons that work for later (analysis, indexing, learning, downloads of assets), of which
    // nothing on the screen waits for an answer. /proc's comm keeps 15 characters of the name.
    private static final String[] BACKGROUND_PROGRAMS = {
            "mediaanalysisd", "photoanalysisd", "spotlightknowledged", "corespotlightd",
            "knowledgeconstructiond", "duetexpertd", "suggestd", "triald", "mobileassetd",
            "softwareupdated", "biomesyncd", "coreduetd", "intelligenceplatformd", "siriknowledged",
            "routined", "PerfPowerServices", "contextstored", "searchpartyd", "cloudd",
            "photolibraryd", "mediastream.mstreamd", "deleted", "OTACrashCopier", "ReportCrash",
    };
    private static Thread thread;

    private Priorities() { }

    static synchronized void start(Context c) {
        if (thread != null) return;
        final Context app = c.getApplicationContext();
        thread = new Thread(() -> loop(app), "Priorities");
        thread.setDaemon(true);
        thread.start();
    }

    private static void loop(Context c) {
        Map<String, Integer> wanted = new HashMap<>();
        for (String p : UI_PROGRAMS) wanted.put(comm(p), UI);
        for (String p : BACKGROUND_PROGRAMS) wanted.put(comm(p), BACKGROUND);
        Set<Integer> done = new HashSet<>();
        int self = android.os.Process.myPid();
        boolean warned = false;
        while (true) {
            if (Daily.uiFirst(c)) {
                Set<Integer> seen = new HashSet<>();
                File[] procs = new File("/proc").listFiles();
                if (procs != null) for (File p : procs) {
                    int pid = number(p.getName());
                    if (pid <= 0 || pid == self) continue;
                    String name = read(new File(p, "comm"));
                    Integer nice = name == null ? null : wanted.get(name);
                    if (nice == null) continue;
                    File[] tasks = new File(p, "task").listFiles();
                    if (tasks == null) continue;
                    for (File t : tasks) {
                        int tid = number(t.getName());
                        if (tid <= 0) continue;
                        seen.add(tid);
                        if (!done.add(tid)) continue;
                        try {
                            android.os.Process.setThreadPriority(tid, nice);
                        } catch (RuntimeException e) {
                            // Not ours, gone, or a raise Android refuses: that thread stays as it is.
                            if (!warned) Log.i(TAG, "iOS priorities: " + name + " " + tid + ": " + e);
                            warned = true;
                        }
                    }
                }
                done.retainAll(seen);  // threads that ended: their numbers may come again
            }
            try {
                Thread.sleep(EVERY_MS);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private static String comm(String program) {
        return program.length() > 15 ? program.substring(0, 15) : program;
    }

    private static int number(String s) {
        if (s.isEmpty() || s.length() > 9) return -1;
        int n = 0;
        for (int i = 0; i < s.length(); ++i) {
            char ch = s.charAt(i);
            if (ch < '0' || ch > '9') return -1;
            n = n * 10 + (ch - '0');
        }
        return n;
    }

    private static String read(File f) {
        byte[] b = new byte[64];
        try (FileInputStream in = new FileInputStream(f)) {
            int n = in.read(b);
            if (n <= 0) return null;
            return new String(b, 0, n, StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return null;
        }
    }
}
