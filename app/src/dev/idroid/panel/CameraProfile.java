// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Daily OS's additions to the camera profile that `fwprep camera` prepares (AVCaptureSession.plist
 * of D27), made when "iOS camera at 60 fps" is on (Daily.camera60), with the Daily OS provider
 * (guest/camera, built by scripts/build-camera-linux.sh), which reads its frame rates from here:
 * <ul>
 * <li>video at 1080p and 60 frames a second: a "1080p60" format on every lens whose stream is
 * at least that big, the video presets on it with up to 60 frames a second, and the stream's
 * own rate raised to 60;</li>
 * <li>the ultra-wide lens: the profile's own "Back Super Wide Camera" device (from the copy that
 * fwprep keeps of the firmware's profile), set up as the main rear one is, for which the
 * provider asks the app for the phone's widest zoom (CameraLink).</li>
 * </ul>
 * Nothing here is invented that the firmware's profile does not name: a profile without these
 * entries, or one in a shape this does not expect, is left as fwprep made it.
 */
final class CameraProfile {
    private static final String TAG = "iDroidCamera";
    static final String PATH = "System/Library/PrivateFrameworks/CMCapture.framework/D27/AVCaptureSession.plist";
    static final String BACK = "Back Camera", SUPER_WIDE = "Back Super Wide Camera";

    private CameraProfile() { }

    /** Applies the additions to the profile under `root`; false where it changed nothing. */
    @SuppressWarnings("unchecked")
    static boolean daily(File root, boolean ultraWide) {
        File file = new File(root, PATH);
        try {
            Object top = Bplist.read(Files.readAllBytes(file.toPath()));
            if (!(top instanceof Map)) return false;
            Map<String, Object> profile = (Map<String, Object>) top;
            Object list = profile.get("AVCaptureDevices");
            if (!(list instanceof List)) return false;
            List<Object> devices = (List<Object>) list;
            boolean changed = false;
            Map<String, Object> back = null;
            for (Object entry : devices) {
                if (!(entry instanceof Map)) continue;
                Map<String, Object> device = (Map<String, Object>) entry;
                changed |= sixty(device);
                if (BACK.equals(device.get("uniqueName"))) back = device;
            }
            if (ultraWide && back != null && !named(devices, SUPER_WIDE)) {
                Map<String, Object> wide = superWide(new File(root, PATH + ".idroid-original"), back);
                if (wide != null) {
                    devices.add(wide);
                    changed = true;
                }
            }
            if (!changed) return false;
            write(file, Bplist.write(profile));
            return true;
        } catch (IOException | IllegalArgumentException | ClassCastException e) {
            Log.w(TAG, "Camera profile left as fwprep made it", e);
            return false;
        }
    }

    private static boolean named(List<Object> devices, String name) {
        for (Object entry : devices)
            if (entry instanceof Map && name.equals(((Map<?, ?>) entry).get("uniqueName"))) return true;
        return false;
    }

    /** 1080p at 60 frames a second on one lens, as fwprep shapes its MultiStream. */
    @SuppressWarnings("unchecked")
    private static boolean sixty(Map<String, Object> device) {
        Object m = device.get("MultiStream");
        if (!(m instanceof Map)) return false;
        Map<String, Object> multi = (Map<String, Object>) m;
        Object f = multi.get("FigCaptureStreamFormats"), d = multi.get("AVCaptureDeviceFormats"),
                p = multi.get("AVCaptureSessionPresets");
        if (!(f instanceof Map) || !(d instanceof Map) || !(p instanceof Map) || ((Map<?, ?>) f).size() != 1) return false;
        String stream = ((Map<String, Object>) f).keySet().iterator().next();
        Object s = ((Map<String, Object>) f).get(stream);
        if (!(s instanceof Map)) return false;
        Map<String, Object> streamFormat = (Map<String, Object>) s;
        long w = Bplist.longValue(streamFormat.get("SensorWidth"), 0), h = Bplist.longValue(streamFormat.get("SensorHeight"), 0);
        if (Math.max(w, h) < 1920 || Math.min(w, h) < 1080) return false;
        Map<String, Object> format = new LinkedHashMap<>();
        format.put("Width", Bplist.integer(1920));
        format.put("Height", Bplist.integer(1080));
        format.put("CaptureStreamFormat", stream);
        format.put("MaxFrameRateOverride", Bplist.integer(60));
        ((Map<String, Object>) d).put("1080p60", format);
        streamFormat.put("MaxFrameRate", Bplist.integer(60));
        streamFormat.put("MinFrameRate", Bplist.integer(15));
        for (Map.Entry<String, Object> preset : ((Map<String, Object>) p).entrySet()) {
            if (preset.getKey().equals("Common") || preset.getKey().contains("Photo")) continue;
            Map<String, Object> video = new LinkedHashMap<>();
            video.put("DeviceFormat", "1080p60");
            video.put("MinFrameRate", Bplist.integer(15));
            video.put("MaxFrameRate", Bplist.integer(60));
            preset.setValue(video);
        }
        return true;
    }

    /**
     * The firmware's own ultra-wide device, given the main rear lens's prepared stream: the
     * provider fills it from the same rear camera at its widest zoom.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> superWide(File original, Map<String, Object> back) throws IOException {
        if (!original.isFile()) return null;
        byte[] bytes = Files.readAllBytes(original.toPath());
        Object top;
        try {
            top = Bplist.read(bytes);
        } catch (IllegalArgumentException e) {
            Log.w(TAG, "The firmware's camera profile is not one the app reads: no ultra-wide lens", e);
            return null;
        }
        if (!(top instanceof Map)) return null;
        Object list = ((Map<String, Object>) top).get("AVCaptureDevices");
        if (!(list instanceof List)) return null;
        for (Object entry : (List<Object>) list) {
            if (!(entry instanceof Map) || !SUPER_WIDE.equals(((Map<?, ?>) entry).get("uniqueName"))) continue;
            Map<String, Object> wide = new LinkedHashMap<>((Map<String, Object>) entry);
            wide.put("MultiStream", copy(back.get("MultiStream")));
            for (String key : new String[]{"stillImageNoiseReductionAndFusionScheme", "hasAutoFocus", "smoothAutoFocusSupported"})
                if (back.containsKey(key)) wide.put(key, back.get(key));
            Object lens = back.get("iDroidLensProperties");
            if (lens != null) wide.put("iDroidLensProperties", copy(lens));
            return wide;
        }
        Log.i(TAG, "The firmware's camera profile has no ultra-wide lens");
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Object copy(Object o) {
        if (o instanceof Map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : ((Map<String, Object>) o).entrySet()) out.put(e.getKey(), copy(e.getValue()));
            return out;
        }
        if (o instanceof List) {
            List<Object> out = new ArrayList<>();
            for (Object e : (List<Object>) o) out.add(copy(e));
            return out;
        }
        return o;
    }

    /** As GuestFiles writes iOS's files: beside it, readable by all, then put in its place. */
    private static void write(File file, byte[] data) throws IOException {
        File fresh = new File(file.getPath() + ".new");
        try (FileOutputStream out = new FileOutputStream(fresh)) {
            out.write(data);
        }
        fresh.setReadable(true, false);
        if (!fresh.renameTo(file)) throw new IOException("cannot put " + file + " in place");
    }
}
