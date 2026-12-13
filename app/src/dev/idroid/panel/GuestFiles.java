// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * This project's own files for iOS's side that the package carries as assets and puts into
 * the root at every boot, so that they are always of the package's build: the speaker's
 * driver (guest/audio, scripts/build-audio.sh), which scripts/install-audio.sh puts there
 * from a computer, the installer and DNS daemons, and the optional camera provider.
 * The app also installs the managed preference for an 8-bit framebuffer.
 */
final class GuestFiles {
    private static final String TAG = "iDroid";

    private GuestFiles() { }

    static void install(Context c, File root) {
        Device device = Device.current(c);
        if (device == Device.MAC) {
            daemonJobs(c, root);
            timeZone(root, device);
            registry(c, root);
            return;
        }
        if (!device.ios()) {  // the daemons and the driver are built for iOS
            // fwprep's part of an update all the same: its daemon lists and the cache's code
            // patches for a root an older build prepared (iDroid's own jobs it leaves out there).
            daemonJobs(c, root);
            registry(c, root);
            return;
        }
        copy(c, "assets/audio/iDroidAudio.driver/", new File(root, "Library/Audio/Plug-Ins/HAL/iDroidAudio.driver"));
        copy(c, "assets/daemons/", new File(root, "usr/libexec"));
        daemonJobs(c, root);
        statusBar(c, root);
        shallowFramebuffer(root);
        timeZone(root, device);
        registry(c, root);
        camera(c, root);
    }

    private static void camera(Context c, File root) {
        // With "iOS camera at 60 fps" on (Daily.camera60), Daily OS's own provider, built on
        // Linux (scripts/build-camera-linux.sh), and its additions to the profile (CameraProfile).
        boolean daily = Daily.camera60(c);
        File staging = new File(c.getFilesDir(), daily ? "camera-provider-daily" : "camera-provider");
        if (copy(c, daily ? "assets/camera-daily/" : "assets/camera/", staging) == 0) {
            if (!daily) return;
            daily = false;
            staging = new File(c.getFilesDir(), "camera-provider");
            if (copy(c, "assets/camera/", staging) == 0) return;
        }
        try {
            org.json.JSONObject lenses = CameraLink.capabilities(c);
            File inventory = new File(c.getFilesDir(), "camera-capabilities.json");
            android.util.AtomicFile file = new android.util.AtomicFile(inventory);
            FileOutputStream out = file.startWrite();
            try {
                out.write(lenses.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                file.finishWrite(out);
            } catch (IOException e) {
                file.failWrite(out);
                throw e;
            }
            if (lenses.length() == 0) return;
            File fwprep = new File(c.getApplicationInfo().nativeLibraryDir, "libfwprep.so");
            Process p = new ProcessBuilder(fwprep.getPath(), "camera", root.getPath(),
                    new File(staging, "ISP.mediacapture").getPath(), inventory.getPath())
                    .redirectErrorStream(true)
                    .redirectOutput(new File(c.getFilesDir(), "fwprep-camera.log")).start();
            if (!p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                Log.w(TAG, "Camera preparation timed out");
            } else if (p.exitValue() != 0) Log.w(TAG, "Camera preparation failed (files/fwprep-camera.log)");
            else if (daily) CameraProfile.daily(root, CameraLink.ultraWide(c) != null);
        } catch (IOException | android.hardware.camera2.CameraAccessException | org.json.JSONException | SecurityException e) {
            Log.w(TAG, "Cannot prepare camera", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Follow Android's time zone. /var/db/timezone/localtime names the zone, as the firmware's
     * own Settings writes it (a link into /var/db/timezone/zoneinfo, which tzinit points at the
     * system's zone data). `fwprep data` makes a Data volume with UTC there; without this the
     * status bar's clock is the phone's less its offset from UTC. Set at every boot, so that a
     * zone Android changed to while the guest was off holds at the next. A zone the firmware's data
     * does not have leaves the link as it is.
     */
    private static void timeZone(File root, Device device) {
        String zone = java.util.TimeZone.getDefault().getID();
        if (!zone.matches("[A-Za-z0-9_+-]+(/[A-Za-z0-9_+-]+)*")) return;
        if (!new File(root, "usr/share/zoneinfo.default/" + zone).isFile()) {
            Log.w(TAG, "Guest zone data has no " + zone + ": its time zone stays as it is");
            return;
        }
        String target = "/var/db/timezone/zoneinfo/" + zone;
        setTimeZoneLink(new File(root, "private/var/db/timezone/localtime"), target);
        // macOS seeds /etc/localtime as a separate link directly to US/Pacific.
        // The menu bar and date read that link even when the one above is current.
        if (device == Device.MAC) setTimeZoneLink(new File(root, "private/etc/localtime"), target);
    }

    private static void setTimeZoneLink(File link, String target) {
        try {
            if (target.equals(android.system.Os.readlink(link.getPath()))) return;
        } catch (android.system.ErrnoException e) {
            // No link yet, or not a link: made below.
        }
        try {
            File fresh = new File(link.getPath() + ".new");
            fresh.delete();
            link.getParentFile().mkdirs();
            android.system.Os.symlink(target, fresh.getPath());
            android.system.Os.rename(fresh.getPath(), link.getPath());
        } catch (android.system.ErrnoException e) {
            Log.w(TAG, "cannot set guest time zone at " + link, e);
        }
    }

    /**
     * The IOKit registry of this build's fwprep: `fwprep registry -root` makes it again when an
     * older one made it, from the device tree the root keeps, or, in a root installed before
     * it kept one, from the download's or by updating the existing registry in place.
     */
    private static void registry(Context c, File root) {
        File fwprep = new File(c.getApplicationInfo().nativeLibraryDir, "libfwprep.so");
        if (!fwprep.exists()) return;
        File tree = new File(FirmwareDownload.dir(c), Device.current(c).deviceTree());
        java.util.List<String> cmd = new java.util.ArrayList<>(
                Arrays.asList(fwprep.getPath(), "registry", "-root", root.getPath()));
        if (tree.exists()) cmd.add(tree.getPath());
        try {
            Process p = new ProcessBuilder(cmd)
                    .redirectErrorStream(true)
                    .redirectOutput(new File(root.getParentFile(), "fwprep-registry.log"))
                    .start();
            if (!p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) p.destroy();
            else if (p.exitValue() != 0) Log.w(TAG, "fwprep registry failed (files/fwprep-registry.log)");
        } catch (IOException e) {
            Log.w(TAG, "cannot make the registry again", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Core Animation composites into an 8-bit framebuffer: a managed preference of the user,
     * CAEnableDeepFramebuffer false, which `fwprep data` writes into a Data volume it makes, and
     * this into one made before. Without it the firmware's display (extended colour) gets a
     * deep framebuffer, RGB10A8_2P_XR10 with its alpha in a plane of its own, whose pipelines
     * read that plane in place, which a GPU without VK_EXT_attachment_feedback_loop_layout
     * cannot (backboardd aborts), and whose 10-bit words the display shows as 8-bit ones.
     * A file there with the key is left as it is.
     */
    private static void shallowFramebuffer(File root) {
        File f = new File(root, "private/var/Managed Preferences/mobile/.GlobalPreferences.plist");
        String key = "CAEnableDeepFramebuffer";
        try {
            if (f.exists() && new String(readAll(f), java.nio.charset.StandardCharsets.ISO_8859_1).contains(key)) return;
            if (!f.getParentFile().isDirectory() && !f.getParentFile().mkdirs()) throw new IOException("no " + f.getParent());
            String plist = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                    + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
                    + "<plist version=\"1.0\">\n<dict>\n\t<key>" + key + "</key>\n\t<false/>\n</dict>\n</plist>\n";
            File fresh = new File(f.getPath() + ".new");
            try (OutputStream out = new FileOutputStream(fresh)) {
                out.write(plist.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            fresh.setReadable(true, false);
            if (!fresh.renameTo(f)) throw new IOException("cannot put " + f + " in place");
        } catch (IOException e) {
            Log.w(TAG, "cannot set the framebuffer's depth", e);
        }
    }

    /**
     * fwprep owns the job cache, which a firmware install replaces: `fwprep job` decides what
     * a root needs (an older prune version, a missing stamp, iDroid's jobs, the guest daemons
     * present) and changes nothing where it is current, so it runs before every boot.
     */
    private static void daemonJobs(Context c, File root) {
        if (!new File(root, "System/Library/xpc/launchd.plist").exists()
                && !new File(root, "System/Library/xpc/launchd.plist.orig").exists()) return;
        try {
            File fwprep = new File(c.getApplicationInfo().nativeLibraryDir, "libfwprep.so");
            if (!fwprep.exists()) {
                Log.w(TAG, "no fwprep in this build: cannot register guest daemons");
                return;
            }
            Process p = new ProcessBuilder(fwprep.getPath(), "job", "-root", root.getPath())
                    .redirectErrorStream(true)
                    .redirectOutput(new File(root.getParentFile(), "fwprep-job.log"))
                    .start();
            if (!p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) p.destroy();
            else if (p.exitValue() != 0) Log.w(TAG, "fwprep job failed (files/fwprep-job.log)");
        } catch (IOException e) {
            Log.w(TAG, "cannot register guest daemons", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * The package's files under `prefix` into `to`, where they differ; none: nothing.
     * Returns how many files the package has there (0 also when it cannot be read).
     */
    static int copy(Context c, String prefix, File to) {
        int files = 0;
        try (ZipFile apk = new ZipFile(c.getApplicationInfo().sourceDir)) {
            for (Enumeration<? extends ZipEntry> all = apk.entries(); all.hasMoreElements(); ) {
                ZipEntry e = all.nextElement();
                if (e.isDirectory() || !e.getName().startsWith(prefix)) continue;
                files++;
                File f = new File(to, e.getName().substring(prefix.length()));
                if (!f.getCanonicalPath().startsWith(to.getCanonicalPath() + File.separator)) continue;
                f.getParentFile().mkdirs();
                byte[] bytes;
                try (InputStream in = apk.getInputStream(e)) {
                    bytes = readAll(in);
                }
                if (f.exists() && f.length() == bytes.length && Arrays.equals(bytes, readAll(f))) continue;
                // A new file, not the old one written over: a process that has it mapped keeps its own.
                File fresh = new File(f.getPath() + ".new");
                try (OutputStream out = new FileOutputStream(fresh)) {
                    out.write(bytes);
                }
                if (!fresh.renameTo(f)) throw new IOException("cannot put " + f + " in place");
                f.setExecutable(true, false);
            }
        } catch (IOException e) {
            Log.w(TAG, "cannot install " + prefix, e);
            return 0;
        }
        return files;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        for (int n; (n = in.read(buf)) > 0; ) all.write(buf, 0, n);
        return all.toByteArray();
    }

    private static byte[] readAll(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            return readAll(in);
        }
    }

    private static final String STATUSD_JOB = "/System/Library/LaunchDaemons/dev.idroid.statusd.plist",
            CALLS_JOB = "/System/Library/LaunchDaemons/dev.idroid.calls.plist",
            CALLSERVICESD = "com.apple.telephonyutilities.callservicesd";

    /**
     * This project's optional launchd jobs, after fwprep's own: the status bar daemon
     * (guest/statusd) and the calls' bridge (guest/calls) with iOS's own call service
     * (callservicesd, which fwprep turns off and the bridge needs). Each is in the job cache
     * where its binary is and its setting is on, out of it otherwise. Run before every boot,
     * after `fwprep job`, so that it holds over a firmware install that replaces the cache and
     * over fwprep's own lists.
     */
    @SuppressWarnings("unchecked")
    static void statusBar(Context c, File root) {
        File cache = new File(root, "System/Library/xpc/launchd.plist");
        if (!cache.isFile()) return;
        boolean bar = Daily.statusBar(c) && new File(root, "usr/libexec/idroid-statusd").isFile();
        boolean calls = Daily.iosCalls(c) && new File(root, "usr/libexec/idroid-calls").isFile();
        boolean faceId = Daily.iosFaceId(c) && new File(root, FACE_ID_LIB.substring(1)).isFile();
        lockScreen(root, faceId);
        try {
            Object doc = Bplist.read(readAll(cache));
            if (!(doc instanceof java.util.Map)) return;
            java.util.Map<String, Object> top = (java.util.Map<String, Object>) doc;
            Object lds = top.get("LaunchDaemons");
            if (!(lds instanceof java.util.Map)) return;
            java.util.Map<String, Object> jobs = (java.util.Map<String, Object>) lds;
            boolean changed = put(jobs, STATUSD_JOB, bar ? job("dev.idroid.statusd", "/usr/libexec/idroid-statusd") : null);
            changed |= put(jobs, CALLS_JOB, calls ? job("dev.idroid.calls", "/usr/libexec/idroid-calls") : null);
            changed |= callService(top, new File(cache.getPath() + ".orig"), calls);
            changed |= faceIdLibrary(top, faceId);
            if (changed) {
                File fresh = new File(cache.getPath() + ".new");
                try (OutputStream out = new FileOutputStream(fresh)) {
                    out.write(Bplist.write(doc));
                }
                fresh.setReadable(true, false);
                if (!fresh.renameTo(cache)) throw new IOException("cannot put " + cache + " in place");
            }
            if (calls) enableCallService(root);
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "cannot register iDroid's optional daemons", e);
        }
        if (calls) installCallsApp(c, root);
    }

    private static final String FACE_ID_LIB = "/usr/libexec/idroid-faceid.dylib", SPRINGBOARD = "com.apple.SpringBoard";

    /**
     * Face ID's library (guest/faceid) in SpringBoard: DYLD_INSERT_LIBRARIES in the
     * EnvironmentVariables of SpringBoard's job while Face ID on iOS's lock screen is on, and
     * out of them otherwise (the rest of the job as the firmware has it).
     */
    @SuppressWarnings("unchecked")
    private static boolean faceIdLibrary(java.util.Map<String, Object> top, boolean on) {
        boolean changed = false;
        for (Object group : top.values()) {
            if (!(group instanceof java.util.Map)) continue;
            for (Object j : ((java.util.Map<String, Object>) group).values()) {
                if (!(j instanceof java.util.Map) || !SPRINGBOARD.equals(((java.util.Map<?, ?>) j).get("Label"))) continue;
                java.util.Map<String, Object> job = (java.util.Map<String, Object>) j;
                Object e = job.get("EnvironmentVariables");
                java.util.Map<String, Object> env = e instanceof java.util.Map ? (java.util.Map<String, Object>) e : null;
                if (on) {
                    if (env == null) job.put("EnvironmentVariables", env = new java.util.LinkedHashMap<>());
                    if (!FACE_ID_LIB.equals(env.get("DYLD_INSERT_LIBRARIES"))) {
                        env.put("DYLD_INSERT_LIBRARIES", FACE_ID_LIB);
                        changed = true;
                    }
                } else if (env != null && FACE_ID_LIB.equals(env.get("DYLD_INSERT_LIBRARIES"))) {
                    env.remove("DYLD_INSERT_LIBRARIES");
                    if (env.isEmpty()) job.remove("EnvironmentVariables");
                    changed = true;
                }
            }
        }
        return changed;
    }

    /**
     * iOS's lock screen: `fwprep data` turns it off with SpringBoard's SBDontLockEver, a
     * managed preference of the user. With Face ID on iOS's lock screen that file goes, so the
     * lock screen is there; without it, it is written back as fwprep writes it.
     */
    private static void lockScreen(File root, boolean on) {
        File f = new File(root, "private/var/Managed Preferences/mobile/com.apple.springboard.plist");
        try {
            if (on) {
                if (f.exists() && !f.delete()) throw new IOException("cannot remove " + f);
                return;
            }
            if (f.exists() || !f.getParentFile().isDirectory()) return;
            String plist = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                    + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
                    + "<plist version=\"1.0\">\n<dict>\n\t<key>SBDontLockEver</key>\n\t<true/>\n</dict>\n</plist>\n";
            File fresh = new File(f.getPath() + ".new");
            try (OutputStream out = new FileOutputStream(fresh)) {
                out.write(plist.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            fresh.setReadable(true, false);
            if (!fresh.renameTo(f)) throw new IOException("cannot put " + f + " in place");
        } catch (IOException e) {
            Log.w(TAG, "cannot set iOS's lock screen", e);
        }
    }

    /**
     * Daily OS's lighter graphics: Reduce Transparency, set as a managed preference of the
     * user's (read where iOS reads its own Accessibility setting), so glass and blurs are drawn
     * solid. Turned off, the file goes and iOS's own setting is back.
     */
    private static void lightGraphics(File root, boolean on) {
        File f = new File(root, "private/var/Managed Preferences/mobile/com.apple.Accessibility.plist");
        try {
            if (!on) {
                if (f.exists() && !f.delete()) throw new IOException("cannot remove " + f);
                return;
            }
            if (!f.getParentFile().isDirectory()) return;
            String plist = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                    + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
                    + "<plist version=\"1.0\">\n<dict>\n\t<key>EnhancedBackgroundContrastEnabled</key>\n\t<true/>\n</dict>\n</plist>\n";
            File fresh = new File(f.getPath() + ".new");
            try (OutputStream out = new FileOutputStream(fresh)) {
                out.write(plist.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            fresh.setReadable(true, false);
            if (!fresh.renameTo(f)) throw new IOException("cannot put " + f + " in place");
        } catch (IOException e) {
            Log.w(TAG, "cannot set iOS's lighter graphics", e);
        }
    }

    /** A daemon of this project's: run as mobile, again only after a failure (an exit of 0 is final). */
    private static java.util.Map<String, Object> job(String label, String program) {
        java.util.Map<String, Object> job = new java.util.LinkedHashMap<>();
        job.put("Label", label);
        job.put("ProgramArguments", new java.util.ArrayList<Object>(Arrays.asList(program)));
        job.put("UserName", "mobile");
        job.put("RunAtLoad", Boolean.TRUE);
        java.util.Map<String, Object> keep = new java.util.LinkedHashMap<>();
        keep.put("SuccessfulExit", Boolean.FALSE);
        job.put("KeepAlive", keep);
        job.put("ProcessType", "Background");
        return job;
    }

    /** `job` (null: none) at `key`; whether that changed anything. */
    private static boolean put(java.util.Map<String, Object> jobs, String key, Object job) {
        if (job == null) return jobs.remove(key) != null;
        if (job.equals(jobs.get(key))) return false;
        jobs.put(key, job);
        return true;
    }

    /**
     * callservicesd's job, as the firmware's own cache has it (launchd.plist.orig, which
     * fwprep keeps), in the live cache while the calls' bridge is on; out of it otherwise.
     */
    @SuppressWarnings("unchecked")
    private static boolean callService(java.util.Map<String, Object> top, File orig, boolean on) throws IOException {
        boolean changed = false;
        if (!on) {
            for (Object group : top.values())
                if (group instanceof java.util.Map)
                    for (java.util.Iterator<Object> it = ((java.util.Map<String, Object>) group).values().iterator(); it.hasNext(); ) {
                        Object j = it.next();
                        if (j instanceof java.util.Map && CALLSERVICESD.equals(((java.util.Map<?, ?>) j).get("Label"))) {
                            it.remove();
                            changed = true;
                        }
                    }
            return changed;
        }
        if (!orig.isFile()) return false;
        Object o = Bplist.read(readAll(orig));
        if (!(o instanceof java.util.Map)) return false;
        for (java.util.Map.Entry<String, Object> g : ((java.util.Map<String, Object>) o).entrySet()) {
            if (!(g.getValue() instanceof java.util.Map)) continue;
            for (java.util.Map.Entry<String, Object> j : ((java.util.Map<String, Object>) g.getValue()).entrySet()) {
                if (!(j.getValue() instanceof java.util.Map) || !CALLSERVICESD.equals(((java.util.Map<?, ?>) j.getValue()).get("Label"))) continue;
                Object live = top.get(g.getKey());
                if (!(live instanceof java.util.Map)) {
                    live = new java.util.LinkedHashMap<String, Object>();
                    top.put(g.getKey(), live);
                }
                changed |= put((java.util.Map<String, Object>) live, j.getKey(), j.getValue());
            }
        }
        if (!changed && !(top.get("LaunchDaemons") instanceof java.util.Map))
            Log.w(TAG, "the firmware's job cache has no " + CALLSERVICESD);
        return changed;
    }

    /** callservicesd out of launchd's list of disabled jobs (fwprep puts it there at every boot). */
    private static void enableCallService(File root) throws IOException {
        File f = new File(root, "private/var/db/com.apple.xpc.launchd/disabled.plist");
        if (!f.isFile()) return;
        String xml = new String(readAll(f), java.nio.charset.StandardCharsets.UTF_8);
        String out = xml.replaceAll("\\s*<key>" + java.util.regex.Pattern.quote(CALLSERVICESD) + "</key>\\s*<(true|false)/>", "");
        if (out.equals(xml)) return;
        File fresh = new File(f.getPath() + ".new");
        try (OutputStream o = new FileOutputStream(fresh)) {
            o.write(out.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        fresh.setReadable(true, false);
        if (!fresh.renameTo(f)) throw new IOException("cannot put " + f + " in place");
    }

    /**
     * DailyCalls.app (guest/calls/app.m), the hidden app the bridge is signed as and that iOS's
     * Recents and Contacts open to call: through the installer daemon's inbox (Installer), once
     * for each build of the package.
     */
    @SuppressWarnings("deprecation")
    private static void installCallsApp(Context c, File root) {
        long build;
        try {
            build = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionCode;  // API 26: no getLongVersionCode
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            return;
        }
        android.content.SharedPreferences p = c.getSharedPreferences("daily", Context.MODE_PRIVATE);
        if (p.getLong("calls-app-build", -1) == build) return;
        File inbox = new File(root, "private/var/mobile/Media/iDroidInbox");
        File part = new File(inbox, "dailycalls-" + build + ".part");
        if (copy(c, "assets/calls/", new File(part, "Payload")) == 0) return;
        if (!part.renameTo(new File(inbox, "dailycalls-" + build))) {
            Log.w(TAG, "cannot hand DailyCalls.app to the installer");
            return;
        }
        p.edit().putLong("calls-app-build", build).apply();
    }
}
