package com.clippocket;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.os.Build;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Insets;
import android.os.Bundle;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONObject;

public final class MainActivity extends Activity {
    private static final String APP_HOST = "appassets.androidplatform.net";
    private static final String APP_URL = "https://" + APP_HOST + "/index.html";
    private static final int BACKGROUND = Color.rgb(234, 242, 251);
    private static final Map<String, String> ASSETS = new HashMap<>();
    static {
        ASSETS.put("/index.html", "text/html");
        ASSETS.put("/static/app.css", "text/css");
        ASSETS.put("/static/app.js", "application/javascript");
        ASSETS.put("/static/geist.woff2", "font/woff2");
    }

    private static final int SAVE_PERMISSION = 1;
    private Runnable pendingDownload;
    private WebView web;
    private Downloader downloader;
    private String pendingShare;
    private boolean pageReady;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        downloader = new Downloader(getApplicationContext());
        FrameLayout container = new FrameLayout(this);
        container.setBackgroundColor(BACKGROUND);
        web = new WebView(this);
        web.setBackgroundColor(BACKGROUND);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setAllowFileAccess(false);
        web.getSettings().setAllowContentAccess(false);
        web.addJavascriptInterface(new NativeBridge(), "ClipPocketAndroid");
        web.setWebViewClient(new LocalPage());
        container.addView(web, new FrameLayout.LayoutParams(-1, -1));
        setContentView(container);
        configureInsets(container);
        if (state == null) acceptSharedLink(getIntent());
        web.loadUrl(APP_URL);
    }

    private void configureInsets(FrameLayout container) {
        if (Build.VERSION.SDK_INT < 30) return;
        getWindow().setDecorFitsSystemWindows(false);
        container.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars()
                | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return WindowInsets.CONSUMED;
        });
        int lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        WindowInsetsController controller = getWindow().getInsetsController();
        if (controller != null) controller.setSystemBarsAppearance(lightBars, lightBars);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        acceptSharedLink(intent);
    }

    @Override protected void onDestroy() {
        downloader.close();
        web.removeJavascriptInterface("ClipPocketAndroid");
        web.destroy();
        super.onDestroy();
    }

    private void acceptSharedLink(Intent intent) {
        if (intent == null || !Intent.ACTION_SEND.equals(intent.getAction())) return;
        CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
        if (text == null || text.length() == 0) return;
        pendingShare = text.subSequence(0, Math.min(text.length(), 4096)).toString();
        sendPendingShare();
    }

    private void sendPendingShare() {
        if (!pageReady || pendingShare == null) return;
        web.evaluateJavascript("window.clipPocketReceiveShare(" + JSONObject.quote(pendingShare) + ")", null);
        pendingShare = null;
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code != SAVE_PERMISSION || pendingDownload == null) return;
        Runnable download = pendingDownload;
        pendingDownload = null;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            download.run();
        } else {
            report("error", "Allow storage access in Settings → Apps → ClipPocket → Permissions to save to Downloads.");
        }
    }

    private void report(String kind, String message) {
        runOnUiThread(() -> {
            if (!isDestroyed()) {
                web.evaluateJavascript("window.clipPocketNativeResult(" + JSONObject.quote(kind)
                    + "," + JSONObject.quote(message) + ")", null);
            }
        });
    }

    private final class NativeBridge {
        @JavascriptInterface public boolean supports(String url) {
            try {
                Downloader.normalize(url);
                return true;
            } catch (IOException invalid) {
                return false;
            }
        }

        @JavascriptInterface public void download(String url, String format) {
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                Runnable download = () -> downloader.submit(url, format, MainActivity.this::report);
                if (Build.VERSION.SDK_INT < 29 && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        != PackageManager.PERMISSION_GRANTED) {
                    pendingDownload = download;
                    requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, SAVE_PERMISSION);
                } else {
                    download.run();
                }
            });
        }

        @JavascriptInterface public String paste() {
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            ClipData data;
            try {
                data = clipboard == null ? null : clipboard.getPrimaryClip();
            } catch (SecurityException denied) {
                return "";
            }
            if (data == null || data.getItemCount() == 0) return "";
            CharSequence contents = data.getItemAt(0).getText();
            if (contents == null) return "";
            return contents.subSequence(0, Math.min(contents.length(), 4096)).toString();
        }
    }

    private final class LocalPage extends WebViewClient {
        @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            return !APP_URL.equals(request.getUrl().toString());
        }

        @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            String path = request.getUrl().getPath();
            String mime = path == null ? null : ASSETS.get(path);
            if (mime != null && "https".equals(request.getUrl().getScheme())
                && APP_HOST.equals(request.getUrl().getAuthority())) {
                try {
                    boolean text = mime.startsWith("text/") || mime.equals("application/javascript");
                    return new WebResourceResponse(mime, text ? "UTF-8" : null,
                        200, "OK", Collections.singletonMap("Content-Security-Policy",
                            "default-src 'none'; script-src 'self'; style-src 'self'; font-src 'self'; img-src 'self'; "
                                + "base-uri 'none'; form-action 'none'; frame-ancestors 'none'"),
                        getAssets().open("web" + path));
                } catch (IOException ignored) {
                    // Missing application assets fail closed.
                }
            }
            return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", Collections.emptyMap(),
                new ByteArrayInputStream("Offline asset unavailable".getBytes(StandardCharsets.UTF_8)));
        }

        @Override public void onPageFinished(WebView view, String url) {
            if (APP_URL.equals(url)) {
                pageReady = true;
                sendPendingShare();
            }
        }
    }
}
