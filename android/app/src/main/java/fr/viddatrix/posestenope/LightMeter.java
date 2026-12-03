package fr.viddatrix.posestenope;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Range;
import android.util.Size;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.widget.FrameLayout;

import java.util.Collections;

/**
 * Posemètre : laisse l'exposition automatique de la caméra arrière viser un gris moyen,
 * puis lit le temps d'exposition, la sensibilité et l'ouverture réellement utilisés.
 * IL₁₀₀ = log₂(N² / t) − log₂(ISO / 100).
 */
final class LightMeter {

    interface Listener {
        /** Appelé sur le fil principal. */
        void onReading(double ev100, boolean converged, boolean dark);

        void onStatus(String code, String message);
    }

    private final Activity activity;
    private final Listener listener;
    private final FrameLayout container;
    private final TextureView texture;
    private final SpotView overlay;

    // Toute manipulation de la caméra se fait sur ce fil.
    private final HandlerThread thread;
    private final Handler handler;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private CaptureRequest.Builder builder;

    private Size previewSize;
    private int sensorOrientation;
    private Rect activeArray;
    private int maxAeRegions;
    private float fallbackAperture = 1.8f;

    private volatile boolean wanted;
    private volatile int generation;
    private boolean opening;
    private volatile boolean spot = true;
    private volatile float spotX = 0.5f, spotY = 0.5f;
    private long lastSent;

    LightMeter(Activity activity, Listener listener) {
        this.activity = activity;
        this.listener = listener;
        thread = new HandlerThread("posemetre");
        thread.start();
        handler = new Handler(thread.getLooper());
        container = new FrameLayout(activity);
        container.setBackgroundColor(Color.BLACK);
        texture = new TextureView(activity);
        overlay = new SpotView(activity);
        container.addView(texture, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        container.addView(overlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        container.setVisibility(View.GONE);

        texture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                if (wanted) open();
                configureTransform();
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
                configureTransform();
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                close();
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture st) {
            }
        });

        texture.setOnTouchListener((v, e) -> {
            if (e.getAction() == MotionEvent.ACTION_UP && v.getWidth() > 0 && v.getHeight() > 0) {
                spotX = clamp(e.getX() / v.getWidth(), 0.05f, 0.95f);
                spotY = clamp(e.getY() / v.getHeight(), 0.05f, 0.95f);
                if (!spot) {
                    spot = true;
                    listener.onStatus("spot", null);
                }
                overlay.invalidate();
                applyRequest();
                v.performClick();
            }
            return true;
        });
    }

    View view() {
        return container;
    }

    boolean isWanted() {
        return wanted;
    }

    void setSpot(boolean on) {
        spot = on;
        overlay.invalidate();
        applyRequest();
    }

    void start() {
        wanted = true;
        container.setVisibility(View.VISIBLE);
        if (texture.isAvailable()) open();
    }

    void stop() {
        wanted = false;
        close();
        container.setVisibility(View.GONE);
    }

    /** À appeler quand l'activité est détruite. */
    void release() {
        wanted = false;
        close();
        thread.quitSafely();
    }

    /** Libère la caméra (appli en arrière-plan) sans oublier qu'une mesure est demandée. */
    void pause() {
        close();
    }

    void resume() {
        if (wanted && texture.isAvailable()) open();
    }

    private void open() {
        final int gen = generation;
        handler.post(() -> openOnThread(gen));
    }

    private void openOnThread(int gen) {
        if (gen != generation || !wanted || camera != null || opening) return;
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager == null) {
            post(() -> listener.onStatus("unsupported", "Pas de caméra sur cet appareil"));
            return;
        }
        try {
            String id = null;
            CameraCharacteristics chars = null;
            for (String candidate : manager.getCameraIdList()) {
                CameraCharacteristics c = manager.getCameraCharacteristics(candidate);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    id = candidate;
                    chars = c;
                    break;
                }
                if (id == null) {
                    id = candidate;
                    chars = c;
                }
            }
            if (id == null) {
                post(() -> listener.onStatus("unsupported", "Pas de caméra sur cet appareil"));
                return;
            }

            StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            previewSize = choosePreviewSize(map == null ? null : map.getOutputSizes(SurfaceTexture.class));
            Integer orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = orientation == null ? 90 : orientation;
            activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            Integer regions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
            maxAeRegions = regions == null ? 0 : regions;
            float[] apertures = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
            if (apertures != null && apertures.length > 0) fallbackAperture = apertures[0];
            Range<Integer> fps = lowestFpsRange(chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES));

            if (spot && maxAeRegions == 0) post(() -> listener.onStatus("nospot", null));

            opening = true;
            final Range<Integer> fpsRange = fps;
            manager.openCamera(id, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice device) {
                    opening = false;
                    if (gen != generation || !wanted) {
                        device.close();
                        return;
                    }
                    camera = device;
                    createSession(fpsRange);
                }

                @Override
                public void onDisconnected(CameraDevice device) {
                    opening = false;
                    device.close();
                    if (camera == device) camera = null;
                }

                @Override
                public void onError(CameraDevice device, int error) {
                    opening = false;
                    device.close();
                    if (camera == device) camera = null;
                    post(() -> listener.onStatus("error", "La caméra est occupée ou indisponible"));
                }
            }, handler);
            activity.runOnUiThread(this::configureTransform);
        } catch (CameraAccessException | SecurityException | IllegalArgumentException e) {
            opening = false;
            post(() -> listener.onStatus("error", "Impossible d'ouvrir la caméra"));
        }
    }

    private void createSession(Range<Integer> fps) {
        try {
            SurfaceTexture st = texture.getSurfaceTexture();
            if (st == null) return;
            st.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            Surface surface = new Surface(st);
            builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            builder.addTarget(surface);
            builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON);
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, 0);
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            if (fps != null) builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps);

            camera.createCaptureSession(Collections.singletonList(surface), new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession s) {
                    if (camera == null) return;
                    session = s;
                    applyRequest();
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession s) {
                    post(() -> listener.onStatus("error", "La caméra n'a pas pu démarrer"));
                }
            }, handler);
        } catch (CameraAccessException | IllegalStateException e) {
            post(() -> listener.onStatus("error", "La caméra n'a pas pu démarrer"));
        }
    }

    private void applyRequest() {
        handler.post(() -> {
            if (session == null || builder == null) return;
            try {
                if (maxAeRegions > 0 && activeArray != null) {
                    MeteringRectangle region;
                    if (spot) {
                        float[] s = viewToSensor(spotX, spotY);
                        int w = activeArray.width(), hgt = activeArray.height();
                        int half = Math.max(16, (int) (0.06f * Math.min(w, hgt)));
                        int cx = (int) (s[0] * w), cy = (int) (s[1] * hgt);
                        int left = Math.max(0, cx - half), top = Math.max(0, cy - half);
                        int right = Math.min(w - 1, cx + half), bottom = Math.min(hgt - 1, cy + half);
                        region = new MeteringRectangle(left, top, right - left, bottom - top,
                                MeteringRectangle.METERING_WEIGHT_MAX);
                    } else {
                        // Poids nul : la caméra revient à sa mesure par défaut (pondérée centrale ou matricielle).
                        region = new MeteringRectangle(0, 0, activeArray.width() - 1, activeArray.height() - 1, 0);
                    }
                    builder.set(CaptureRequest.CONTROL_AE_REGIONS, new MeteringRectangle[]{region});
                }
                session.setRepeatingRequest(builder.build(), captureCallback, handler);
            } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
                // Session fermée entre-temps.
            }
        });
    }

    private final CameraCaptureSession.CaptureCallback captureCallback = new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest request, TotalCaptureResult result) {
            long now = SystemClock.uptimeMillis();
            if (now - lastSent < 200) return;
            lastSent = now;

            Long exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
            Integer iso = result.get(CaptureResult.SENSOR_SENSITIVITY);
            if (exposureNs == null || iso == null || exposureNs <= 0 || iso <= 0) {
                post(() -> listener.onStatus("unsupported", "Cette caméra ne donne pas ses réglages d'exposition"));
                return;
            }
            Float aperture = result.get(CaptureResult.LENS_APERTURE);
            Integer boost = result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST);
            Integer ae = result.get(CaptureResult.CONTROL_AE_STATE);

            double n = aperture != null && aperture > 0 ? aperture : fallbackAperture;
            double seconds = exposureNs / 1e9;
            double sensitivity = iso * (boost != null && boost > 0 ? boost / 100.0 : 1.0);
            double ev100 = log2(n * n / seconds) - log2(sensitivity / 100.0);
            boolean converged = ae == null
                    || ae == CameraMetadata.CONTROL_AE_STATE_CONVERGED
                    || ae == CameraMetadata.CONTROL_AE_STATE_LOCKED;
            boolean dark = ae != null && ae == CameraMetadata.CONTROL_AE_STATE_FLASH_REQUIRED;
            post(() -> {
                if (wanted) listener.onReading(ev100, converged, dark);
            });
        }
    };

    private void close() {
        generation++;
        handler.post(this::closeOnThread);
    }

    private void closeOnThread() {
        if (session != null) {
            try {
                session.close();
            } catch (IllegalStateException ignored) {
                // Déjà fermée.
            }
            session = null;
        }
        if (camera != null) {
            camera.close();
            camera = null;
        }
        builder = null;
    }

    private void post(Runnable r) {
        activity.runOnUiThread(r);
    }

    private static Size choosePreviewSize(Size[] sizes) {
        if (sizes == null || sizes.length == 0) return new Size(640, 480);
        Size best = null;
        for (Size s : sizes) {
            boolean fourThree = Math.abs(s.getWidth() * 3 - s.getHeight() * 4) < 8;
            if (!fourThree || s.getWidth() > 1280) continue;
            if (best == null || s.getWidth() > best.getWidth()) best = s;
        }
        return best != null ? best : sizes[sizes.length - 1];
    }

    private static Range<Integer> lowestFpsRange(Range<Integer>[] ranges) {
        if (ranges == null || ranges.length == 0) return null;
        Range<Integer> best = ranges[0];
        for (Range<Integer> r : ranges) {
            if (r.getLower() < best.getLower()
                    || (r.getLower().equals(best.getLower()) && r.getUpper() > best.getUpper())) {
                best = r;
            }
        }
        return best;
    }

    @SuppressWarnings("deprecation")
    private int displayRotation() {
        return activity.getWindowManager().getDefaultDisplay().getRotation();
    }

    /** Recadre l'aperçu pour remplir la vue, droit quelle que soit l'orientation de l'écran. */
    private void configureTransform() {
        int vw = texture.getWidth(), vh = texture.getHeight();
        if (previewSize == null || vw == 0 || vh == 0) return;
        int rotation = displayRotation();
        Matrix matrix = new Matrix();
        float cx = vw / 2f, cy = vh / 2f;
        float pw = previewSize.getWidth(), ph = previewSize.getHeight();
        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            RectF viewRect = new RectF(0, 0, vw, vh);
            RectF bufferRect = new RectF(0, 0, ph, pw);
            bufferRect.offset(cx - bufferRect.centerX(), cy - bufferRect.centerY());
            matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL);
            float scale = Math.max(vh / ph, vw / pw);
            matrix.postScale(scale, scale, cx, cy);
            matrix.postRotate(90 * (rotation - 2), cx, cy);
        } else {
            // Écran droit : l'image arrive déjà redressée, mais étirée à la taille de la vue.
            float uw = pw, uh = ph;
            if (sensorOrientation % 180 != 0) {
                uw = ph;
                uh = pw;
            }
            float scale = Math.max(vw / uw, vh / uh);
            matrix.setScale(uw * scale / vw, uh * scale / vh, cx, cy);
            if (rotation == Surface.ROTATION_180) matrix.postRotate(180, cx, cy);
        }
        texture.setTransform(matrix);
    }

    /** Point touché dans la vue (0..1) → point du capteur (0..1). */
    private float[] viewToSensor(float vx, float vy) {
        int vw = Math.max(1, texture.getWidth()), vh = Math.max(1, texture.getHeight());
        int displayDegrees = displayRotation() * 90;
        int r = (sensorOrientation - displayDegrees + 360) % 360;
        float pw = previewSize == null ? 4 : previewSize.getWidth();
        float ph = previewSize == null ? 3 : previewSize.getHeight();
        float uw = r % 180 == 0 ? pw : ph, uh = r % 180 == 0 ? ph : pw;
        float scale = Math.max(vw / uw, vh / uh);
        float ux = 0.5f + (vx - 0.5f) * vw / (uw * scale);
        float uy = 0.5f + (vy - 0.5f) * vh / (uh * scale);
        switch (r) {
            case 90:
                return new float[]{uy, 1 - ux};
            case 180:
                return new float[]{1 - ux, 1 - uy};
            case 270:
                return new float[]{1 - uy, ux};
            default:
                return new float[]{ux, uy};
        }
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static double log2(double x) {
        return Math.log(x) / Math.log(2);
    }

    /** Cercle du spot, ou cadre de la mesure moyenne, dessiné sur l'aperçu. */
    private final class SpotView extends View {
        private final Paint light = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint shade = new Paint(Paint.ANTI_ALIAS_FLAG);

        SpotView(Context context) {
            super(context);
            float density = context.getResources().getDisplayMetrics().density;
            light.setStyle(Paint.Style.STROKE);
            light.setStrokeWidth(2 * density);
            light.setColor(Color.WHITE);
            shade.setStyle(Paint.Style.STROKE);
            shade.setStrokeWidth(4 * density);
            shade.setColor(0x80000000);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            if (spot) {
                float radius = 0.09f * Math.max(w, h);
                canvas.drawCircle(spotX * w, spotY * h, radius, shade);
                canvas.drawCircle(spotX * w, spotY * h, radius, light);
            } else {
                RectF frame = new RectF(w * 0.12f, h * 0.12f, w * 0.88f, h * 0.88f);
                canvas.drawRect(frame, shade);
                canvas.drawRect(frame, light);
            }
        }
    }
}
