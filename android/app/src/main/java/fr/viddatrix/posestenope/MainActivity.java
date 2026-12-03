package fr.viddatrix.posestenope;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;

/**
 * Affiche la page web du calculateur (copiée dans les assets) dans une WebView.
 * Les fichiers sont servis sous une adresse https locale pour que localStorage et les polices
 * fonctionnent comme dans un navigateur ; rien n'est téléchargé.
 */
public class MainActivity extends Activity {

    private static final String HOST = "appassets.androidplatform.net";
    private static final String START_URL = "https://" + HOST + "/posemetre.html";

    private static final int REQUEST_CAMERA = 7;

    private WebView webView;
    private LinearLayout content;
    private LightMeter meter;
    private boolean meterSpot = true;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        int background = getColor(R.color.background);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(background);

        // Aperçu du posemètre (masqué hors mesure) au-dessus ou à côté de la page.
        content = new LinearLayout(this);
        root.addView(content, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        meter = new LightMeter(this, new LightMeter.Listener() {
            @Override
            public void onReading(double ev100, boolean converged, boolean dark) {
                sendToPage(String.format(Locale.ROOT,
                        "window.poseMeter&&window.poseMeter.reading(%.3f,{converged:%b,dark:%b})", ev100, converged, dark));
            }

            @Override
            public void onStatus(String code, String message) {
                if ("error".equals(code) || "unsupported".equals(code)) stopMeter();
                sendToPage("window.poseMeter&&window.poseMeter.status(" + jsString(code) + ","
                        + (message == null ? "null" : jsString(message)) + ")");
            }
        });
        content.addView(meter.view());

        webView = new WebView(this);
        webView.setBackgroundColor(background);
        content.addView(webView);
        layoutContent();

        // Affichage bord à bord (imposé à partir d'Android 15) : on décale le contenu des barres système.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                Insets bars = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return WindowInsets.CONSUMED;
            });
        }

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);

        webView.addJavascriptInterface(new Bridge(), "PoseAndroid");
        webView.setWebViewClient(new LocalAssetsClient());

        setContentView(root);

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState);
        } else {
            webView.loadUrl(START_URL);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        meter.pause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        meter.resume();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        layoutContent();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != REQUEST_CAMERA) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            startMeter();
        } else {
            sendToPage("window.poseMeter&&window.poseMeter.status('denied',null)");
        }
    }

    /** Portrait : aperçu en bandeau au-dessus de la page. Paysage : à gauche. */
    private void layoutContent() {
        boolean landscape = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        float density = getResources().getDisplayMetrics().density;
        int screenW = getResources().getConfiguration().screenWidthDp;
        int screenH = getResources().getConfiguration().screenHeightDp;
        content.setOrientation(landscape ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        LinearLayout.LayoutParams previewParams;
        LinearLayout.LayoutParams pageParams;
        if (landscape) {
            int w = (int) (Math.min(screenW * 0.42f, screenH * 4f / 3f) * density);
            previewParams = new LinearLayout.LayoutParams(w, LinearLayout.LayoutParams.MATCH_PARENT);
            pageParams = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        } else {
            int h = (int) (Math.min(screenW * 0.75f, screenH * 0.4f) * density);
            previewParams = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, h);
            pageParams = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        }
        meter.view().setLayoutParams(previewParams);
        webView.setLayoutParams(pageParams);
    }

    private void startMeter() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQUEST_CAMERA);
            return;
        }
        meter.setSpot(meterSpot);
        meter.start();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private void stopMeter() {
        meter.stop();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private void sendToPage(String script) {
        if (webView != null) webView.evaluateJavascript(script, null);
    }

    private static String jsString(String value) {
        StringBuilder out = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c < 0x20 || c == 0x2028 || c == 0x2029) out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
            else out.append(c);
        }
        return out.append('"').toString();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        webView.saveState(outState);
    }

    @Override
    protected void onDestroy() {
        meter.release();
        if (webView != null) {
            webView.destroy();
        }
        super.onDestroy();
    }

    private class LocalAssetsClient extends WebViewClient {
        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            // Changement de page : la caméra s'éteint.
            if (meter.isWanted()) stopMeter();
        }

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            Uri url = request.getUrl();
            if (!HOST.equals(url.getHost())) {
                return null;
            }
            String path = url.getPath();
            if (path == null || path.equals("/") || path.isEmpty()) {
                path = "/index.html";
            }
            String asset = path.substring(1);
            try {
                InputStream data = getAssets().open(asset);
                String mime = mimeType(asset);
                String encoding = mime.startsWith("text/") ? "utf-8" : null;
                return new WebResourceResponse(mime, encoding, data);
            } catch (IOException e) {
                return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", null,
                        new ByteArrayInputStream(new byte[0]));
            }
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Uri url = request.getUrl();
            if (HOST.equals(url.getHost())) {
                return false;
            }
            // Les liens externes s'ouvrent dans le navigateur.
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, url));
            } catch (Exception ignored) {
                // Aucune appli pour ouvrir ce lien.
            }
            return true;
        }
    }

    private static String mimeType(String path) {
        if (path.endsWith(".html")) return "text/html";
        if (path.endsWith(".css")) return "text/css";
        if (path.endsWith(".js")) return "text/javascript";
        if (path.endsWith(".woff2")) return "font/woff2";
        if (path.endsWith(".svg")) return "image/svg+xml";
        if (path.endsWith(".png")) return "image/png";
        return "application/octet-stream";
    }

    /** Fonctions natives appelées par la page (objet JavaScript window.PoseAndroid). */
    private class Bridge {
        @JavascriptInterface
        public void vibrate(String pattern) {
            Vibrator vibrator = getSystemService(Vibrator.class);
            if (vibrator == null || !vibrator.hasVibrator()) {
                return;
            }
            String[] parts = pattern.split(",");
            long[] timings = new long[parts.length + 1];
            for (int i = 0; i < parts.length; i++) {
                try {
                    timings[i + 1] = Math.max(0, Long.parseLong(parts[i].trim()));
                } catch (NumberFormatException e) {
                    return;
                }
            }
            vibrator.vibrate(VibrationEffect.createWaveform(timings, -1));
        }

        @JavascriptInterface
        public void startMeter(String metering) {
            runOnUiThread(() -> {
                meterSpot = !"average".equals(metering);
                MainActivity.this.startMeter();
            });
        }

        @JavascriptInterface
        public void stopMeter() {
            runOnUiThread(MainActivity.this::stopMeter);
        }

        @JavascriptInterface
        public void setMetering(String metering) {
            runOnUiThread(() -> {
                meterSpot = !"average".equals(metering);
                meter.setSpot(meterSpot);
            });
        }

        @JavascriptInterface
        public void keepScreenOn(boolean on) {
            runOnUiThread(() -> {
                if (on) {
                    getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                } else {
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                }
            });
        }
    }
}
