// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.CamcorderProfile;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.Gravity;
import android.view.OrientationEventListener;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The 4K 60 video recorder (settings, "4K 60 video", and the iOS notification): the rear
 * camera through Camera2 into MediaRecorder, at the largest size the camera records up to
 * 3840x2160 and 60 frames a second where the camera's exposure ranges, its stream's minimum
 * frame time and an encoder all allow it, in HEVC where an encoder takes the size and rate,
 * else H.264, at a high bit rate (and never under the phone's own profile for that quality,
 * EncoderProfiles). Saved into the gallery, DCIM/Daily OS (MediaStore). The size and the
 * rate can be switched between what the phone supports; what fails to start falls back to
 * 1080p and 30. It takes the camera from iOS's camera link while it runs (CameraLink).
 */
public final class RecorderActivity extends Activity {
    private static final String TAG = "DailyRecorder";
    private static final int REQUEST = 74;
    private static final String DIR = "Daily OS";

    private TextureView preview;
    private TextView sizeChip, rateChip, time, note;
    private RecordButton button;
    private Island island;
    private OrientationEventListener orientation;
    private volatile int deviceDegrees;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private HandlerThread thread;
    private Handler cam;
    private SharedPreferences prefs;

    // The camera thread's.
    private volatile SurfaceTexture texture;
    private Surface previewSurface;
    private String cameraId;
    private CameraCharacteristics info;
    private StreamConfigurationMap map;
    private CameraDevice device;
    private CameraCaptureSession session;
    private MediaRecorder recorder;
    private ParcelFileDescriptor file;
    private Uri item;
    private File plainFile;  // before Android 10: the app's own Movies folder
    private boolean noHevc;

    // What the camera can do (found on the camera thread) and what is chosen.
    private volatile Size big, hd;
    private volatile boolean big60, hd60, useBig, use60, recording;

    // ---- the screen ----

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        prefs = getSharedPreferences("recorder", MODE_PRIVATE);
        useBig = prefs.getBoolean("4k", true);
        use60 = prefs.getBoolean("60", true);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams a = getWindow().getAttributes();
            a.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(a);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            if (getWindow().getInsetsController() != null) {
                getWindow().getInsetsController().setSystemBarsBehavior(
                        android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                getWindow().getInsetsController().hide(WindowInsets.Type.systemBars());
            }
        }
        float dp = getResources().getDisplayMetrics().density;
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        preview = new TextureView(this);
        preview.setSurfaceTextureListener(surfaceListener);
        root.addView(preview);

        LinearLayout chips = new LinearLayout(this);
        chips.setGravity(Gravity.CENTER);
        sizeChip = chip(chips, dp);
        rateChip = chip(chips, dp);
        sizeChip.setOnClickListener(v -> choose(!useBig, use60));
        rateChip.setOnClickListener(v -> choose(useBig, !use60));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
        lp.topMargin = (int) (110 * dp);
        root.addView(chips, lp);

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setGravity(Gravity.CENTER_HORIZONTAL);
        note = text(bottom, 14, 0xFFFFD60A);
        note.setPadding((int) (24 * dp), 0, (int) (24 * dp), (int) (10 * dp));
        time = text(bottom, 17, Color.WHITE);
        time.setText(Island.clock(0));
        time.setPadding(0, 0, 0, (int) (14 * dp));
        button = new RecordButton(this);
        button.setOnClickListener(v -> { if (cam != null) cam.post(recording ? this::stopRecording : this::startRecording); });
        button.setContentDescription(getString(R.string.rec_start));
        bottom.addView(button, new LinearLayout.LayoutParams((int) (80 * dp), (int) (80 * dp)));
        lp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        lp.bottomMargin = (int) (44 * dp);
        root.addView(bottom, lp);

        root.addView(island = new Island(this, false));
        setContentView(root);
        showChoices();

        thread = new HandlerThread("recorder");
        thread.start();
        cam = new Handler(thread.getLooper());
        orientation = new OrientationEventListener(this) {
            @Override
            public void onOrientationChanged(int degrees) {
                if (degrees != ORIENTATION_UNKNOWN) deviceDegrees = (degrees + 45) / 90 * 90 % 360;
            }
        };
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[] {Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO}, REQUEST);
    }

    private TextView chip(LinearLayout parent, float dp) {
        TextView t = new TextView(this);
        t.setTextColor(Color.WHITE);
        t.setTextSize(14);
        t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        t.setPadding((int) (16 * dp), (int) (7 * dp), (int) (16 * dp), (int) (7 * dp));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0x66000000);
        bg.setStroke((int) dp, 0x55FFFFFF);
        bg.setCornerRadius(18 * dp);
        t.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.leftMargin = lp.rightMargin = (int) (6 * dp);
        parent.addView(t, lp);
        return t;
    }

    private TextView text(LinearLayout parent, float sp, int color) {
        TextView t = new TextView(this);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        t.setShadowLayer(4, 0, 1, 0x99000000);
        parent.addView(t);
        return t;
    }

    /** The chips: the size and rate chosen, each one only where there is another to switch to. */
    private void showChoices() {
        Size b = big, h = hd;
        boolean onBig = useBig && b != null;
        sizeChip.setVisibility(b != null && h != null && !b.equals(h) ? View.VISIBLE : View.GONE);
        sizeChip.setText(onBig ? R.string.rec_4k : R.string.rec_hd);
        boolean can60 = onBig ? big60 : hd60;
        rateChip.setVisibility(b != null ? View.VISIBLE : View.GONE);
        rateChip.setText(getString(R.string.rec_fps, can60 && use60 ? 60 : 30));
        rateChip.setAlpha(can60 ? 1 : 0.5f);
        rateChip.setEnabled(can60);
        sizeChip.setEnabled(!recording);
        rateChip.setEnabled(can60 && !recording);
    }

    private void choose(boolean big, boolean sixty) {
        if (recording) return;
        useBig = big;
        use60 = sixty;
        prefs.edit().putBoolean("4k", big).putBoolean("60", sixty).apply();
        showChoices();
        cam.post(() -> startSession(false));
    }

    private void say(int id, Object... args) {
        String s = getString(id, args);
        ui.post(() -> note.setText(s));
    }

    @Override
    protected void onStart() {
        super.onStart();
        orientation.enable();
        island.start();
        cam.post(this::openCamera);
    }

    @Override
    protected void onStop() {
        // Leaving stops the recording, and the video is saved: Android gives the camera to
        // apps on the screen only.
        orientation.disable();
        island.stop();
        cam.post(this::closeCamera);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (thread != null) {
            cam.post(() -> {
                closeCamera();
                SurfaceTexture t = texture;
                if (previewSurface != null) previewSurface.release();
                previewSurface = null;
                if (t != null) t.release();
            });
            thread.quitSafely();
        }
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request != REQUEST) return;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            note.setText(R.string.rec_need_camera);
        else
            cam.post(this::openCamera);
    }

    private final TextureView.SurfaceTextureListener surfaceListener = new TextureView.SurfaceTextureListener() {
        @Override
        public void onSurfaceTextureAvailable(SurfaceTexture s, int w, int h) {
            texture = s;
            cam.post(RecorderActivity.this::openCamera);
        }

        @Override
        public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int h) {
            Size p = shown;
            if (p != null) fit(p);
        }

        @Override
        public boolean onSurfaceTextureDestroyed(SurfaceTexture s) {
            // Released on the camera thread once the camera has stopped drawing into it.
            texture = null;
            cam.post(() -> {
                closeCamera();
                if (previewSurface != null) previewSurface.release();
                previewSurface = null;
                s.release();
            });
            return false;
        }

        @Override
        public void onSurfaceTextureUpdated(SurfaceTexture s) { }
    };

    private volatile Size shown;  // the preview's buffer size

    /**
     * The preview, whole and upright, in the middle of the screen: the camera's landscape
     * buffer comes turned to the portrait screen, stretched over the view, and is scaled back
     * to its own shape here.
     */
    private void fit(Size p) {
        float w = preview.getWidth(), h = preview.getHeight();
        if (w == 0 || h == 0) return;
        float aspect = Math.min(p.getWidth(), p.getHeight()) / (float) Math.max(p.getWidth(), p.getHeight());
        Matrix m = new Matrix();
        if (w / h > aspect) m.setScale(h * aspect / w, 1, w / 2, h / 2);
        else m.setScale(1, w / aspect / h, w / 2, h / 2);
        preview.setTransform(m);
    }

    // ---- the camera (its thread) ----

    private void openCamera() {
        if (device != null || texture == null || isFinishing()
                || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        CameraLink.yieldCamera();  // iOS's camera, if it has the camera now
        CameraManager m = getSystemService(CameraManager.class);
        try {
            if (cameraId == null && !findCamera(m)) {
                say(R.string.rec_no_camera);
                return;
            }
            ui.post(this::showChoices);
            m.openCamera(cameraId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice d) {
                    if (texture == null) { d.close(); return; }
                    device = d;
                    startSession(false);
                }

                @Override
                public void onDisconnected(CameraDevice d) {
                    lost(d);
                }

                @Override
                public void onError(CameraDevice d, int error) {
                    lost(d);
                }
            }, cam);
        } catch (CameraAccessException | SecurityException | IllegalArgumentException e) {
            Log.w(TAG, "cannot open the camera", e);
            say(R.string.rec_failed, String.valueOf(e.getMessage()));
        }
    }

    /** Another app (or iOS) took the camera: what was recorded is kept. */
    private void lost(CameraDevice d) {
        if (device == d) {
            closeCamera();
            say(R.string.rec_camera_lost);
        } else {
            d.close();
        }
    }

    private void closeCamera() {
        stopRecording();
        if (session != null) { session.close(); session = null; }
        if (device != null) { device.close(); device = null; }
    }

    /** The rear camera and what it records: its largest size up to 4K and 1080p, and 60 at each. */
    private boolean findCamera(CameraManager m) throws CameraAccessException {
        for (String id : m.getCameraIdList()) {
            CameraCharacteristics c = m.getCameraCharacteristics(id);
            Integer facing = c.get(CameraCharacteristics.LENS_FACING);
            StreamConfigurationMap s = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK || s == null) continue;
            Size[] sizes = s.getOutputSizes(MediaRecorder.class);
            if (sizes == null || sizes.length == 0) continue;
            Size b = largest(sizes, 3840, 2160), h = largest(sizes, 1920, 1080);
            if (b != null && encoder(b, 30, false) == null) b = h;  // no encoder takes it
            if (h == null) h = b;
            if (b == null) continue;
            cameraId = id;
            info = c;
            map = s;
            big = b;
            hd = h;
            big60 = sixty(b);
            hd60 = sixty(h);
            Log.i(TAG, "camera " + id + ": " + b + (big60 ? "@60" : "@30") + ", " + h + (hd60 ? "@60" : "@30"));
            return true;
        }
        return false;
    }

    /** The largest size within maxW x maxH, a 16:9 one before any other. */
    static Size largest(Size[] sizes, int maxW, int maxH) {
        Size best = null;
        boolean bestWide = false;
        for (Size s : sizes) {
            if (s.getWidth() > maxW || s.getHeight() > maxH) continue;
            boolean wide = s.getWidth() * 9 == s.getHeight() * 16;
            if (best == null || (wide && !bestWide)
                    || (wide == bestWide && (long) s.getWidth() * s.getHeight() > (long) best.getWidth() * best.getHeight())) {
                best = s;
                bestWide = wide;
            }
        }
        return best;
    }

    /**
     * Whether the camera records `s` at 60: an exposure range that reaches 60, a stream that
     * gives a frame each 1/60 s at that size, and an encoder that takes the size at the rate.
     * (Plain 60 is no high-speed video: getHighSpeedVideo* is for 120 and more.)
     */
    private boolean sixty(Size s) {
        if (fpsRange(60) == null) return false;
        long min = map.getOutputMinFrameDuration(MediaRecorder.class, s);
        return min <= 1_000_000_000L / 60 + 100_000 && encoder(s, 60, false) != null;
    }

    /** The camera's exposure range that ends at `fps`, the one that starts highest ([60, 60] first). */
    private Range<Integer> fpsRange(int fps) {
        Range<Integer>[] ranges = info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        Range<Integer> best = null;
        if (ranges != null)
            for (Range<Integer> r : ranges)
                if (r.getUpper() == fps && (best == null || r.getLower() > best.getLower())) best = r;
        return best;
    }

    private static final class Codec {
        final String mime;
        final int maxBitrate;

        Codec(String mime, int maxBitrate) {
            this.mime = mime;
            this.maxBitrate = maxBitrate;
        }
    }

    /** An encoder that takes `s` at `fps`: HEVC where one does (unless `noHevc`), else H.264. */
    static Codec encoder(Size s, int fps, boolean noHevc) {
        MediaCodecInfo[] all = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
        for (String mime : new String[] {MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC}) {
            if (noHevc && mime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC)) continue;
            for (MediaCodecInfo c : all) {
                if (!c.isEncoder()) continue;
                for (String type : c.getSupportedTypes()) {
                    if (!type.equalsIgnoreCase(mime)) continue;
                    MediaCodecInfo.VideoCapabilities v = c.getCapabilitiesForType(type).getVideoCapabilities();
                    if (v != null && v.areSizeAndRateSupported(s.getWidth(), s.getHeight(), fps))
                        return new Codec(mime, v.getBitrateRange().getUpper());
                }
            }
        }
        return null;
    }

    /**
     * A high bit rate: bits a pixel a frame (HEVC 0.14, H.264 0.2: about 70 and 100 Mbit/s at
     * 4K 60), never under the phone's own profile for the quality, scaled to the rate, and
     * never over what the encoder takes.
     */
    private int bitrate(Size s, int fps, Codec codec) {
        double perPixel = codec.mime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC) ? 0.14 : 0.2;
        long rate = (long) ((long) s.getWidth() * s.getHeight() * fps * perPixel);
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                int quality = s.getWidth() >= 3840 ? CamcorderProfile.QUALITY_2160P : CamcorderProfile.QUALITY_1080P;
                android.media.EncoderProfiles p = CamcorderProfile.getAll(cameraId, quality);
                if (p != null)
                    for (android.media.EncoderProfiles.VideoProfile v : p.getVideoProfiles())
                        if (v != null && v.getFrameRate() > 0)
                            rate = Math.max(rate, (long) v.getBitrate() * fps / v.getFrameRate());
            } catch (RuntimeException ignored) { }
        }
        return (int) Math.min(rate, codec.maxBitrate);
    }

    private Size size() {
        return useBig && big != null ? big : hd;
    }

    private int fps() {
        return use60 && (size() == big ? big60 : hd60) ? 60 : 30;
    }

    /** The preview alone, or the preview and the recorder (which is prepared). */
    private void startSession(boolean record) {
        if (device == null || texture == null) return;
        Size size = size();
        int fps = fps();
        Size p = largest(map.getOutputSizes(SurfaceTexture.class), 1920, 1080);
        if (p == null) p = new Size(1920, 1080);
        texture.setDefaultBufferSize(p.getWidth(), p.getHeight());
        if (!p.equals(shown)) {
            shown = p;
            Size fitted = p;
            ui.post(() -> fit(fitted));
        }
        if (previewSurface == null) previewSurface = new Surface(texture);
        List<Surface> targets = record ? Arrays.asList(previewSurface, recorder.getSurface())
                : Collections.singletonList(previewSurface);
        try {
            device.createCaptureSession(targets, new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession s) {
                    if (device == null) { s.close(); return; }
                    session = s;
                    try {
                        CaptureRequest.Builder b = device.createCaptureRequest(
                                record ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW);
                        for (Surface t : targets) b.addTarget(t);
                        Range<Integer> r = fpsRange(fps);
                        if (r != null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, r);
                        int[] af = info.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
                        if (af != null && Arrays.stream(af).anyMatch(m -> m == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO))
                            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
                        s.setRepeatingRequest(b.build(), null, cam);
                        if (record) {
                            recorder.start();
                            recording = true;
                            Island.recordingSince = SystemClock.uptimeMillis();
                            ui.post(started);
                        }
                    } catch (CameraAccessException | RuntimeException e) {
                        Log.w(TAG, "cannot start", e);
                        if (record) failed(e);
                    }
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession s) {
                    if (record) failed(null);
                    else say(R.string.rec_failed, "preview");
                }
            }, cam);
        } catch (CameraAccessException | RuntimeException e) {
            Log.w(TAG, "cannot configure", e);
            if (record) failed(e);
        }
    }

    /**
     * The recording did not start: what was chosen goes one step down (60 to 30, then 4K to
     * 1080p), and the preview comes back.
     */
    private void failed(Exception e) {
        abandon();
        String was = getString(size() == big && big != hd ? R.string.rec_4k : R.string.rec_hd) + " " + fps();
        if (fps() == 60) use60 = false;
        else if (useBig && big != hd) useBig = false;
        String now = getString(size() == big && big != hd ? R.string.rec_4k : R.string.rec_hd) + " " + fps();
        say(was.equals(now) ? R.string.rec_failed : R.string.rec_fallback, was.equals(now) ? String.valueOf(e) : now);
        ui.post(this::showChoices);
        startSession(false);
    }

    private final Runnable started = new Runnable() {
        @Override
        public void run() {
            button.set(true);
            button.setContentDescription(getString(R.string.rec_stop));
            note.setText(checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                    ? null : getString(R.string.rec_no_sound));
            showChoices();
            ui.post(ticker);
        }
    };

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            long since = Island.recordingSince;
            if (!recording || since == 0) return;
            time.setText(Island.clock((SystemClock.uptimeMillis() - since) / 1000));
            ui.postDelayed(this, 500);
        }
    };

    private void startRecording() {
        if (device == null || recorder != null) return;
        Size size = size();
        int fps = fps();
        Codec codec = encoder(size, fps, noHevc);
        if (codec == null) { failed(null); return; }
        boolean sound = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        try {
            openFile();
            recorder = Build.VERSION.SDK_INT >= 31 ? new MediaRecorder(this) : new MediaRecorder();
            if (sound) recorder.setAudioSource(MediaRecorder.AudioSource.CAMCORDER);
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            if (file != null) recorder.setOutputFile(file.getFileDescriptor());
            else recorder.setOutputFile(plainFile.getPath());
            boolean hevc = codec.mime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC);
            recorder.setVideoEncoder(hevc ? MediaRecorder.VideoEncoder.HEVC : MediaRecorder.VideoEncoder.H264);
            recorder.setVideoSize(size.getWidth(), size.getHeight());
            recorder.setVideoFrameRate(fps);
            recorder.setVideoEncodingBitRate(bitrate(size, fps, codec));
            Integer mount = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
            recorder.setOrientationHint(((mount != null ? mount : 90) + deviceDegrees) % 360);
            if (sound) {
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                recorder.setAudioSamplingRate(48_000);
                recorder.setAudioChannels(2);
                recorder.setAudioEncodingBitRate(256_000);
            }
            recorder.prepare();
            Log.i(TAG, "recording " + size + "@" + fps + " " + codec.mime + " " + bitrate(size, fps, codec) + " bit/s");
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "cannot prepare " + codec.mime, e);
            if (codec.mime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC)) {  // H.264 once more
                abandon();
                noHevc = true;
                startRecording();
            } else {
                failed(e);
            }
            return;
        }
        startSession(true);
    }

    /** A new video in the gallery (DCIM/Daily OS), hidden until it is finished. */
    private void openFile() throws IOException {
        String name = "DailyOS_" + new java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.ROOT)
                .format(new java.util.Date()) + ".mp4";
        if (Build.VERSION.SDK_INT < 29) {  // no MediaStore folders: the app's own Movies
            File dir = getExternalFilesDir(Environment.DIRECTORY_MOVIES);
            if (dir == null) throw new IOException("no storage");
            plainFile = new File(dir, name);
            return;
        }
        ContentValues v = new ContentValues();
        v.put(MediaStore.Video.Media.DISPLAY_NAME, name);
        v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        v.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/" + DIR);
        v.put(MediaStore.Video.Media.IS_PENDING, 1);
        ContentResolver r = getContentResolver();
        item = r.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
        if (item == null) throw new IOException("MediaStore refused the video");
        file = r.openFileDescriptor(item, "w");
        if (file == null) throw new IOException("MediaStore gave no file");
    }

    private void stopRecording() {
        if (recorder == null) return;
        boolean ok = recording;
        recording = false;
        Island.recordingSince = 0;
        try { if (session != null) session.stopRepeating(); }
        catch (CameraAccessException | RuntimeException ignored) { }
        try { if (ok) recorder.stop(); }
        catch (RuntimeException e) { ok = false; }  // stopped before a frame was written
        recorder.release();
        recorder = null;
        finishFile(ok);
        ui.post(() -> {
            button.set(false);
            button.setContentDescription(getString(R.string.rec_start));
            time.setText(Island.clock(0));
            showChoices();
        });
        if (device != null) startSession(false);
    }

    /** A recorder that did not start, and its file. */
    private void abandon() {
        recording = false;
        Island.recordingSince = 0;
        if (recorder != null) { recorder.release(); recorder = null; }
        finishFile(false);
    }

    private void finishFile(boolean ok) {
        try { if (file != null) file.close(); }
        catch (IOException ignored) { }
        file = null;
        if (item != null) {
            ContentResolver r = getContentResolver();
            if (ok) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.Video.Media.IS_PENDING, 0);
                r.update(item, v, null, null);
            } else {
                r.delete(item, null, null);
            }
            item = null;
        }
        if (plainFile != null) {
            if (!ok) plainFile.delete();
            String path = plainFile.getPath();
            plainFile = null;
            if (ok) toast(getString(R.string.rec_saved_file, path));
            return;
        }
        if (ok) toast(getString(R.string.rec_saved));
    }

    private void toast(String s) {
        ui.post(() -> Toast.makeText(getApplicationContext(), s, Toast.LENGTH_SHORT).show());
    }

    /** The record button: a white ring round a red dot that becomes a square while recording. */
    private static final class RecordButton extends View {
        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG), dot = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final ValueAnimator anim = ValueAnimator.ofFloat(0, 1);
        private float t;  // 0: a dot, 1: a square

        RecordButton(Context c) {
            super(c);
            float dp = c.getResources().getDisplayMetrics().density;
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(4 * dp);
            ring.setColor(Color.WHITE);
            dot.setColor(0xFFFF3B30);
            anim.setInterpolator(Island.SPRING);
            anim.setDuration(420);
            anim.addUpdateListener(a -> { t = (float) a.getAnimatedValue(); invalidate(); });
        }

        void set(boolean recording) {
            anim.cancel();
            anim.setFloatValues(t, recording ? 1 : 0);
            anim.start();
        }

        @Override
        protected void onDraw(Canvas c) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f, outer = Math.min(cx, cy) - ring.getStrokeWidth();
            c.drawCircle(cx, cy, outer, ring);
            float half = outer * (0.82f - 0.4f * t), corner = half * (1 - 0.7f * t);
            r.set(cx - half, cy - half, cx + half, cy + half);
            c.drawRoundRect(r, corner, corner, dot);
        }
    }
}
