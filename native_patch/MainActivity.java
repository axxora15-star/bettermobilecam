package com.astrocam.truefps;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Base64;
import android.util.Range;
import android.util.Size;
import android.view.Surface;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import androidx.annotation.NonNull;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.documentfile.provider.DocumentFile;
import com.getcapacitor.BridgeActivity;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

public class MainActivity extends BridgeActivity {
    private static final int REQ_CAMERA = 1001;
    private static final int REQ_FOLDER = 1002;
    private static final String PREFS_NAME = "AstroCamPrefs";
    private static final String KEY_TREE_URI = "tree_uri";

    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private ImageReader previewReader;
    private ImageReader captureReader;
    private final Semaphore cameraLock = new Semaphore(1);

    private boolean useFrontCamera = false;
    private int sensorOrientation = 90;
    private long hwMinExposureNs = 100_000L;
    private long hwMaxExposureNs = 1_000_000_000L;
    private int hwMinIso = 100;
    private int hwMaxIso = 3200;
    private float hwMinFocusDist = 0.0f;
    private boolean supportsManualSensor = false;

    // Astro exposure settings
    private double targetTotalExposureSec = 5.0;
    private int requestedIso = 0;
    private float requestedFocus = -1.0f;
    private String stackMode = "astro_linear"; // "astro_linear" | "star_trails" | "single_hw"
    private float blackFloor = 4.0f;
    private float astroStretch = 1.4f;

    // Live accumulation state
    private volatile boolean isCapturingExposure = false;
    private volatile boolean isRecordingVideo = false;
    private volatile boolean abortCurrentExposure = false;
    private int subFramesAccumulated = 0;
    private int subFramesTarget = 1;
    private int stackWidth = 0;
    private int stackHeight = 0;
    private float[] rAccum;
    private float[] gAccum;
    private float[] bAccum;
    private int[] rPeak;
    private int[] gPeak;
    private int[] bPeak;

    private final List<File> recordedFrameFiles = Collections.synchronizedList(new ArrayList<>());
    private long lastPreviewSentMs = 0;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        startCameraThread();

        WebView webView = getBridge().getWebView();
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);

        webView.addJavascriptInterface(new AstroNativeBridge(), "AndroidBridge");

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> {
                    if (ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.CAMERA)
                            != PackageManager.PERMISSION_GRANTED) {
                        ActivityCompat.requestPermissions(
                                MainActivity.this,
                                new String[]{Manifest.permission.CAMERA},
                                REQ_CAMERA
                        );
                    }
                    request.grant(request.getResources());
                });
            }
        });
    }

    @Override
    public void onDestroy() {
        closeCamera();
        stopCameraThread();
        super.onDestroy();
    }

    private void startCameraThread() {
        cameraThread = new HandlerThread("AstroCamera2Thread");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());
    }

    private void stopCameraThread() {
        if (cameraThread != null) {
            cameraThread.quitSafely();
            try {
                cameraThread.join();
                cameraThread = null;
                cameraHandler = null;
            } catch (InterruptedException ignored) {}
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FOLDER && resultCode == Activity.RESULT_OK && data != null) {
            Uri treeUri = data.getData();
            if (treeUri != null) {
                final int takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
                getContentResolver().takePersistableUriPermission(treeUri, takeFlags);

                SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
                prefs.edit().putString(KEY_TREE_URI, treeUri.toString()).apply();

                DocumentFile pickedDir = DocumentFile.fromTreeUri(this, treeUri);
                String folderName = (pickedDir != null && pickedDir.getName() != null) ? pickedDir.getName() : "Selected Folder";

                sendJs("window.onAndroidFolderSelected('" + escapeJs(folderName) + "')");
            }
        }
    }

    private void sendJs(final String script) {
        WebView webView = getBridge().getWebView();
        if (webView != null) {
            webView.post(() -> webView.evaluateJavascript(script, null));
        }
    }

    private String escapeJs(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\")
                .replace("'", "\\'")
                .replace("\r", " ")
                .replace("\n", " ");
    }

    private void closeCamera() {
        try {
            cameraLock.acquire();
            isCapturingExposure = false;
            abortCurrentExposure = true;
            if (captureSession != null) {
                captureSession.close();
                captureSession = null;
            }
            if (cameraDevice != null) {
                cameraDevice.close();
                cameraDevice = null;
            }
            if (previewReader != null) {
                previewReader.close();
                previewReader = null;
            }
            if (captureReader != null) {
                captureReader.close();
                captureReader = null;
            }
        } catch (InterruptedException ignored) {
        } finally {
            cameraLock.release();
        }
    }

    private void openNativeCamera2(boolean front) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
            sendJs("window.onNativeCameraError('Camera permission required. Grant access and retry.')");
            return;
        }

        closeCamera();
        useFrontCamera = front;

        CameraManager manager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        try {
            String chosenId = null;
            int desiredFacing = front ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;

            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics chars = manager.getCameraCharacteristics(id);
                Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == desiredFacing) {
                    chosenId = id;
                    break;
                }
            }
            if (chosenId == null && manager.getCameraIdList().length > 0) {
                chosenId = manager.getCameraIdList()[0];
            }
            if (chosenId == null) {
                sendJs("window.onNativeCameraError('No camera found on device.')");
                return;
            }

            CameraCharacteristics chars = manager.getCameraCharacteristics(chosenId);

            Integer orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = orientation != null ? orientation : 90;

            int[] capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
            supportsManualSensor = false;
            if (capabilities != null) {
                for (int cap : capabilities) {
                    if (cap == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) {
                        supportsManualSensor = true;
                        break;
                    }
                }
            }

            Range<Long> expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
            if (expRange != null) {
                hwMinExposureNs = expRange.getLower();
                hwMaxExposureNs = expRange.getUpper();
            } else {
                hwMinExposureNs = 100_000L;
                hwMaxExposureNs = 500_000_000L;
            }

            Range<Integer> isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
            if (isoRange != null) {
                hwMinIso = isoRange.getLower();
                hwMaxIso = isoRange.getUpper();
            } else {
                hwMinIso = 100;
                hwMaxIso = 3200;
            }

            Float minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
            hwMinFocusDist = minFocus != null ? minFocus : 0.0f;

            StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size chosenSize = new Size(1280, 720);
            if (map != null) {
                Size[] jpegSizes = map.getOutputSizes(ImageFormat.JPEG);
                if (jpegSizes != null && jpegSizes.length > 0) {
                    List<Size> valid = new ArrayList<>();
                    for (Size s : jpegSizes) {
                        if (s.getWidth() >= 960 && s.getWidth() <= 1920 && s.getHeight() >= 540 && s.getHeight() <= 1440) {
                            valid.add(s);
                        }
                    }
                    if (!valid.isEmpty()) {
                        chosenSize = Collections.max(valid, Comparator.comparingInt(s -> s.getWidth() * s.getHeight()));
                    } else {
                        chosenSize = jpegSizes[jpegSizes.length / 2];
                    }
                }
            }

            previewReader = ImageReader.newInstance(640, 360, ImageFormat.JPEG, 2);
            previewReader.setOnImageAvailableListener(reader -> {
                Image img = reader.acquireLatestImage();
                if (img == null) return;
                try {
                    long now = System.currentTimeMillis();
                    long minGap = isCapturingExposure ? 350 : 90;
                    if (now - lastPreviewSentMs >= minGap) {
                        lastPreviewSentMs = now;
                        ByteBuffer buf = img.getPlanes()[0].getBuffer();
                        byte[] bytes = new byte[buf.remaining()];
                        buf.get(bytes);
                        Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                        if (bmp != null) {
                            Bitmap rotated = rotateBitmap(bmp, sensorOrientation, useFrontCamera);
                            ByteArrayOutputStream baos = new ByteArrayOutputStream();
                            rotated.compress(Bitmap.CompressFormat.JPEG, 68, baos);
                            String b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
                            if (!isCapturingExposure) {
                                sendJs("window.onNativePreviewFrame('" + b64 + "')");
                            }
                            if (rotated != bmp) rotated.recycle();
                            bmp.recycle();
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    img.close();
                }
            }, cameraHandler);

            captureReader = ImageReader.newInstance(chosenSize.getWidth(), chosenSize.getHeight(), ImageFormat.JPEG, 3);
            captureReader.setOnImageAvailableListener(this::handleCapturedSubFrame, cameraHandler);

            if (!cameraLock.tryAcquire(2500, TimeUnit.MILLISECONDS)) {
                sendJs("window.onNativeCameraError('Camera lock timeout')");
                return;
            }

            manager.openCamera(chosenId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(@NonNull CameraDevice camera) {
                    cameraLock.release();
                    cameraDevice = camera;
                    createPreviewSession();

                    double maxHwSec = hwMaxExposureNs / 1_000_000_000.0;
                    String infoJson = String.format(
                            java.util.Locale.US,
                            "{\"manualSensor\":%b,\"minExpSec\":%.5f,\"maxExpSec\":%.2f,\"minIso\":%d,\"maxIso\":%d,\"minFocus\":%.2f,\"width\":%d,\"height\":%d}",
                            supportsManualSensor,
                            hwMinExposureNs / 1_000_000_000.0,
                            maxHwSec,
                            hwMinIso,
                            hwMaxIso,
                            hwMinFocusDist,
                            captureReader.getWidth(),
                            captureReader.getHeight()
                    );
                    sendJs("window.onNativeCameraReady(" + infoJson + ")");
                }

                @Override
                public void onDisconnected(@NonNull CameraDevice camera) {
                    cameraLock.release();
                    camera.close();
                    cameraDevice = null;
                }

                @Override
                public void onError(@NonNull CameraDevice camera, int error) {
                    cameraLock.release();
                    camera.close();
                    cameraDevice = null;
                    sendJs("window.onNativeCameraError('Camera2 error code: " + error + "')");
                }
            }, cameraHandler);

        } catch (CameraAccessException | InterruptedException | SecurityException e) {
            sendJs("window.onNativeCameraError('" + escapeJs(e.getMessage()) + "')");
        }
    }

    private void createPreviewSession() {
        if (cameraDevice == null || previewReader == null || captureReader == null) return;
        try {
            List<Surface> surfaces = Arrays.asList(previewReader.getSurface(), captureReader.getSurface());
            cameraDevice.createCaptureSession(surfaces, new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(@NonNull CameraCaptureSession session) {
                    if (cameraDevice == null) return;
                    captureSession = session;
                    startLiveViewfinderRepeating();
                }

                @Override
                public void onConfigureFailed(@NonNull CameraCaptureSession session) {
                    sendJs("window.onNativeCameraError('Failed to configure Camera2 session')");
                }
            }, cameraHandler);
        } catch (CameraAccessException e) {
            sendJs("window.onNativeCameraError('" + escapeJs(e.getMessage()) + "')");
        }
    }

    private void startLiveViewfinderRepeating() {
        if (cameraDevice == null || captureSession == null || previewReader == null) return;
        try {
            CaptureRequest.Builder builder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            builder.addTarget(previewReader.getSurface());

            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, 6);

            if (requestedFocus >= 0.0f) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
                float diopters = requestedFocus * hwMinFocusDist;
                builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, diopters);
            } else {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            }

            captureSession.setRepeatingRequest(builder.build(), null, cameraHandler);
        } catch (CameraAccessException ignored) {}
    }

    private void triggerTrueExposureCycle() {
        if (cameraDevice == null || captureSession == null || captureReader == null) return;

        abortCurrentExposure = false;
        isCapturingExposure = true;
        subFramesAccumulated = 0;

        long desiredTotalNs = (long) (targetTotalExposureSec * 1_000_000_000L);
        long singleHwShutterNs;

        if (supportsManualSensor && hwMaxExposureNs > 50_000_000L) {
            if ("single_hw".equals(stackMode)) {
                singleHwShutterNs = Math.min(hwMaxExposureNs, Math.max(hwMinExposureNs, desiredTotalNs));
                subFramesTarget = 1;
            } else {
                long maxSubNs = Math.min(hwMaxExposureNs, 4_000_000_000L);
                if (desiredTotalNs <= maxSubNs) {
                    singleHwShutterNs = Math.max(hwMinExposureNs, desiredTotalNs);
                    subFramesTarget = 1;
                } else {
                    subFramesTarget = (int) Math.ceil((double) desiredTotalNs / (double) maxSubNs);
                    singleHwShutterNs = Math.max(hwMinExposureNs, desiredTotalNs / subFramesTarget);
                }
            }
        } else {
            singleHwShutterNs = 100_000_000L;
            subFramesTarget = Math.max(1, (int) Math.round(targetTotalExposureSec * 8.0));
        }

        try {
            captureSession.stopRepeating();
        } catch (CameraAccessException ignored) {}

        fireNextSubFrame(singleHwShutterNs);
    }

    private void fireNextSubFrame(final long shutterNs) {
        if (abortCurrentExposure || cameraDevice == null || captureSession == null) {
            isCapturingExposure = false;
            startLiveViewfinderRepeating();
            return;
        }

        try {
            CaptureRequest.Builder capBuilder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            capBuilder.addTarget(captureReader.getSurface());
            capBuilder.set(CaptureRequest.JPEG_QUALITY, (byte) 98);

            capBuilder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL);
            capBuilder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF);

            if (requestedFocus >= 0.0f) {
                capBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
                float diopters = requestedFocus * hwMinFocusDist;
                capBuilder.set(CaptureRequest.LENS_FOCUS_DISTANCE, diopters);
            } else {
                capBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            }

            if (supportsManualSensor) {
                capBuilder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_OFF);
                capBuilder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
                capBuilder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, shutterNs);

                int iso = (requestedIso <= 0) ? Math.min(hwMaxIso, Math.max(hwMinIso, 1600)) : Math.min(hwMaxIso, Math.max(hwMinIso, requestedIso));
                capBuilder.set(CaptureRequest.SENSOR_SENSITIVITY, iso);
                capBuilder.set(CaptureRequest.SENSOR_FRAME_DURATION, shutterNs + 5_000_000L);
            } else {
                capBuilder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                capBuilder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                capBuilder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, 12);
            }

            final long currentShutterNs = shutterNs;
            captureSession.capture(capBuilder.build(), new CameraCaptureSession.CaptureCallback() {
                @Override
                public void onCaptureCompleted(@NonNull CameraCaptureSession session, @NonNull CaptureRequest request, @NonNull TotalCaptureResult result) {
                    Long actualExpNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
                    Integer actualIso = result.get(CaptureResult.SENSOR_SENSITIVITY);
                    double realSec = actualExpNs != null ? (actualExpNs / 1_000_000_000.0) : (currentShutterNs / 1_000_000_000.0);
                    int realIso = actualIso != null ? actualIso : requestedIso;
                    sendJs(String.format(java.util.Locale.US, "window.onSubFrameHardwareInfo(%.3f, %d, %d, %d)", realSec, realIso, subFramesAccumulated + 1, subFramesTarget));
                }
            }, cameraHandler);

        } catch (CameraAccessException e) {
            isCapturingExposure = false;
            sendJs("window.onNativeCameraError('Capture failed: " + escapeJs(e.getMessage()) + "')");
            startLiveViewfinderRepeating();
        }
    }

    private void handleCapturedSubFrame(ImageReader reader) {
        Image img = reader.acquireNextImage();
        if (img == null) return;

        try {
            ByteBuffer buf = img.getPlanes()[0].getBuffer();
            byte[] bytes = new byte[buf.remaining()];
            buf.get(bytes);

            Bitmap rawBmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            if (rawBmp == null) return;

            Bitmap bmp = rotateBitmap(rawBmp, sensorOrientation, useFrontCamera);
            if (bmp != rawBmp) rawBmp.recycle();

            int w = bmp.getWidth();
            int h = bmp.getHeight();
            int count = w * h;

            if (subFramesAccumulated == 0 || rAccum == null || stackWidth != w || stackHeight != h) {
                stackWidth = w;
                stackHeight = h;
                rAccum = new float[count];
                gAccum = new float[count];
                bAccum = new float[count];
                rPeak = new int[count];
                gPeak = new int[count];
                bPeak = new int[count];
            }

            int[] pixels = new int[count];
            bmp.getPixels(pixels, 0, w, 0, 0, w, h);
            bmp.recycle();

            for (int i = 0; i < count; i++) {
                int c = pixels[i];
                int r = (c >> 16) & 0xFF;
                int g = (c >> 8) & 0xFF;
                int b = c & 0xFF;

                float rf = Math.max(0.0f, r - blackFloor);
                float gf = Math.max(0.0f, g - blackFloor);
                float bf = Math.max(0.0f, b - blackFloor);

                rAccum[i] += (rf * rf) / 255.0f;
                gAccum[i] += (gf * gf) / 255.0f;
                bAccum[i] += (bf * bf) / 255.0f;

                if (r > rPeak[i]) rPeak[i] = r;
                if (g > gPeak[i]) gPeak[i] = g;
                if (b > bPeak[i]) bPeak[i] = b;
            }

            subFramesAccumulated++;

            Bitmap progressBmp = buildToneMappedBitmap();
            if (progressBmp != null) {
                Bitmap previewScaled = Bitmap.createScaledBitmap(progressBmp, 640, (int) (640.0 * h / w), true);
                ByteArrayOutputStream previewOut = new ByteArrayOutputStream();
                previewScaled.compress(Bitmap.CompressFormat.JPEG, 82, previewOut);
                String previewB64 = Base64.encodeToString(previewOut.toByteArray(), Base64.NO_WRAP);
                int pct = (int) Math.min(100, (subFramesAccumulated * 100.0) / subFramesTarget);
                sendJs("window.onNativeExposureProgress('" + previewB64 + "', " + pct + ", " + subFramesAccumulated + ", " + subFramesTarget + ")");
                previewScaled.recycle();

                if (subFramesAccumulated >= subFramesTarget || abortCurrentExposure) {
                    finishCompletedExposure(progressBmp);
                } else {
                    progressBmp.recycle();
                    long desiredTotalNs = (long) (targetTotalExposureSec * 1_000_000_000L);
                    long nextShutterNs = (subFramesTarget == 1)
                            ? Math.min(hwMaxExposureNs, Math.max(hwMinExposureNs, desiredTotalNs))
                            : Math.max(hwMinExposureNs, desiredTotalNs / subFramesTarget);
                    fireNextSubFrame(nextShutterNs);
                }
            }
        } catch (Exception e) {
            isCapturingExposure = false;
            sendJs("window.onNativeCameraError('Stacking error: " + escapeJs(e.getMessage()) + "')");
            startLiveViewfinderRepeating();
        } finally {
            img.close();
        }
    }

    private Bitmap buildToneMappedBitmap() {
        if (rAccum == null || stackWidth <= 0 || stackHeight <= 0 || subFramesAccumulated <= 0) return null;

        int count = stackWidth * stackHeight;
        int[] outPixels = new int[count];

        float signalGain = (float) Math.pow(subFramesAccumulated, 0.72) * astroStretch;
        float invN = 1.0f / subFramesAccumulated;

        for (int i = 0; i < count; i++) {
            float rOut, gOut, bOut;
            if ("star_trails".equals(stackMode)) {
                rOut = rPeak[i] * astroStretch;
                gOut = gPeak[i] * astroStretch;
                bOut = bPeak[i] * astroStretch;
            } else {
                float rLin = (rAccum[i] * invN) * signalGain;
                float gLin = (gAccum[i] * invN) * signalGain;
                float bLin = (bAccum[i] * invN) * signalGain;

                rOut = (float) Math.sqrt(Math.max(0.0f, rLin * 255.0f));
                gOut = (float) Math.sqrt(Math.max(0.0f, gLin * 255.0f));
                bOut = (float) Math.sqrt(Math.max(0.0f, bLin * 255.0f));
            }

            int ri = Math.min(255, Math.max(0, (int) rOut));
            int gi = Math.min(255, Math.max(0, (int) gOut));
            int bi = Math.min(255, Math.max(0, (int) bOut));
            outPixels[i] = 0xFF000000 | (ri << 16) | (gi << 8) | bi;
        }

        Bitmap outBmp = Bitmap.createBitmap(stackWidth, stackHeight, Bitmap.Config.ARGB_8888);
        outBmp.setPixels(outPixels, 0, stackWidth, 0, 0, stackWidth, stackHeight);
        return outBmp;
    }

    private void finishCompletedExposure(Bitmap finalBmp) {
        try {
            File latestFile = new File(getCacheDir(), "astro_latest_capture.jpg");
            try (OutputStream os = new java.io.FileOutputStream(latestFile)) {
                finalBmp.compress(Bitmap.CompressFormat.JPEG, 96, os);
            }

            if (isRecordingVideo) {
                File frameFile = new File(getCacheDir(), "astro_vid_frame_" + recordedFrameFiles.size() + ".jpg");
                try (OutputStream os = new java.io.FileOutputStream(frameFile)) {
                    finalBmp.compress(Bitmap.CompressFormat.JPEG, 95, os);
                }
                recordedFrameFiles.add(frameFile);
            }

            int frameCount = recordedFrameFiles.size();
            sendJs("window.onNativeExposureComplete(" + frameCount + ", " + finalBmp.getWidth() + ", " + finalBmp.getHeight() + ")");
        } catch (Exception e) {
            sendJs("window.onNativeCameraError('Frame save error: " + escapeJs(e.getMessage()) + "')");
        } finally {
            finalBmp.recycle();
            isCapturingExposure = false;

            if (isRecordingVideo && !abortCurrentExposure) {
                triggerTrueExposureCycle();
            } else {
                startLiveViewfinderRepeating();
            }
        }
    }

    private Bitmap rotateBitmap(Bitmap src, int degrees, boolean mirror) {
        if (degrees == 0 && !mirror) return src;
        Matrix matrix = new Matrix();
        if (degrees != 0) matrix.postRotate(degrees);
        if (mirror) matrix.postScale(-1f, 1f);
        return Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), matrix, true);
    }

    private String encodeFramesToMp4AndSave(int fps, int bitrate) {
        List<File> frames = new ArrayList<>(recordedFrameFiles);
        if (frames.isEmpty()) return "ERROR: 0 completed exposure frames to compile.";

        File tempMp4 = new File(getCacheDir(), "astro_compiled_" + System.currentTimeMillis() + ".mp4");
        MediaCodec encoder = null;
        MediaMuxer muxer = null;

        try {
            Bitmap firstBmp = BitmapFactory.decodeFile(frames.get(0).getAbsolutePath());
            if (firstBmp == null) return "ERROR: Could not read first captured frame.";

            int width = (firstBmp.getWidth() / 2) * 2;
            int height = (firstBmp.getHeight() / 2) * 2;
            firstBmp.recycle();

            MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();

            muxer = new MediaMuxer(tempMp4.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int trackIndex = -1;
            boolean muxerStarted = false;
            MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
            long frameDurationUs = 1_000_000L / Math.max(1, fps);

            for (int i = 0; i <= frames.size(); i++) {
                boolean isEos = (i == frames.size());
                int inputIndex = encoder.dequeueInputBuffer(10_000);
                if (inputIndex >= 0) {
                    if (isEos) {
                        encoder.queueInputBuffer(inputIndex, 0, 0, i * frameDurationUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    } else {
                        Bitmap bmp = BitmapFactory.decodeFile(frames.get(i).getAbsolutePath());
                        if (bmp.getWidth() != width || bmp.getHeight() != height) {
                            Bitmap scaled = Bitmap.createScaledBitmap(bmp, width, height, true);
                            bmp.recycle();
                            bmp = scaled;
                        }
                        byte[] yuv = bitmapToNv12(bmp, width, height);
                        bmp.recycle();

                        ByteBuffer inputBuf = encoder.getInputBuffer(inputIndex);
                        if (inputBuf != null) {
                            inputBuf.clear();
                            inputBuf.put(yuv);
                            encoder.queueInputBuffer(inputIndex, 0, yuv.length, i * frameDurationUs, 0);
                        }
                    }
                }

                boolean draining = true;
                while (draining) {
                    int outIndex = encoder.dequeueOutputBuffer(bufferInfo, 10_000);
                    if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (!isEos) draining = false;
                    } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (muxerStarted) throw new RuntimeException("Format changed twice");
                        trackIndex = muxer.addTrack(encoder.getOutputFormat());
                        muxer.start();
                        muxerStarted = true;
                    } else if (outIndex >= 0) {
                        ByteBuffer encodedData = encoder.getOutputBuffer(outIndex);
                        if (encodedData != null && (bufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && bufferInfo.size > 0) {
                            if (muxerStarted) {
                                encodedData.position(bufferInfo.offset);
                                encodedData.limit(bufferInfo.offset + bufferInfo.size);
                                muxer.writeSampleData(trackIndex, encodedData, bufferInfo);
                            }
                        }
                        encoder.releaseOutputBuffer(outIndex, false);
                        if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            draining = false;
                        }
                    }
                }
            }

            encoder.stop();
            encoder.release();
            encoder = null;
            if (muxerStarted) muxer.stop();
            muxer.release();
            muxer = null;

            double durSec = (double) frames.size() / fps;
            String outName = String.format(java.util.Locale.US, "AstroCam_%df_%dfps_%.2fs_%d.mp4", frames.size(), fps, durSec, System.currentTimeMillis());

            String savedResult = writeFileToSafFolder(tempMp4, outName, "video/mp4");
            tempMp4.delete();
            return savedResult;

        } catch (Exception e) {
            return "ERROR: " + e.getMessage();
        } finally {
            if (encoder != null) {
                try { encoder.stop(); encoder.release(); } catch (Exception ignored) {}
            }
            if (muxer != null) {
                try { muxer.stop(); muxer.release(); } catch (Exception ignored) {}
            }
        }
    }

    private byte[] bitmapToNv12(Bitmap bmp, int width, int height) {
        int[] argb = new int[width * height];
        bmp.getPixels(argb, 0, width, 0, 0, width, height);
        byte[] yuv = new byte[width * height * 3 / 2];
        int yIndex = 0;
        int uvIndex = width * height;

        for (int j = 0; j < height; j++) {
            for (int i = 0; i < width; i++) {
                int c = argb[j * width + i];
                int r = (c >> 16) & 0xFF;
                int g = (c >> 8) & 0xFF;
                int b = c & 0xFF;

                int y = ((66 * r + 129 * g + 25 * b + 128) >> 8) + 16;
                yuv[yIndex++] = (byte) Math.min(255, Math.max(0, y));

                if ((j % 2 == 0) && (i % 2 == 0) && (uvIndex + 1 < yuv.length)) {
                    int u = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
                    int v = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
                    yuv[uvIndex++] = (byte) Math.min(255, Math.max(0, u));
                    yuv[uvIndex++] = (byte) Math.min(255, Math.max(0, v));
                }
            }
        }
        return yuv;
    }

    private String writeFileToSafFolder(File sourceFile, String displayName, String mimeType) {
        try {
            SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
            String uriStr = prefs.getString(KEY_TREE_URI, null);
            if (uriStr == null) return "ERROR: No folder selected";

            DocumentFile dir = DocumentFile.fromTreeUri(this, Uri.parse(uriStr));
            if (dir == null || !dir.canWrite()) return "ERROR: Selected folder not writable";

            DocumentFile newFile = dir.createFile(mimeType, displayName);
            if (newFile == null) return "ERROR: Could not create file in folder";

            try (FileInputStream in = new FileInputStream(sourceFile);
                 OutputStream out = getContentResolver().openOutputStream(newFile.getUri())) {
                if (out == null) return "ERROR: Output stream null";
                byte[] buf = new byte[16384];
                int len;
                while ((len = in.read(buf)) > 0) {
                    out.write(buf, 0, len);
                }
                out.flush();
            }
            return "SAVED:" + displayName;
        } catch (Exception e) {
            return "ERROR: " + e.getMessage();
        }
    }

    public class AstroNativeBridge {
        @JavascriptInterface
        public void requestCameraPermission() {
            if (ContextCompat.checkSelfPermission(MainActivity.this, Manifest.permission.CAMERA)
                    != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(
                        MainActivity.this,
                        new String[]{Manifest.permission.CAMERA},
                        REQ_CAMERA
                );
            }
        }

        @JavascriptInterface
        public void pickFolder() {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(intent, REQ_FOLDER);
        }

        @JavascriptInterface
        public String getSavedFolderName() {
            SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
            String uriStr = prefs.getString(KEY_TREE_URI, null);
            if (uriStr == null) return "";
            try {
                DocumentFile dir = DocumentFile.fromTreeUri(MainActivity.this, Uri.parse(uriStr));
                if (dir != null && dir.exists() && dir.canWrite()) {
                    return dir.getName() != null ? dir.getName() : "Selected Folder";
                }
            } catch (Exception ignored) {}
            return "";
        }

        @JavascriptInterface
        public void startNativeCamera(boolean front) {
            cameraHandler.post(() -> openNativeCamera2(front));
        }

        @JavascriptInterface
        public void stopNativeCamera() {
            cameraHandler.post(() -> closeCamera());
        }

        @JavascriptInterface
        public void updateAstroParams(double expSec, int iso, float focusVal, String mode, float blackClip, float stretch) {
            targetTotalExposureSec = Math.max(0.2, Math.min(60.0, expSec));
            requestedIso = iso;
            requestedFocus = focusVal;
            stackMode = mode != null ? mode : "astro_linear";
            blackFloor = blackClip;
            astroStretch = stretch;

            if (!isCapturingExposure) {
                cameraHandler.post(() -> startLiveViewfinderRepeating());
            }
        }

        @JavascriptInterface
        public void captureSingleLongExposure() {
            if (isCapturingExposure) return;
            cameraHandler.post(() -> triggerTrueExposureCycle());
        }

        @JavascriptInterface
        public void startAstroVideoRecording() {
            for (File f : recordedFrameFiles) {
                try { f.delete(); } catch (Exception ignored) {}
            }
            recordedFrameFiles.clear();
            isRecordingVideo = true;
            if (!isCapturingExposure) {
                cameraHandler.post(() -> triggerTrueExposureCycle());
            }
        }

        @JavascriptInterface
        public void stopAndCompileVideo(final int fps, final int bitrate) {
            isRecordingVideo = false;
            abortCurrentExposure = true;
            new Thread(() -> {
                String res = encodeFramesToMp4AndSave(fps, bitrate);
                sendJs("window.onNativeVideoCompiled('" + escapeJs(res) + "')");
            }).start();
        }

        @JavascriptInterface
        public String saveLatestPhotoToSaf(String filename) {
            File latest = new File(getCacheDir(), "astro_latest_capture.jpg");
            if (!latest.exists()) return "ERROR: No captured exposure yet. Capture an exposure first.";
            return writeFileToSafFolder(latest, filename, "image/jpeg");
        }

        @JavascriptInterface
        public String saveFileBase64(String filename, String mimeType, String base64Data) {
            try {
                File tmp = new File(getCacheDir(), "tmp_" + System.currentTimeMillis());
                byte[] bytes = Base64.decode(base64Data, Base64.DEFAULT);
                try (OutputStream os = new java.io.FileOutputStream(tmp)) {
                    os.write(bytes);
                }
                String res = writeFileToSafFolder(tmp, filename, mimeType);
                tmp.delete();
                return res;
            } catch (Exception e) {
                return "ERROR: " + e.getMessage();
            }
        }
    }
}
