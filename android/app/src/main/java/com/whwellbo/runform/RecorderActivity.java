package com.whwellbo.runform;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PointF;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.AudioManager;
import android.media.MediaRecorder;
import android.media.ToneGenerator;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Range;
import android.util.Size;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.OrientationEventListener;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.pose.Pose;
import com.google.mlkit.vision.pose.PoseDetection;
import com.google.mlkit.vision.pose.PoseDetector;
import com.google.mlkit.vision.pose.PoseLandmark;
import com.google.mlkit.vision.pose.defaults.PoseDetectorOptions;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Full-screen 120 fps recorder. Uses a Camera2 constrained high-speed session
 * (preview + MediaRecorder), so the file carries real 120 fps timestamps. ML
 * Kit's pose detector runs on ~15 preview frames a second to check framing and
 * count steps; recording stops by itself once enough steps are captured.
 */
public class RecorderActivity extends AppCompatActivity implements TextureView.SurfaceTextureListener {
    static final String EXTRA_TARGET_STEPS = "targetSteps";
    static final String EXTRA_MAX_SECONDS = "maxSeconds";
    static final String EXTRA_PATH = "path";
    static final String EXTRA_FRAMES = "frames";
    static final String EXTRA_DURATION = "durationS";
    static final String EXTRA_STEPS = "steps";
    static final String EXTRA_RUN_START = "runStartS";
    static final String EXTRA_RUN_END = "runEndS";
    static final String EXTRA_AUTO = "autoStopped";
    static final String EXTRA_ERROR = "error";

    private static final int FPS = 120;

    static File recordingsDir(Context c) {
        File d = new File(c.getCacheDir(), "recordings");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    // Config
    private int targetSteps = 24;
    private double maxSeconds = 45;

    // Camera
    private CameraManager manager;
    private String cameraId;
    private Size videoSize;
    private Range<Integer> previewRange;
    private Range<Integer> recordRange;
    private int sensorOrientation = 90;
    private CameraDevice device;
    private CameraConstrainedHighSpeedCaptureSession session;
    private MediaRecorder recorder;
    private File file;
    private HandlerThread camThread;
    private Handler camHandler;
    private final Handler main = new Handler(Looper.getMainLooper());

    // State
    private boolean recording = false;
    private boolean stopping = false;
    private boolean finished = false;
    private long recordStartNs = 0;
    private Surface previewSurface;

    // Orientation and pose
    private OrientationEventListener orientationListener;
    private volatile int deviceRotation = 0;
    /** Rotation (deg) that made the preview image upright for the pose detector; -1 until confirmed. */
    private int confirmedRotation = -1;
    private boolean tryAlternate = false;
    private int misses = 0;
    private PoseDetector detector;
    private boolean detecting = false;
    private StepCounter counter;

    // UI
    private TextureView texture;
    private TextView framingLabel;
    private TextView stepsLabel;
    private TextView hintLabel;
    private ProgressBar progress;
    private Button recordButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        targetSteps = Math.max(6, getIntent().getIntExtra(EXTRA_TARGET_STEPS, 24));
        maxSeconds = Math.max(10, getIntent().getDoubleExtra(EXTRA_MAX_SECONDS, 45));
        counter = new StepCounter(targetSteps);
        buildUi();
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() { cancel(); }
        });

        manager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        String err = pickCamera();
        if (err != null) {
            hintLabel.setText(err);
            recordButton.setEnabled(false);
            recordButton.setAlpha(0.4f);
            main.postDelayed(() -> finishWithError(err), 2500);
            return;
        }

        detector = PoseDetection.getClient(new PoseDetectorOptions.Builder()
            .setDetectorMode(PoseDetectorOptions.STREAM_MODE)
            .build());

        orientationListener = new OrientationEventListener(this) {
            @Override
            public void onOrientationChanged(int o) {
                if (o == ORIENTATION_UNKNOWN || recording) return;
                deviceRotation = ((o + 45) / 90 * 90) % 360;
            }
        };
        if (orientationListener.canDetectOrientation()) orientationListener.enable();

        camThread = new HandlerThread("runform-camera");
        camThread.start();
        camHandler = new Handler(camThread.getLooper());
        texture.setSurfaceTextureListener(this);
    }

    @Override
    protected void onPause() {
        super.onPause();
        // Leaving the screen mid-recording ends it without a result.
        if (!finished) cancel();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        main.removeCallbacksAndMessages(null);
        if (orientationListener != null) orientationListener.disable();
        if (detector != null) detector.close();
        closeCamera();
        if (camThread != null) camThread.quitSafely();
    }

    // ---------------------------------------------------------------- camera

    /** Find a back camera with a 120 fps high-speed mode. Returns an error message or null. */
    private String pickCamera() {
        try {
            int bestScore = -1;
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics ch = manager.getCameraCharacteristics(id);
                Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
                if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) continue;
                int[] caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
                boolean highSpeed = false;
                if (caps != null) for (int c : caps) {
                    if (c == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO) highSpeed = true;
                }
                if (!highSpeed) continue;
                StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                if (map == null) continue;
                for (Size s : map.getHighSpeedVideoSizes()) {
                    Range<Integer> fixed = null, preview = null;
                    for (Range<Integer> r : map.getHighSpeedVideoFpsRangesFor(s)) {
                        if (r.getUpper() == FPS && r.getLower() == FPS) fixed = r;
                        if (r.getUpper() == FPS && r.getLower() < FPS) preview = r;
                    }
                    if (fixed == null) continue;
                    int score;
                    if (s.getWidth() == 1920 && s.getHeight() == 1080) score = 5000;
                    else if (s.getWidth() == 1280 && s.getHeight() == 720) score = 4000;
                    else if (s.getWidth() <= 1920) score = s.getWidth();
                    else score = 100;
                    if (score > bestScore) {
                        bestScore = score;
                        cameraId = id;
                        videoSize = s;
                        recordRange = fixed;
                        previewRange = preview != null ? preview : fixed;
                        Integer so = ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
                        sensorOrientation = so != null ? so : 90;
                    }
                }
            }
        } catch (CameraAccessException e) {
            return "Couldn't open the camera.";
        }
        if (cameraId == null) {
            return "This phone's camera doesn't offer 120 fps recording to apps. Film in the Camera app's slow motion mode and use \"Analyze a video\" instead.";
        }
        return null;
    }

    @Override
    public void onSurfaceTextureAvailable(@NonNull SurfaceTexture st, int w, int h) {
        layoutPreview();
        st.setDefaultBufferSize(videoSize.getWidth(), videoSize.getHeight());
        previewSurface = new Surface(st);
        openCamera();
    }

    @Override public void onSurfaceTextureSizeChanged(@NonNull SurfaceTexture st, int w, int h) { }
    @Override public boolean onSurfaceTextureDestroyed(@NonNull SurfaceTexture st) { return true; }
    @Override public void onSurfaceTextureUpdated(@NonNull SurfaceTexture st) { }

    /** Size the preview to the video's aspect (shown upright in portrait). */
    private void layoutPreview() {
        View root = (View) texture.getParent();
        int vw = root.getWidth(), vh = root.getHeight();
        if (vw == 0 || vh == 0) return;
        // Buffer is landscape (w > h); in portrait it is displayed rotated, so aspect = h : w.
        float aspect = (float) videoSize.getWidth() / videoSize.getHeight();
        int w = vw, h = Math.round(vw * aspect);
        if (h > vh) { h = vh; w = Math.round(vh / aspect); }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h, Gravity.CENTER);
        texture.setLayoutParams(lp);
    }

    @SuppressLint("MissingPermission")
    private void openCamera() {
        try {
            manager.openCamera(cameraId, new CameraDevice.StateCallback() {
                @Override public void onOpened(@NonNull CameraDevice d) {
                    device = d;
                    startPreview();
                    main.post(RecorderActivity.this::scheduleDetection);
                }
                @Override public void onDisconnected(@NonNull CameraDevice d) { d.close(); device = null; }
                @Override public void onError(@NonNull CameraDevice d, int error) {
                    d.close();
                    device = null;
                    main.post(() -> finishWithError("The camera stopped unexpectedly (error " + error + ")."));
                }
            }, camHandler);
        } catch (CameraAccessException | SecurityException e) {
            finishWithError("Couldn't open the camera.");
        }
    }

    @SuppressWarnings("deprecation")
    private void startPreview() {
        if (device == null) return;
        try {
            device.createConstrainedHighSpeedCaptureSession(Collections.singletonList(previewSurface),
                new CameraCaptureSession.StateCallback() {
                    @Override public void onConfigured(@NonNull CameraCaptureSession s) {
                        session = (CameraConstrainedHighSpeedCaptureSession) s;
                        repeat(previewRange, previewSurface);
                    }
                    @Override public void onConfigureFailed(@NonNull CameraCaptureSession s) {
                        main.post(() -> finishWithError("Couldn't start the 120 fps camera."));
                    }
                }, camHandler);
        } catch (CameraAccessException e) {
            main.post(() -> finishWithError("Couldn't start the camera."));
        }
    }

    private void repeat(Range<Integer> fps, Surface... targets) {
        try {
            CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
            for (Surface t : targets) b.addTarget(t);
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps);
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            List<CaptureRequest> burst = session.createHighSpeedRequestList(b.build());
            session.setRepeatingBurst(burst, null, camHandler);
        } catch (CameraAccessException | IllegalArgumentException | IllegalStateException e) {
            main.post(() -> finishWithError("Couldn't run the camera at 120 fps."));
        }
    }

    private void closeCamera() {
        try { if (session != null) session.close(); } catch (Exception ignored) { }
        session = null;
        try { if (device != null) device.close(); } catch (Exception ignored) { }
        device = null;
        if (recorder != null) { recorder.release(); recorder = null; }
    }

    // ---------------------------------------------------------------- recording

    private void startRecording() {
        if (device == null || recording) return;
        recording = true;
        recordButton.setEnabled(false);
        stepsLabel.setText(getString0("0 / %d steps", targetSteps));
        hintLabel.setText("Starting…");
        int rot = confirmedRotation >= 0 ? confirmedRotation : deviceRotation;
        int hint = (sensorOrientation + rot) % 360;
        camHandler.post(() -> {
            try {
                if (session != null) { session.close(); session = null; }
                String stamp = new SimpleDateFormat("yyyy-MM-dd-HH-mm-ss", Locale.US).format(new Date());
                file = new File(recordingsDir(this), "RunForm-" + stamp + ".mp4");
                recorder = Build.VERSION.SDK_INT >= 31 ? new MediaRecorder(this) : new MediaRecorder();
                recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
                recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
                recorder.setOutputFile(file.getAbsolutePath());
                recorder.setVideoEncodingBitRate(30_000_000);
                recorder.setVideoFrameRate(FPS);
                recorder.setCaptureRate(FPS);
                recorder.setVideoSize(videoSize.getWidth(), videoSize.getHeight());
                recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
                recorder.setOrientationHint(hint);
                recorder.prepare();
                Surface recSurface = recorder.getSurface();
                //noinspection deprecation
                device.createConstrainedHighSpeedCaptureSession(Arrays.asList(previewSurface, recSurface),
                    new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(@NonNull CameraCaptureSession s) {
                            session = (CameraConstrainedHighSpeedCaptureSession) s;
                            repeat(recordRange, previewSurface, recSurface);
                            try {
                                recorder.start();
                            } catch (RuntimeException e) {
                                main.post(() -> finishWithError("Couldn't start recording."));
                                return;
                            }
                            recordStartNs = SystemClock.elapsedRealtimeNanos();
                            main.post(() -> {
                                counter = new StepCounter(targetSteps);
                                recordButton.setEnabled(true);
                                setStopLook();
                                hintLabel.setText("Recording at 120 fps. Start running — it stops by itself.");
                                main.postDelayed(maxTimer, (long) (maxSeconds * 1000));
                            });
                        }
                        @Override public void onConfigureFailed(@NonNull CameraCaptureSession s) {
                            main.post(() -> finishWithError("Couldn't start the 120 fps recording."));
                        }
                    }, camHandler);
            } catch (Exception e) {
                main.post(() -> finishWithError("Couldn't set up the recording: " + e.getMessage()));
            }
        });
    }

    private final Runnable maxTimer = () -> stopRecording(true);

    private void stopRecording(boolean auto) {
        if (!recording || stopping || recordStartNs == 0) return;
        stopping = true;
        main.removeCallbacks(maxTimer);
        if (auto) {
            try {
                ToneGenerator tg = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90);
                tg.startTone(ToneGenerator.TONE_PROP_ACK, 250);
                main.postDelayed(tg::release, 600);
            } catch (RuntimeException ignored) { }
            recordButton.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        }
        recordButton.setEnabled(false);
        hintLabel.setText("Saving…");
        final double durationS = (SystemClock.elapsedRealtimeNanos() - recordStartNs) / 1e9;
        final StepCounter c = counter;
        camHandler.post(() -> {
            boolean ok = true;
            try { if (session != null) { session.stopRepeating(); session.abortCaptures(); } } catch (Exception ignored) { }
            try { recorder.stop(); } catch (RuntimeException e) { ok = false; }
            closeCamera();
            final boolean saved = ok;
            main.post(() -> {
                if (!saved) {
                    deleteFile();
                    finishWithError("Nothing was recorded. Try again.");
                    return;
                }
                Intent data = new Intent();
                data.putExtra(EXTRA_PATH, Uri.fromFile(file).toString());
                data.putExtra(EXTRA_FRAMES, (int) Math.round(durationS * FPS));
                data.putExtra(EXTRA_DURATION, durationS);
                data.putExtra(EXTRA_STEPS, c.steps);
                data.putExtra(EXTRA_RUN_START, c.runStartT);
                data.putExtra(EXTRA_RUN_END, c.lastStepT);
                data.putExtra(EXTRA_AUTO, auto);
                finished = true;
                setResult(RESULT_OK, data);
                finish();
            });
        });
    }

    private void cancel() {
        if (finished) return;
        finished = true;
        main.removeCallbacksAndMessages(null);
        if (camHandler != null) {
            camHandler.post(() -> {
                if (recording && recorder != null) {
                    try { recorder.stop(); } catch (RuntimeException ignored) { }
                }
                closeCamera();
                deleteFile();
            });
        }
        setResult(RESULT_CANCELED);
        finish();
    }

    private void deleteFile() {
        //noinspection ResultOfMethodCallIgnored
        if (file != null) file.delete();
    }

    private void finishWithError(String msg) {
        if (finished) return;
        finished = true;
        main.removeCallbacksAndMessages(null);
        if (camHandler != null) camHandler.post(() -> { closeCamera(); deleteFile(); });
        Intent data = new Intent();
        data.putExtra(EXTRA_ERROR, msg);
        setResult(RESULT_CANCELED, data);
        finish();
    }

    // ---------------------------------------------------------------- pose / step counting

    private void scheduleDetection() {
        if (finished) return;
        main.postDelayed(this::detectOnce, 66);
    }

    private void detectOnce() {
        if (finished || stopping) return;
        if (detecting || !texture.isAvailable()) { scheduleDetection(); return; }
        int w = 360;
        int h = Math.max(1, Math.round(w * (float) texture.getHeight() / Math.max(1, texture.getWidth())));
        final Bitmap bmp;
        try {
            bmp = texture.getBitmap(w, h);
        } catch (RuntimeException e) {
            scheduleDetection();
            return;
        }
        if (bmp == null) { scheduleDetection(); return; }
        final int rot;
        if (confirmedRotation >= 0) rot = confirmedRotation;
        else rot = tryAlternate ? (360 - deviceRotation) % 360 : deviceRotation;
        final double t = recording && recordStartNs != 0 ? (SystemClock.elapsedRealtimeNanos() - recordStartNs) / 1e9 : -1;
        final boolean upright90 = rot == 90 || rot == 270;
        final float iw = upright90 ? h : w, ih = upright90 ? w : h;
        detecting = true;
        detector.process(InputImage.fromBitmap(bmp, rot))
            .addOnSuccessListener(pose -> handlePose(pose, iw, ih, t, rot))
            .addOnFailureListener(e -> handlePose(null, iw, ih, t, rot))
            .addOnCompleteListener(task -> {
                detecting = false;
                bmp.recycle();
                scheduleDetection();
            });
    }

    private void handlePose(Pose pose, float iw, float ih, double t, int rot) {
        BodySample s = BodySample.from(pose, iw, ih);
        if (s != null) {
            misses = 0;
            if (s.wholeBody()) confirmedRotation = rot;
        } else if (confirmedRotation < 0 && deviceRotation != 0 && deviceRotation != 180 && ++misses >= 8) {
            // Rotation conventions differ between phones; try the other way round.
            tryAlternate = !tryAlternate;
            misses = 0;
        }
        apply(counter.add(s, t));
    }

    private void apply(StepCounter.Update u) {
        if (finished) return;
        if (u.wholeBody) {
            framingLabel.setText("✓ Whole body in frame");
            framingLabel.setTextColor(Color.rgb(115, 217, 153));
        } else {
            framingLabel.setText(u.detected ? "Get your whole body in frame, head to feet" : "Looking for you…");
            framingLabel.setTextColor(Color.rgb(255, 191, 77));
        }
        if (!recording || recordStartNs == 0) return;
        stepsLabel.setText(getString0("%d / %d steps", u.steps, targetSteps));
        progress.setProgress(Math.min(100, Math.round(100f * u.steps / targetSteps)));
        if (u.done) stopRecording(true);
    }

    /** Key joints from one pose, normalized to the upright image (origin top-left). */
    static final class BodySample {
        PointF lAnkle, rAnkle, hip, head;

        static BodySample from(Pose pose, float w, float h) {
            if (pose == null || pose.getAllPoseLandmarks().isEmpty()) return null;
            BodySample s = new BodySample();
            s.lAnkle = p(pose, PoseLandmark.LEFT_ANKLE, w, h);
            s.rAnkle = p(pose, PoseLandmark.RIGHT_ANKLE, w, h);
            PointF lh = p(pose, PoseLandmark.LEFT_HIP, w, h), rh = p(pose, PoseLandmark.RIGHT_HIP, w, h);
            if (lh != null && rh != null) s.hip = new PointF((lh.x + rh.x) / 2f, (lh.y + rh.y) / 2f);
            else s.hip = lh != null ? lh : rh;
            s.head = p(pose, PoseLandmark.NOSE, w, h);
            if (s.hip == null && s.head == null && s.lAnkle == null && s.rAnkle == null) return null;
            return s;
        }

        private static PointF p(Pose pose, int type, float w, float h) {
            PoseLandmark l = pose.getPoseLandmark(type);
            if (l == null || l.getInFrameLikelihood() < 0.5f) return null;
            PointF q = l.getPosition();
            return new PointF(q.x / w, q.y / h);
        }

        private static boolean inside(PointF q) {
            boolean okX = q.x > 0.01f && q.x < 0.99f;
            boolean okY = q.y > 0.02f && q.y < 0.98f;
            return okX && okY;
        }

        /** Head, hips and both ankles visible and not touching the frame edge. */
        boolean wholeBody() {
            if (lAnkle == null || rAnkle == null || head == null || hip == null) return false;
            return inside(lAnkle) && inside(rAnkle) && inside(head);
        }

        float legLength() {
            if (hip == null || lAnkle == null || rAnkle == null) return 0;
            return Math.abs(hip.y - (lAnkle.y + rAnkle.y) / 2f);
        }
    }

    /**
     * Counts steps from the left/right ankle difference. In side view the feet
     * pass each other (x); from the front or back the ankles alternate in
     * height (y). Each swing of the difference past a threshold is one step.
     */
    static final class StepCounter {
        static final class Update {
            boolean detected, wholeBody, done;
            int steps;
        }

        private static final class H { double t; float dx, dy, leg; }

        final int target;
        int steps = 0;
        double runStartT = -1, lastStepT = -1;
        private int state = 0;
        private int axis = -1;
        private final List<H> hist = new ArrayList<>();

        StepCounter(int target) { this.target = target; }

        Update add(BodySample s, double t) {
            Update u = new Update();
            u.detected = s != null;
            u.steps = steps;
            u.done = steps >= target;
            if (s == null || !s.wholeBody() || s.legLength() <= 0.05f) return u;
            u.wholeBody = true;
            if (t < 0) { u.done = false; return u; }

            H h = new H();
            h.t = t; h.dx = s.lAnkle.x - s.rAnkle.x; h.dy = s.lAnkle.y - s.rAnkle.y; h.leg = s.legLength();
            hist.add(h);
            while (!hist.isEmpty() && t - hist.get(0).t > 3) hist.remove(0);
            float leg = median(hist, 2);
            if (axis < 0 && t - hist.get(0).t >= 1.0) {
                float rx = range(hist, 0), ry = range(hist, 1);
                if (Math.max(rx, ry) > 0.3f * leg) axis = rx >= ry ? 0 : 1;
            }
            if (axis >= 0) {
                float v = (axis == 0 ? h.dx : h.dy) / leg;
                float centre = median(hist, axis) / leg;
                float d = v - centre;
                float th = axis == 0 ? 0.15f : 0.06f;
                if (state == 0) {
                    if (d > th) state = 1; else if (d < -th) state = -1;
                    if (state != 0 && runStartT < 0) runStartT = Math.max(0, t - 0.5);
                } else if ((state == 1 && d < -th) || (state == -1 && d > th)) {
                    state = -state;
                    steps++;
                    lastStepT = t;
                }
            }
            u.steps = steps;
            u.done = steps >= target;
            return u;
        }

        private static float median(List<H> l, int field) {
            float[] a = new float[l.size()];
            for (int i = 0; i < a.length; i++) a[i] = field == 0 ? l.get(i).dx : field == 1 ? l.get(i).dy : l.get(i).leg;
            Arrays.sort(a);
            return a[a.length / 2];
        }

        private static float range(List<H> l, int field) {
            float lo = Float.MAX_VALUE, hi = -Float.MAX_VALUE;
            for (H h : l) { float v = field == 0 ? h.dx : h.dy; lo = Math.min(lo, v); hi = Math.max(hi, v); }
            return hi - lo;
        }
    }

    // ---------------------------------------------------------------- UI

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private static String getString0(String fmt, Object... args) { return String.format(Locale.US, fmt, args); }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        texture = new TextureView(this);
        root.addView(texture, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.argb(153, 0, 0, 0));
        bg.setCornerRadius(dp(14));
        panel.setBackground(bg);
        framingLabel = label(17, true);
        framingLabel.setText("Looking for you…");
        stepsLabel = label(32, true);
        stepsLabel.setText("120 fps");
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        hintLabel = label(14, false);
        hintLabel.setText(getString0("Side view, phone at hip height, 3–5 m away. Tap record, then run. It stops by itself once it has %d steps.", targetSteps));
        panel.addView(framingLabel);
        panel.addView(stepsLabel);
        panel.addView(progress, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(10)));
        panel.addView(hintLabel);
        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP);
        plp.setMargins(dp(12), dp(40), dp(12), 0);
        root.addView(panel, plp);

        recordButton = new Button(this);
        setRecordLook();
        recordButton.setContentDescription("Record");
        recordButton.setOnClickListener(v -> {
            if (!recording) startRecording();
            else stopRecording(false);
        });
        FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(dp(80), dp(80), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        rlp.bottomMargin = dp(48);
        root.addView(recordButton, rlp);

        TextView cancel = label(18, true);
        cancel.setText("Cancel");
        cancel.setPadding(dp(16), dp(16), dp(16), dp(16));
        cancel.setOnClickListener(v -> cancel());
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.START);
        clp.bottomMargin = dp(62);
        clp.leftMargin = dp(12);
        root.addView(cancel, clp);

        setContentView(root);
    }

    private TextView label(float sp, boolean bold) {
        TextView t = new TextView(this);
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setGravity(Gravity.CENTER_HORIZONTAL);
        if (bold) t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        return t;
    }

    private void setRecordLook() {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(Color.rgb(219, 51, 41));
        d.setStroke(dp(5), Color.WHITE);
        recordButton.setBackground(d);
    }

    private void setStopLook() {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setCornerRadius(dp(12));
        d.setColor(Color.rgb(219, 51, 41));
        d.setStroke(dp(5), Color.WHITE);
        recordButton.setBackground(d);
        recordButton.setContentDescription("Stop");
    }
}
