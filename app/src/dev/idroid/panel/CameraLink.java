// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.camera2.*;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.display.DisplayManager;
import android.content.Context;
import android.view.Display;
import android.util.DisplayMetrics;
import android.util.Size;
import android.util.SizeF;
import android.media.Image;
import android.media.ImageReader;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.json.JSONException;

/** Foreground Android endpoint for the guest capture service's camera streams. */
final class CameraLink implements Closeable {
    static final int REQUEST = 71;
    private final Activity activity;
    private final HandlerThread thread = new HandlerThread("camera-frames");
    private final Handler handler;
    private final HandlerThread socketThread = new HandlerThread("camera-socket");
    private final Handler sender;
    private static final class Client {
        final LocalSocket socket;
        final boolean front;
        /**
         * What Daily OS's provider asked for at the start (tag 2, readWant): the lens (0 the
         * main one, 1 the ultra-wide), the frame rate, and its primary output's size; zero
         * where it asked nothing (the iDroid provider, which never does).
         */
        volatile int lens, wantFps, wantWidth, wantHeight;
        Client(LocalSocket socket, boolean front) {
            this.socket = socket;
            this.front = front;
        }
    }

    /** Tag 2's six bytes: lens, frame rate, width and height (little-endian u16s). */
    private static boolean readWant(java.io.InputStream in, Client client) throws IOException {
        byte[] b = new byte[6];
        for (int got = 0; got < 6; ) {
            int n = in.read(b, got, 6 - got);
            if (n < 0) return false;
            got += n;
        }
        client.lens = b[0] & 0xff;
        client.wantFps = Math.min(120, b[1] & 0xff);
        client.wantWidth = (b[2] & 0xff) | (b[3] & 0xff) << 8;
        client.wantHeight = (b[4] & 0xff) | (b[5] & 0xff) << 8;
        return true;
    }

    private final File path;
    private LocalSocket bound;
    private LocalServerSocket listener;
    private volatile Client current;
    private volatile boolean closed;
    private Client activeClient;
    private CameraDevice camera;
    private ImageReader reader;
    private ImageReader stillReader;
    private CameraCaptureSession session;
    private Integer cameraRotation;
    private boolean previewShot;
    private int copyRotation;
    /** The preview's frame rate, steady where the camera allows it (fpsRange). */
    private android.util.Range<Integer> fps;
    /** The zoom Daily OS's provider's ultra-wide stream is filled at (ultraWide), else null. */
    private Float zoom;

    /** The link while it listens, for yieldCamera. */
    private static volatile CameraLink instance;

    /**
     * The camera back from iOS, for the app's own recorder (RecorderActivity): iOS's client is
     * let go as when it goes itself, and iOS opens the camera again when it next asks.
     */
    static void yieldCamera() {
        CameraLink link = instance;
        if (link == null) return;
        Client peer;
        synchronized (link) {
            peer = link.current;
            link.current = null;
        }
        if (peer == null) return;
        disconnect(peer.socket);
        java.util.concurrent.CountDownLatch released = new java.util.concurrent.CountDownLatch(1);
        if (link.handler.post(() -> { try { link.releaseCamera(); } finally { released.countDown(); } })) {
            try { released.await(2, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    CameraLink(Activity activity) throws IOException {
        this.activity = activity;
        path = new File(activity.getFilesDir(), "camera.sock");
        path.delete();
        bound = new LocalSocket(LocalSocket.SOCKET_STREAM);
        bound.bind(new LocalSocketAddress(path.toString(), LocalSocketAddress.Namespace.FILESYSTEM));
        listener = new LocalServerSocket(bound.getFileDescriptor());
        thread.start();
        handler = new Handler(thread.getLooper());
        socketThread.start();
        sender = new Handler(socketThread.getLooper());
        new Thread(this::serve, "camera-link").start();
        instance = this;
    }

    private void serve() {
        while (!closed) {
            try {
                LocalSocket peer = listener.accept();
                if (closed) {
                    try { peer.close(); } catch (IOException ignored) {}
                    break;
                }
                new Thread(() -> handleClient(peer), "camera-peer").start();
            } catch (IOException e) {
                if (!closed) Log.w("iDroidCamera", "Capture listener closed", e);
            }
        }
    }

    private void handleClient(LocalSocket peer) {
        Client client = null;
        try (LocalSocket socket = peer) {
            if (socket.getPeerCredentials().getUid() != android.os.Process.myUid()) return;
            socket.setSoTimeout(5000);
            int mode = socket.getInputStream().read();
            if (mode != 5 && mode != 7) return;
            socket.setSoTimeout(0);
            client = new Client(socket, mode == 7);
            // Daily OS's provider says what it wants before anything else (Daily.camera60):
            // waited for briefly, so that the camera opens with its lens, rate and size.
            boolean pendingStill = false;
            if (Daily.camera60(activity)) {
                socket.setSoTimeout(400);
                try {
                    int first = socket.getInputStream().read();
                    if (first == 2) { if (!readWant(socket.getInputStream(), client)) return; }
                    else if (first == 1) pendingStill = true;
                    else if (first < 0) return;
                } catch (java.net.SocketTimeoutException e) {
                    // The iDroid provider: nothing until a still.
                }
                socket.setSoTimeout(0);
            }
            Client previous;
            synchronized (this) {
                if (closed) return;
                previous = current;
                current = client;
            }
            if (previous != null) disconnect(previous.socket);
            Client active = client;
            activity.runOnUiThread(() -> {
                if (closed || current != active) return;
                if (activity.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
                    handler.post(() -> open(active));
                else activity.requestPermissions(new String[]{Manifest.permission.CAMERA}, REQUEST);
            });
            if (pendingStill) handler.post(() -> captureStill(active));
            for (int b; (b = socket.getInputStream().read()) == 1 || b == 2; ) {
                if (b == 1) handler.post(() -> captureStill(active));
                else {
                    int lens = active.lens, rate = active.wantFps, w = active.wantWidth, h = active.wantHeight;
                    if (!readWant(socket.getInputStream(), active)) break;
                    // A change mid-session (iOS's 0.5x and 1x, another size or rate): the lens
                    // alone is the zoom of the running preview; anything else reopens the camera.
                    if (active.wantFps != rate || active.wantWidth != w || active.wantHeight != h)
                        handler.post(() -> open(active));
                    else if (active.lens != lens) handler.post(() -> applyLens(active));
                }
            }
        } catch (IOException e) {
            if (!closed) Log.w("iDroidCamera", "Capture connection closed", e);
        } finally {
            if (client != null) {
                Client finishing = client;
                boolean wasCurrent;
                synchronized (this) {
                    wasCurrent = (current == finishing);
                    if (wasCurrent) current = null;
                }
                if (wasCurrent) handler.post(() -> releaseCameraIf(finishing));
            }
        }
    }

    void permissionResult(boolean allowed) {
        Client client = current;
        if (client == null) return;
        if (allowed) handler.post(() -> open(client));
        else disconnect(client.socket);
    }

    private void open(Client client) {
        if (closed || current != client) return;
        releaseCamera();
        activeClient = client;
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager == null) { disconnect(client.socket); return; }
        try {
            int facing = client.front ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics info = manager.getCameraCharacteristics(id);
                if (!Integer.valueOf(facing).equals(info.get(CameraCharacteristics.LENS_FACING))) continue;
                Size[] sizes = yuvSizes(info);
                if (sizes == null || stillSize(activity, info, sizes) == null) continue;
                Integer mount = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
                int degrees = mount == null ? 0 : (mount + 270) % 360;
                Integer rotation = scalerRotation(info, degrees);
                int softwareRotation = rotation != null && rotation != CaptureRequest.SCALER_ROTATE_AND_CROP_NONE
                        ? 0 : degrees;
                manager.openCamera(id, new CameraDevice.StateCallback() {
                    @Override public void onOpened(CameraDevice device) {
                        if (current != client || closed) { device.close(); return; }
                        camera = device;
                        cameraRotation = rotation;
                        copyRotation = softwareRotation;
                        fps = fpsRange(info, client.wantFps > 30 ? client.wantFps : 30);
                        startPreview(client, sizes, info);
                    }
                    @Override public void onDisconnected(CameraDevice device) {
                        if (camera == device) releaseCamera();
                        else device.close();
                        disconnect(client.socket);
                    }
                    @Override public void onError(CameraDevice device, int error) {
                        if (camera == device) releaseCamera();
                        else device.close();
                        disconnect(client.socket);
                    }
                }, handler);
                return;
            }
        } catch (CameraAccessException | SecurityException e) {
            Log.w("iDroidCamera", "Cannot open requested camera", e);
        }
        disconnect(client.socket);
    }

    /**
     * The preview's frame-rate range: up to 30 frames a second (more is more than the copy to
     * iOS keeps up with), the one whose lowest rate is the highest, so that [30, 30] wins over
     * [15, 30]. Null where the camera says none.
     */
    static android.util.Range<Integer> fpsRange(CameraCharacteristics info) {
        return fpsRange(info, 30);
    }

    /** As fpsRange, up to `max` frames a second (Daily OS's provider asks for 60). */
    static android.util.Range<Integer> fpsRange(CameraCharacteristics info, int max) {
        android.util.Range<Integer>[] ranges = info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges == null) return null;
        android.util.Range<Integer> best = null;
        for (android.util.Range<Integer> r : ranges) {
            if (r.getUpper() > max) continue;
            if (best == null || r.getUpper() > best.getUpper()
                    || (r.getUpper().equals(best.getUpper()) && r.getLower() > best.getLower()))
                best = r;
        }
        return best;
    }

    /**
     * The widest zoom of the phone's first rear camera where it is below 1 (on a logical camera
     * such as the Xiaomi 13's, the ultra-wide lens), else null. Android 11 and later.
     */
    static Float ultraWide(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null;
        CameraManager manager = context.getSystemService(CameraManager.class);
        if (manager == null) return null;
        try {
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics info = manager.getCameraCharacteristics(id);
                if (!Integer.valueOf(CameraCharacteristics.LENS_FACING_BACK).equals(info.get(CameraCharacteristics.LENS_FACING))) continue;
                android.util.Range<Float> zoom = info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
                return zoom != null && zoom.getLower() < 0.95f ? zoom.getLower() : null;
            }
        } catch (CameraAccessException | SecurityException e) {
            Log.w("iDroidCamera", "Cannot read the rear camera's zoom", e);
        }
        return null;
    }

    /**
     * The preview Daily OS's provider asked for: the size it fills, or the biggest below it of
     * the same shape, that the camera gives at `rate` frames a second; null where none fits.
     */
    static Size wantedSize(CameraCharacteristics info, Size[] sizes, int width, int height, int rate) {
        if (width <= 0 || height <= 0) return null;
        StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        long longest = Math.max(width, height), shortest = Math.min(width, height);
        Size best = null;
        for (Size size : sizes) {
            long l = Math.max(size.getWidth(), size.getHeight()), s = Math.min(size.getWidth(), size.getHeight());
            if (((size.getWidth() | size.getHeight()) & 1) != 0 || l > longest || s > shortest) continue;
            if (Math.abs(l * shortest - s * longest) > longest * shortest / 50) continue;  // within 2% of the shape
            if (map != null && rate > 0) {
                long frame = map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, size);
                if (frame > 0 && frame > 1_000_000_000L / rate + 500_000L) continue;
            }
            if (best == null || l * s > (long) best.getWidth() * best.getHeight()) best = size;
        }
        return best;
    }

    private static Size[] yuvSizes(CameraCharacteristics info) {
        StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        return map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888);
    }

    private static Size previewSize(Context context, Size[] sizes) {
        int w = 0, h = 0;
        DisplayManager dm = context.getSystemService(DisplayManager.class);
        Display display = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
        if (display != null) {
            Display.Mode mode = display.getMode();
            w = mode.getPhysicalWidth();
            h = mode.getPhysicalHeight();
        }
        if (w <= 0 || h <= 0) {
            DisplayMetrics metrics = context.getResources().getDisplayMetrics();
            w = metrics.widthPixels;
            h = metrics.heightPixels;
        }
        if (w <= 0 || h <= 0) {
            w = 1920;
            h = 1080;
        }
        // Camera2 PREVIEW is bounded by the display and 1080p when paired with maximum YUV.
        return selectSize(sizes, Math.min(1920, Math.max(w, h)),
                          Math.min(1080, Math.min(w, h)));
    }

    private static boolean constrainedMemory(Context context) {
        ActivityManager am = context.getSystemService(ActivityManager.class);
        if (am == null) return false;
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(info);
        // 8 GB phones expose ~7.3–7.8 GiB totalMem; 12 GB+ phones expose >10.5 GiB.
        return info.totalMem > 0 && info.totalMem <= 9L * 1024 * 1024 * 1024;
    }

    private static Size stillSize(Context context, CameraCharacteristics info, Size[] sizes) {
        // On 8 GB devices, pairing a 12 MP YUV_420_888 burst stream with preview causes
        // Android's camera HAL (DMA-BUF/ISP rings), ImageReader, and guest pixel-buffer
        // pools to spike hundreds of megabytes and trigger Android LMK seconds after
        // opening Camera. Reuse the preview stream for stills on 8 GB phones, falling
        // back to the smallest valid YUV size if no preview size fits the display.
        if (constrainedMemory(context)) {
            Size preview = previewSize(context, sizes);
            if (preview != null) return preview;
            return selectSmallestSize(sizes, 4096, 3072);
        }
        int[] caps = info.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (caps != null) {
            for (int cap : caps)
                if (cap == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE)
                    return selectSize(sizes, 4096, 3072);
        }
        return previewSize(context, sizes);
    }

    static Size selectSmallestSize(Size[] sizes, int maxLongSide, int maxShortSide) {
        Size best = null;
        long bestArea = Long.MAX_VALUE;
        for (Size size : sizes) {
            int w = size.getWidth(), h = size.getHeight();
            long longSide = Math.max(w, h), shortSide = Math.min(w, h);
            if (((w | h) & 1) != 0 || longSide > maxLongSide || shortSide > maxShortSide) continue;
            long area = (long) w * h;
            if (area < bestArea) {
                best = size;
                bestArea = area;
            }
        }
        return best;
    }

    // Prefer pixels that survive the guest sensor's 4:3 crop within the stream's budget.
    static Size selectSize(Size[] sizes, int maxLongSide, int maxShortSide) {
        Size best = null;
        long bestUsable = 0, bestArea = Long.MAX_VALUE;
        for (Size size : sizes) {
            int w = size.getWidth(), h = size.getHeight();
            long area = (long) w * h;
            long longSide = Math.max(w, h), shortSide = Math.min(w, h);
            if (((w | h) & 1) != 0 || longSide > maxLongSide || shortSide > maxShortSide) continue;
            long usable = Math.min(longSide, shortSide * 4 / 3) * Math.min(shortSide, longSide * 3 / 4);
            if (usable > bestUsable || (usable == bestUsable && area < bestArea)) {
                best = size;
                bestUsable = usable;
                bestArea = area;
            }
        }
        return best;
    }

    static JSONObject capabilities(Context context) throws CameraAccessException, JSONException {
        CameraManager manager = context.getSystemService(CameraManager.class);
        JSONObject lenses = new JSONObject();
        if (manager == null) return lenses;
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics info = manager.getCameraCharacteristics(id);
            Integer facing = info.get(CameraCharacteristics.LENS_FACING);
            if (facing == null || (facing != CameraCharacteristics.LENS_FACING_FRONT &&
                                  facing != CameraCharacteristics.LENS_FACING_BACK)) continue;
            String name = facing == CameraCharacteristics.LENS_FACING_FRONT ? "Front Camera" : "Back Camera";
            if (lenses.has(name)) continue;
            Size[] sizes = yuvSizes(info);
            if (sizes == null) continue;
            Size still = stillSize(context, info, sizes);
            if (still == null) continue;
            JSONObject lens = new JSONObject();
            lens.put("width", still.getWidth()).put("height", still.getHeight());
            float[] focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            float[] apertures = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
            SizeF physical = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            Size pixels = info.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
            if (physical != null && pixels != null && pixels.getWidth() > 0)
                lens.put("PixelSize", 1000.0 * physical.getWidth() / pixels.getWidth());
            if (focal != null && focal.length > 0) lens.put("FocalLength", focal[0]);
            if (apertures != null && apertures.length > 0) lens.put("LensFNumber", apertures[0]);
            Float focus = info.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
            if (focus != null) lens.put("hasAutoFocus", focus > 0);
            lenses.put(name, lens);
        }
        return lenses;
    }

    private static Integer scalerRotation(CameraCharacteristics info, int degrees) {
        if (degrees == 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null;
        int[] modes = info.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES);
        if (modes == null) return null;
        int wanted = degrees == 90 ? CaptureRequest.SCALER_ROTATE_AND_CROP_90
                : degrees == 180 ? CaptureRequest.SCALER_ROTATE_AND_CROP_180 : CaptureRequest.SCALER_ROTATE_AND_CROP_270;
        for (int mode : modes) if (mode == wanted) return mode;
        return CaptureRequest.SCALER_ROTATE_AND_CROP_NONE;
    }

    private CaptureRequest request(int template, Surface target) throws CameraAccessException {
        CaptureRequest.Builder builder = camera.createCaptureRequest(template);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cameraRotation != null)
            builder.set(CaptureRequest.SCALER_ROTATE_AND_CROP, cameraRotation);
        // A steady rate: left to itself the exposure drops the preview to 15 frames a second
        // or less indoors, and iOS's camera stutters (fpsRange).
        if (template == CameraDevice.TEMPLATE_PREVIEW && fps != null)
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps);
        if (zoom != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom);
        builder.addTarget(target);
        return builder.build();
    }

    private void startPreview(Client client, Size[] sizes, CameraCharacteristics info) {
        try {
            OutputStream out = client.socket.getOutputStream();
            Size still = stillSize(activity, info, sizes);
            Size preview = wantedSize(info, sizes, client.wantWidth, client.wantHeight,
                    fps != null ? fps.getUpper() : 30);
            if (preview == null) preview = previewSize(activity, sizes);
            if (preview == null) preview = still;
            zoom = client.lens == 1 ? ultraWide(activity) : null;
            previewShot = false;
            reader = makeReader(client, out, preview, 0);
            if (!still.equals(preview))
                stillReader = makeReader(client, out, still, 1);
            try { configureSession(client); }
            catch (IllegalArgumentException e) { retryPreviewOnly(client); }
        } catch (IOException | CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Log.w("iDroidCamera", "Preview configuration failed", e);
            disconnect(client.socket);
        }
    }

    /** The running preview at the lens its client now asks for (tag 2 again): no reopen. */
    private void applyLens(Client client) {
        if (closed || current != client || activeClient != client || camera == null || session == null) return;
        zoom = client.lens == 1 ? ultraWide(activity) : null;
        try {
            session.setRepeatingRequest(request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface()), null, handler);
            Log.w("iDroidCamera", "Lens " + client.lens + " zoom " + zoom);
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Log.w("iDroidCamera", "Lens change failed, reopening", e);
            open(client);
        }
    }

    private void configureSession(Client client) throws CameraAccessException {
        List<Surface> targets = new ArrayList<>();
        targets.add(reader.getSurface());
        if (stillReader != null) targets.add(stillReader.getSurface());
        CaptureRequest preview = request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface());
        camera.createCaptureSession(targets, new CameraCaptureSession.StateCallback() {
            @Override public void onConfigured(CameraCaptureSession configured) {
                if (current != client || closed) { configured.close(); return; }
                session = configured;
                try {
                    ImageReader still = stillReader != null ? stillReader : reader;
                    boolean swap = copyRotation == 90 || copyRotation == 270;
                    ByteBuffer dimensions = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
                    for (ImageReader src : new ImageReader[]{reader, still})
                        dimensions.putInt(swap ? src.getHeight() : src.getWidth()).putInt(swap ? src.getWidth() : src.getHeight());
                    client.socket.getOutputStream().write(dimensions.array());
                    Log.w("iDroidCamera", "Camera2 " + camera.getId() + " preview " + reader.getWidth() + "x" +
                          reader.getHeight() + " still " + still.getWidth() + "x" + still.getHeight() + " copy rotation " + copyRotation);
                    configured.setRepeatingRequest(preview, null, handler);
                } catch (IOException | CameraAccessException | IllegalStateException e) { disconnect(client.socket); }
            }
            @Override public void onConfigureFailed(CameraCaptureSession failed) {
                if (current != client || closed) return;
                try { retryPreviewOnly(client); }
                catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) { disconnect(client.socket); }
            }
        }, handler);
    }

    private void retryPreviewOnly(Client client) throws CameraAccessException {
        if (stillReader == null) { disconnect(client.socket); return; }
        stillReader.close();
        stillReader = null;
        configureSession(client);
    }

    private ImageReader makeReader(Client client, OutputStream out, Size size, int tag) {
        int width = size.getWidth(), height = size.getHeight(), rotation = copyRotation;
        int payload = 1 + Long.BYTES;
        // Two frames for the preview, one for stills: the next preview frame is copied while
        // the last one is still being written to iOS, instead of after it (one buffer each
        // way halved the rate the guest saw).
        final int count = tag == 0 ? 2 : 1;
        final byte[][] frames = new byte[count][payload + width * height * 3 / 2];
        final ByteBuffer[] headers = new ByteBuffer[count];
        for (int i = 0; i < count; i++) {
            frames[i][0] = (byte) tag;
            headers[i] = ByteBuffer.wrap(frames[i]).order(ByteOrder.LITTLE_ENDIAN);
        }
        final byte[][] scratch = new byte[1][];  // a plane's bytes, read at once (copyPlane)
        ImageReader images = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 3);
        images.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            private final boolean[] busy = new boolean[count];

            private int free() {
                for (int i = 0; i < count; i++) if (!busy[i]) return i;
                return -1;
            }

            @Override public void onImageAvailable(ImageReader source) {
                if (current != client || (source != reader && source != stillReader)) return;
                if (tag == 1 && free() < 0) return;
                final int slot;
                try (Image image = tag == 1 ? source.acquireNextImage() : source.acquireLatestImage()) {
                    // Always drain preview buffers, even while the guest is busy consuming the last frames.
                    slot = free();
                    if (image == null || slot < 0) return;
                    byte[] frame = frames[slot];
                    headers[slot].putLong(1, image.getTimestamp());
                    Image.Plane[] planes = image.getPlanes();
                    copyPlane(planes[0], frame, payload, width, height, 1, scratch, rotation);
                    copyPlane(planes[1], frame, payload + width * height, width / 2, height / 2, 2, scratch, rotation);
                    copyPlane(planes[2], frame, payload + width * height + 1, width / 2, height / 2, 2, scratch, rotation);
                    if (tag == 0) {
                        frame[0] = (byte) (previewShot ? 1 : 0);
                        previewShot = false;
                    }
                }
                busy[slot] = true;
                final byte[] send = frames[slot];
                sender.post(() -> {
                    try { out.write(send); }
                    catch (IOException e) { disconnect(client.socket); }
                    handler.post(() -> {
                        busy[slot] = false;
                        if (tag == 1) onImageAvailable(source);
                    });
                });
            }
        }, handler);
        return images;
    }

    private void captureStill(Client client) {
        if (current != client || session == null) return;
        if (stillReader == null) { previewShot = true; return; }
        try {
            CaptureRequest shot = request(CameraDevice.TEMPLATE_STILL_CAPTURE, stillReader.getSurface());
            session.capture(shot, new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req,
                                                      CaptureFailure failure) {
                    disconnect(client.socket);
                }
            }, handler);
        } catch (CameraAccessException | IllegalStateException e) { disconnect(client.socket); }
    }

    /** The side of the square a rotated plane is copied in: both its rows stay in the cache. */
    private static final int TILE = 32;

    /**
     * One plane of a YUV image into the frame, turned by `rotation` degrees, every `step`th
     * byte (the chroma's go into one interleaved plane). The plane's bytes are read in one
     * go (one copy out of the camera's buffer, not one a row or a pixel), and a turned plane
     * is copied a square at a time: a turn by 90 degrees writes each row's pixels down a
     * column, and pixel by pixel across the whole width that went to memory once a pixel.
     */
    static void copyPlane(Image.Plane plane, byte[] frame, int offset, int width,
                          int height, int step, byte[][] scratch, int rotation) {
        ByteBuffer data = plane.getBuffer();
        int first = data.position(), stride = plane.getPixelStride(), rowStride = plane.getRowStride();
        int length = data.remaining();
        byte[] src = scratch[0];
        if (src == null || src.length < length) src = scratch[0] = new byte[length];
        data.get(src, 0, length);
        data.position(first);
        copyPlane(src, length, rowStride, stride, frame, offset, width, height, step, rotation);
    }

    /** copyPlane's work on the plane's bytes (`length` of `src`); apart for its test. */
    static void copyPlane(byte[] src, int length, int rowStride, int stride, byte[] frame, int offset,
                          int width, int height, int step, int rotation) {
        int rowStep = width * step, columnStep = step;
        switch (rotation) {
            case 90:
                offset += (height - 1) * step;
                rowStep = -step;
                columnStep = height * step;
                break;
            case 180:
                offset += (width * height - 1) * step;
                rowStep = -width * step;
                columnStep = -step;
                break;
            case 270:
                offset += (width - 1) * height * step;
                rowStep = step;
                columnStep = -height * step;
                break;
        }
        if (rotation == 0 || rotation == 180) {
            for (int y = 0; y < height; y++) {
                int row = y * rowStride, to = offset + y * rowStep;
                if (rotation == 0 && step == 1 && stride == 1) {
                    System.arraycopy(src, row, frame, to, width);
                } else {
                    int end = Math.min(width, (length - row + stride - 1) / stride);
                    for (int x = 0; x < end; x++) frame[to + columnStep * x] = src[row + stride * x];
                }
            }
            return;
        }
        for (int y0 = 0; y0 < height; y0 += TILE) {
            int y1 = Math.min(height, y0 + TILE);
            for (int x0 = 0; x0 < width; x0 += TILE) {
                int x1 = Math.min(width, x0 + TILE);
                for (int y = y0; y < y1; y++) {
                    int row = y * rowStride, to = offset + y * rowStep;
                    int end = Math.min(x1, (length - row + stride - 1) / stride);
                    for (int x = x0; x < end; x++) frame[to + columnStep * x] = src[row + stride * x];
                }
            }
        }
    }

    private void releaseCameraIf(Client owner) {
        if (activeClient == owner) releaseCamera();
    }

    private void releaseCamera() {
        activeClient = null;
        if (session != null) { session.close(); session = null; }
        if (camera != null) { camera.close(); camera = null; }
        if (reader != null) { reader.close(); reader = null; }
        if (stillReader != null) { stillReader.close(); stillReader = null; }
    }

    private static void disconnect(LocalSocket peer) {
        try { peer.shutdownInput(); } catch (IOException ignored) {}
        try { peer.shutdownOutput(); } catch (IOException ignored) {}
    }

    @Override public void close() {
        Client peer;
        synchronized (this) {
            closed = true;
            if (instance == this) instance = null;
            peer = current;
            current = null;
        }
        if (peer != null) disconnect(peer.socket);
        try { listener.close(); } catch (IOException ignored) {}
        try { bound.close(); } catch (IOException ignored) {}
        path.delete();
        if (Thread.currentThread() == thread) {
            releaseCamera();
        } else {
            CountDownLatch released = new CountDownLatch(1);
            if (handler.post(() -> {
                try { releaseCamera(); }
                finally { released.countDown(); }
            })) {
                try { released.await(1, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        }
        thread.quitSafely();
        socketThread.quitSafely();
    }
}
