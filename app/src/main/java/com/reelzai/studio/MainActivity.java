package com.reelzai.studio;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.ActivityManager;
import android.content.ClipData;
import android.content.ComponentCallbacks2;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.Display;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    private static final String ASSET_ENTRY_URL = "file:///android_asset/index.html";
    private static final String FOLDER_NAME = "ReelZ AI";
    private static final int MAX_HTTP_BODY_BYTES = 24 * 1024 * 1024;
    private static final int MAX_DATA_URL_CHARS = 30_000_000;
    private static final int MAX_REDIRECTS = 3;
    private static final int MAX_RENDER_RECOVERIES = 2;
    private static final long RENDER_RECOVERY_WINDOW_MS = 30_000L;

    private static final Set<String> ALLOWED_API_HOSTS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "apihub.agnes-ai.com",
                    "api.agnes-ai.cn",
                    "apihub.agnes-ai.cn"
            ))
    );

    private static final Set<String> ALLOWED_HTTP_METHODS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("GET", "POST", "DELETE"))
    );

    private static final Set<String> BLOCKED_REQ_HEADERS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("host", "content-length", "connection", "transfer-encoding"))
    );

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private ExecutorService networkExecutor;
    private ExecutorService ioExecutor;

    private FrameLayout rootContainer;
    private WebView webView;
    private ValueCallback<Uri[]> filePathCallback;
    private ActivityResultLauncher<Intent> fileChooserLauncher;
    private OnBackPressedCallback backPressedCallback;
    private Object thermalListener;
    private volatile boolean isDestroyedFlag = false;

    private int renderCrashCount = 0;
    private long renderCrashWindowStart = 0L;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Window window = getWindow();
        WindowCompat.setDecorFitsSystemWindows(window, true);
        int bgColor = ContextCompat.getColor(this, R.color.reelz_bg);
        window.setStatusBarColor(bgColor);
        window.setNavigationBarColor(bgColor);
        WindowInsetsControllerCompat insetsCtrl = new WindowInsetsControllerCompat(window, window.getDecorView());
        insetsCtrl.setAppearanceLightStatusBars(false);
        insetsCtrl.setAppearanceLightNavigationBars(false);

        networkExecutor = Executors.newFixedThreadPool(4);
        ioExecutor = Executors.newFixedThreadPool(2);

        fileChooserLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    ValueCallback<Uri[]> cb = filePathCallback;
                    filePathCallback = null;
                    if (cb == null) {
                        return;
                    }
                    Uri[] uris = null;
                    if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) {
                        Intent data = result.getData();
                        ClipData clip = data.getClipData();
                        if (clip != null && clip.getItemCount() > 0) {
                            int count = clip.getItemCount();
                            uris = new Uri[count];
                            for (int i = 0; i < count; i++) {
                                uris[i] = clip.getItemAt(i).getUri();
                            }
                        } else if (data.getData() != null) {
                            uris = new Uri[]{data.getData()};
                        }
                    }
                    cb.onReceiveValue(uris);
                }
        );

        rootContainer = new FrameLayout(this);
        rootContainer.setBackgroundColor(bgColor);
        setContentView(rootContainer);

        backPressedCallback = new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                WebView wv = webView;
                if (wv == null || isDestroyedFlag) {
                    setEnabled(false);
                    getOnBackPressedDispatcher().onBackPressed();
                    return;
                }
                wv.evaluateJavascript(
                        "(function(){return window.handleAndroidBack ? !!window.handleAndroidBack() : false;})();",
                        value -> {
                            if (isDestroyedFlag || isFinishing()) {
                                return;
                            }
                            if (!"true".equals(value)) {
                                setEnabled(false);
                                getOnBackPressedDispatcher().onBackPressed();
                                setEnabled(true);
                            }
                        }
                );
            }
        };
        getOnBackPressedDispatcher().addCallback(this, backPressedCallback);

        initWebView();
        registerThermalListener();
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void initWebView() {
        destroyWebViewSafely();
        if (isDestroyedFlag || rootContainer == null) {
            return;
        }

        WebView wv = new WebView(this);
        wv.setBackgroundColor(Color.parseColor("#0B0C12"));
        wv.setOverScrollMode(WebView.OVER_SCROLL_NEVER);
        wv.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        WebSettings settings = wv.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(false);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setMediaPlaybackRequiresUserGesture(true);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setSupportZoom(false);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            settings.setSafeBrowsingEnabled(true);
            wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true);
        }

        wv.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");

        wv.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (request == null || request.getUrl() == null) {
                    return true;
                }
                String urlStr = request.getUrl().toString();
                if (urlStr.startsWith("file:///android_asset/")) {
                    return false;
                }
                if (urlStr.startsWith("https://")) {
                    openExternalHttps(urlStr);
                }
                return true;
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                if (view != webView) {
                    return true;
                }
                long now = System.currentTimeMillis();
                if (now - renderCrashWindowStart > RENDER_RECOVERY_WINDOW_MS) {
                    renderCrashWindowStart = now;
                    renderCrashCount = 0;
                }
                renderCrashCount++;
                destroyWebViewSafely();
                if (!isDestroyedFlag && !isFinishing() && renderCrashCount <= MAX_RENDER_RECOVERIES) {
                    mainHandler.post(() -> {
                        if (!isDestroyedFlag && !isFinishing()) {
                            Toast.makeText(MainActivity.this, "Reloading ReelZ AI view...", Toast.LENGTH_SHORT).show();
                            initWebView();
                        }
                    });
                    return true;
                }
                if (!isDestroyedFlag && !isFinishing()) {
                    Toast.makeText(MainActivity.this, "Display stopped. Please reopen ReelZ AI.", Toast.LENGTH_LONG).show();
                    finish();
                }
                return true;
            }
        });

        wv.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(
                    WebView view,
                    ValueCallback<Uri[]> callback,
                    FileChooserParams params
            ) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                    filePathCallback = null;
                }
                filePathCallback = callback;
                try {
                    Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    String[] accepts = params != null ? params.getAcceptTypes() : null;
                    String primaryType = "*/*";
                    if (accepts != null && accepts.length > 0 && accepts[0] != null && !accepts[0].trim().isEmpty()) {
                        String first = accepts[0].trim();
                        if (first.contains("/")) {
                            primaryType = first;
                        }
                    }
                    if ("application/json".equalsIgnoreCase(primaryType)) {
                        intent.setType("*/*");
                        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                                "application/json", "text/plain", "application/octet-stream"
                        });
                    } else {
                        intent.setType(primaryType);
                    }
                    if (params != null && params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
                        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    }
                    fileChooserLauncher.launch(Intent.createChooser(intent, "Select file"));
                    return true;
                } catch (Exception e) {
                    if (filePathCallback != null) {
                        filePathCallback.onReceiveValue(null);
                        filePathCallback = null;
                    }
                    showToastOnMain("No file picker available.");
                    return false;
                }
            }
        });

        rootContainer.removeAllViews();
        rootContainer.addView(wv);
        webView = wv;
        wv.loadUrl(ASSET_ENTRY_URL);
    }

    private void registerThermalListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return;
        }
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm == null) {
            return;
        }
        PowerManager.OnThermalStatusChangedListener listener = status ->
                evalJsSafe("window.onNativeThermalStatus && window.onNativeThermalStatus(" + status + ");");
        thermalListener = listener;
        try {
            pm.addThermalStatusListener(listener);
        } catch (Exception ignored) {
            thermalListener = null;
        }
    }

    private void unregisterThermalListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || thermalListener == null) {
            return;
        }
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            try {
                pm.removeThermalStatusListener((PowerManager.OnThermalStatusChangedListener) thermalListener);
            } catch (Exception ignored) {
            }
        }
        thermalListener = null;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) {
            webView.resumeTimers();
            webView.onResume();
        }
    }

    @Override
    protected void onPause() {
        if (webView != null) {
            webView.onPause();
            webView.pauseTimers();
        }
        super.onPause();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE && webView != null) {
            webView.clearCache(false);
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            evalJsSafe("window.onNativeLowMemory && window.onNativeLowMemory();");
        }
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        if (webView != null) {
            webView.clearCache(false);
        }
        evalJsSafe("window.onNativeLowMemory && window.onNativeLowMemory();");
    }

    @Override
    protected void onDestroy() {
        isDestroyedFlag = true;
        unregisterThermalListener();
        if (filePathCallback != null) {
            filePathCallback.onReceiveValue(null);
            filePathCallback = null;
        }
        destroyWebViewSafely();
        if (networkExecutor != null) {
            networkExecutor.shutdownNow();
            networkExecutor = null;
        }
        if (ioExecutor != null) {
            ioExecutor.shutdownNow();
            ioExecutor = null;
        }
        super.onDestroy();
    }

    private void destroyWebViewSafely() {
        WebView wv = webView;
        webView = null;
        if (wv == null) {
            return;
        }
        try {
            wv.stopLoading();
            wv.removeJavascriptInterface("AndroidBridge");
            wv.setWebChromeClient(null);
            wv.setWebViewClient(new WebViewClient());
            wv.loadUrl("about:blank");
            wv.clearHistory();
            ViewGroup parent = (ViewGroup) wv.getParent();
            if (parent != null) {
                parent.removeView(wv);
            }
            wv.removeAllViews();
            wv.destroy();
        } catch (Exception ignored) {
        }
    }

    private void evalJsSafe(final String script) {
        if (isDestroyedFlag || script == null) {
            return;
        }
        mainHandler.post(() -> {
            WebView wv = webView;
            if (!isDestroyedFlag && !isFinishing() && wv != null) {
                try {
                    wv.evaluateJavascript(script, null);
                } catch (Exception ignored) {
                }
            }
        });
    }

    private static String jsQuote(String s) {
        String quoted = JSONObject.quote(s == null ? "" : s);
        return quoted.replace(String.valueOf((char) 0x2028), "\\u2028").replace(String.valueOf((char) 0x2029), "\\u2029");
    }

    private void showToastOnMain(final String message) {
        if (isDestroyedFlag || message == null || message.trim().isEmpty()) {
            return;
        }
        mainHandler.post(() -> {
            if (!isDestroyedFlag && !isFinishing()) {
                Toast.makeText(MainActivity.this, message, Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void notifyDownloadResult(boolean ok, String message) {
        evalJsSafe("window.onNativeDownloadResult && window.onNativeDownloadResult("
                + (ok ? "true" : "false") + "," + jsQuote(message) + ");");
    }

    private void openExternalHttps(String urlStr) {
        if (urlStr == null || !urlStr.startsWith("https://")) {
            return;
        }
        try {
            URI uri = new URI(urlStr);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getHost().isEmpty()) {
                return;
            }
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(urlStr));
            intent.addCategory(Intent.CATEGORY_BROWSABLE);
            mainHandler.post(() -> {
                if (!isDestroyedFlag && !isFinishing()) {
                    try {
                        startActivity(intent);
                    } catch (Exception e) {
                        Toast.makeText(MainActivity.this, "No browser app found.", Toast.LENGTH_SHORT).show();
                    }
                }
            });
        } catch (Exception ignored) {
        }
    }

    private static boolean isAllowedApiUrl(String urlStr) {
        if (urlStr == null || urlStr.isEmpty()) {
            return false;
        }
        try {
            URI uri = new URI(urlStr);
            if (!"https".equalsIgnoreCase(uri.getScheme())) {
                return false;
            }
            if (uri.getUserInfo() != null) {
                return false;
            }
            int port = uri.getPort();
            if (port != -1 && port != 443) {
                return false;
            }
            String host = uri.getHost();
            return host != null && ALLOWED_API_HOSTS.contains(host.toLowerCase(Locale.US));
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isPublicHttpsUrl(String urlStr) {
        if (urlStr == null || urlStr.isEmpty()) {
            return false;
        }
        try {
            URI uri = new URI(urlStr);
            if (!"https".equalsIgnoreCase(uri.getScheme())) {
                return false;
            }
            if (uri.getUserInfo() != null) {
                return false;
            }
            String host = uri.getHost();
            if (host == null || host.isEmpty()) {
                return false;
            }
            String lower = host.toLowerCase(Locale.US);
            if ("localhost".equals(lower) || lower.endsWith(".local") || lower.endsWith(".internal")) {
                return false;
            }
            if (lower.startsWith("[") && lower.endsWith("]")) {
                lower = lower.substring(1, lower.length() - 1);
            }
            if ("::1".equals(lower) || lower.startsWith("fe80:") || lower.startsWith("fc") || lower.startsWith("fd")) {
                return false;
            }
            InetAddress[] addrs = InetAddress.getAllByName(lower);
            for (InetAddress addr : addrs) {
                if (addr.isAnyLocalAddress()
                        || addr.isLoopbackAddress()
                        || addr.isLinkLocalAddress()
                        || addr.isSiteLocalAddress()
                        || addr.isMulticastAddress()) {
                    return false;
                }
                byte[] b = addr.getAddress();
                if (b.length == 4 && (b[0] & 0xFF) == 100 && (b[1] & 0xC0) == 64) {
                    return false;
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String sanitizeFilename(String name, String fallback) {
        String raw = (name == null || name.trim().isEmpty()) ? fallback : name.trim();
        String cleaned = raw.replaceAll("[^A-Za-z0-9._-]", "_");
        if (cleaned.startsWith(".")) {
            cleaned = "file" + cleaned;
        }
        if (cleaned.length() > 100) {
            int dot = cleaned.lastIndexOf('.');
            if (dot > 0 && cleaned.length() - dot <= 8) {
                cleaned = cleaned.substring(0, 92) + cleaned.substring(dot);
            } else {
                cleaned = cleaned.substring(0, 100);
            }
        }
        return cleaned.isEmpty() ? fallback : cleaned;
    }

    private static boolean hasHeaderInjection(String s) {
        return s.indexOf('\r') >= 0 || s.indexOf('\n') >= 0;
    }

    private String readStreamBounded(InputStream is, int maxBytes) throws IOException {
        if (is == null) {
            return "";
        }
        try (InputStream in = is; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int total = 0;
            int read;
            while ((read = in.read(buf)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new IOException("Response exceeds size limit.");
                }
                out.write(buf, 0, read);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private String buildHttpResultJson(boolean ok, int status, String body, String error) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("ok", ok);
            obj.put("status", status);
            obj.put("body", body == null ? "" : body);
            obj.put("error", error == null ? "" : error);
            return obj.toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"status\":0,\"body\":\"\",\"error\":\"JSON encode error\"}";
        }
    }

    private void executeApiRequest(String cbId, String method, String urlStr, String headersJson, String bodyStr) {
        String upperMethod = method == null ? "GET" : method.trim().toUpperCase(Locale.US);
        if (!ALLOWED_HTTP_METHODS.contains(upperMethod)) {
            deliverHttpResult(cbId, buildHttpResultJson(false, 0, "", "Unsupported HTTP method."));
            return;
        }
        if (!isAllowedApiUrl(urlStr)) {
            deliverHttpResult(cbId, buildHttpResultJson(false, 0, "", "Blocked non-Agnes API host."));
            return;
        }

        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod(upperMethod);
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(20_000);
            conn.setReadTimeout("GET".equals(upperMethod) ? 45_000 : 210_000);
            conn.setUseCaches(false);

            if (headersJson != null && !headersJson.trim().isEmpty()) {
                JSONObject hdrs = new JSONObject(headersJson);
                Iterator<String> keys = hdrs.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    String v = hdrs.optString(k, "");
                    if (k == null || k.trim().isEmpty() || hasHeaderInjection(k) || hasHeaderInjection(v)) {
                        continue;
                    }
                    if (BLOCKED_REQ_HEADERS.contains(k.trim().toLowerCase(Locale.US))) {
                        continue;
                    }
                    conn.setRequestProperty(k.trim(), v);
                }
            }

            if (!"GET".equals(upperMethod) && bodyStr != null && !bodyStr.isEmpty()) {
                byte[] payloadBytes = bodyStr.getBytes(StandardCharsets.UTF_8);
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(payloadBytes.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(payloadBytes);
                }
            }

            int status = conn.getResponseCode();
            boolean ok = status >= 200 && status < 300;
            String respBody = readStreamBounded(ok ? conn.getInputStream() : conn.getErrorStream(), MAX_HTTP_BODY_BYTES);
            deliverHttpResult(cbId, buildHttpResultJson(ok, status, respBody, ""));
        } catch (Exception e) {
            String msg = e.getMessage();
            if (msg == null || msg.trim().isEmpty()) {
                msg = "Network error";
            }
            deliverHttpResult(cbId, buildHttpResultJson(false, 0, "", msg));
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private void deliverHttpResult(String cbId, String resultJson) {
        evalJsSafe("window.onNativeHttpResult && window.onNativeHttpResult("
                + jsQuote(cbId) + "," + jsQuote(resultJson) + ");");
    }

    private interface StreamWriter {
        void write(OutputStream os) throws IOException;
    }

    private String saveToDeviceStorage(String filename, String mimeType, String dirType, StreamWriter writer) throws IOException {
        String safeName = sanitizeFilename(filename, "ReelZ_file");
        String safeMime = (mimeType == null || mimeType.trim().isEmpty()) ? "application/octet-stream" : mimeType.trim();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver resolver = getContentResolver();
            Uri collection;
            String relDir;
            if (Environment.DIRECTORY_MOVIES.equals(dirType)) {
                collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
                relDir = Environment.DIRECTORY_MOVIES + "/" + FOLDER_NAME;
            } else if (Environment.DIRECTORY_PICTURES.equals(dirType)) {
                collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
                relDir = Environment.DIRECTORY_PICTURES + "/" + FOLDER_NAME;
            } else {
                collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
                relDir = Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER_NAME;
            }

            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, safeName);
            values.put(MediaStore.MediaColumns.MIME_TYPE, safeMime);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, relDir);
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);

            Uri itemUri = resolver.insert(collection, values);
            if (itemUri == null) {
                throw new IOException("Could not create media file.");
            }
            try {
                try (OutputStream os = resolver.openOutputStream(itemUri)) {
                    if (os == null) {
                        throw new IOException("Could not open output stream.");
                    }
                    writer.write(os);
                    os.flush();
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                resolver.update(itemUri, done, null, null);
                return "Saved to " + relDir + "/" + safeName;
            } catch (IOException | RuntimeException e) {
                try {
                    resolver.delete(itemUri, null, null);
                } catch (Exception ignored) {
                }
                throw e;
            }
        }

        File targetDir = null;
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED) {
            @SuppressWarnings("deprecation")
            File pubBase = Environment.getExternalStoragePublicDirectory(dirType);
            if (pubBase != null) {
                File candidate = new File(pubBase, FOLDER_NAME);
                if (candidate.exists() || candidate.mkdirs()) {
                    targetDir = candidate;
                }
            }
        }
        if (targetDir == null) {
            File appBase = getExternalFilesDir(dirType);
            if (appBase == null) {
                appBase = getFilesDir();
            }
            targetDir = new File(appBase, FOLDER_NAME);
            if (!targetDir.exists() && !targetDir.mkdirs()) {
                throw new IOException("Could not create save folder.");
            }
        }

        File outFile = new File(targetDir, safeName);
        if (outFile.exists()) {
            String stamped = System.currentTimeMillis() + "_" + safeName;
            outFile = new File(targetDir, stamped);
        }
        try (OutputStream os = new FileOutputStream(outFile)) {
            writer.write(os);
            os.flush();
        }
        return "Saved: " + outFile.getName();
    }

    private void executeMediaDownload(String urlStr, String filename, String mimeType) {
        String currentUrl = urlStr;
        String dirType = Environment.DIRECTORY_DOWNLOADS;
        String lowerMime = mimeType == null ? "" : mimeType.toLowerCase(Locale.US);
        if (lowerMime.startsWith("video/")) {
            dirType = Environment.DIRECTORY_MOVIES;
        } else if (lowerMime.startsWith("image/")) {
            dirType = Environment.DIRECTORY_PICTURES;
        }

        HttpURLConnection conn = null;
        try {
            for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
                if (!isPublicHttpsUrl(currentUrl)) {
                    notifyDownloadResult(false, "Blocked invalid download URL.");
                    return;
                }
                conn = (HttpURLConnection) new URL(currentUrl).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(20_000);
                conn.setReadTimeout(120_000);
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    conn = null;
                    if (loc == null || loc.isEmpty() || hop == MAX_REDIRECTS) {
                        notifyDownloadResult(false, "Download redirect failed.");
                        return;
                    }
                    currentUrl = new URL(new URL(currentUrl), loc).toString();
                    continue;
                }
                if (code < 200 || code >= 300) {
                    notifyDownloadResult(false, "Download failed (HTTP " + code + ").");
                    return;
                }
                final HttpURLConnection activeConn = conn;
                String msg = saveToDeviceStorage(filename, mimeType, dirType, os -> {
                    try (InputStream is = activeConn.getInputStream()) {
                        byte[] buf = new byte[16384];
                        int r;
                        while ((r = is.read(buf)) != -1) {
                            if (isDestroyedFlag) {
                                throw new IOException("Download cancelled.");
                            }
                            os.write(buf, 0, r);
                        }
                    }
                });
                notifyDownloadResult(true, msg);
                return;
            }
        } catch (Exception e) {
            notifyDownloadResult(false, "Download failed.");
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private void executeSaveText(String filename, String content, String mimeType) {
        try {
            byte[] data = (content == null ? "" : content).getBytes(StandardCharsets.UTF_8);
            String msg = saveToDeviceStorage(filename, mimeType, Environment.DIRECTORY_DOWNLOADS, os -> os.write(data));
            notifyDownloadResult(true, msg);
        } catch (Exception e) {
            notifyDownloadResult(false, "Could not save file.");
        }
    }

    private void executeSaveDataUrl(String dataUrl, String filename, String mimeType) {
        try {
            if (dataUrl == null || dataUrl.length() > MAX_DATA_URL_CHARS) {
                notifyDownloadResult(false, "Image data is too large.");
                return;
            }
            int comma = dataUrl.indexOf(',');
            if (comma < 0 || !dataUrl.substring(0, comma).contains(";base64")) {
                notifyDownloadResult(false, "Unsupported image data format.");
                return;
            }
            String header = dataUrl.substring(0, comma);
            String resolvedMime = mimeType;
            if ((resolvedMime == null || resolvedMime.trim().isEmpty()) && header.startsWith("data:")) {
                int semi = header.indexOf(';');
                if (semi > 5) {
                    resolvedMime = header.substring(5, semi);
                }
            }
            byte[] decoded = Base64.decode(dataUrl.substring(comma + 1), Base64.DEFAULT);
            String msg = saveToDeviceStorage(filename, resolvedMime, Environment.DIRECTORY_PICTURES, os -> os.write(decoded));
            notifyDownloadResult(true, msg);
        } catch (Exception | OutOfMemoryError e) {
            notifyDownloadResult(false, "Could not save image.");
        }
    }

    @SuppressWarnings("deprecation")
    private float readMaxRefreshRate() {
        try {
            Display display = null;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display = getDisplay();
            }
            if (display == null) {
                WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
                if (wm != null) {
                    display = wm.getDefaultDisplay();
                }
            }
            if (display == null) {
                return 60f;
            }
            float maxHz = display.getRefreshRate();
            Display.Mode[] modes = display.getSupportedModes();
            if (modes != null) {
                for (Display.Mode m : modes) {
                    if (m.getRefreshRate() > maxHz) {
                        maxHz = m.getRefreshRate();
                    }
                }
            }
            return maxHz > 0f ? maxHz : 60f;
        } catch (Exception e) {
            return 60f;
        }
    }

    private String buildHardwareProfileJson() {
        try {
            JSONObject obj = new JSONObject();
            obj.put("sdkInt", Build.VERSION.SDK_INT);
            obj.put("cores", Runtime.getRuntime().availableProcessors());

            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            long totalRamMb = 0L;
            boolean isLowRam = false;
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                totalRamMb = mi.totalMem / (1024L * 1024L);
                isLowRam = am.isLowRamDevice();
            }
            obj.put("totalRamMb", totalRamMb);
            obj.put("isLowRam", isLowRam);

            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            boolean batterySaver = pm != null && pm.isPowerSaveMode();
            int thermalStatus = 0;
            if (pm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    thermalStatus = pm.getCurrentThermalStatus();
                } catch (Exception ignored) {
                    thermalStatus = 0;
                }
            }
            obj.put("batterySaver", batterySaver);
            obj.put("maxHz", Math.round(readMaxRefreshRate()));
            obj.put("thermalStatus", thermalStatus);
            return obj.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    public final class AndroidBridge {

        @JavascriptInterface
        public void requestHttp(String callbackId, String method, String url, String headersJson, String body) {
            ExecutorService exec = networkExecutor;
            if (isDestroyedFlag || exec == null || exec.isShutdown()) {
                deliverHttpResult(callbackId, buildHttpResultJson(false, 0, "", "App is closing."));
                return;
            }
            exec.execute(() -> executeApiRequest(callbackId, method, url, headersJson, body));
        }

        @JavascriptInterface
        public void downloadMedia(String url, String filename, String mimeType) {
            ExecutorService exec = ioExecutor;
            if (isDestroyedFlag || exec == null || exec.isShutdown()) {
                notifyDownloadResult(false, "App is closing.");
                return;
            }
            exec.execute(() -> executeMediaDownload(url, filename, mimeType));
        }

        @JavascriptInterface
        public void saveTextFile(String filename, String content, String mimeType) {
            ExecutorService exec = ioExecutor;
            if (isDestroyedFlag || exec == null || exec.isShutdown()) {
                notifyDownloadResult(false, "App is closing.");
                return;
            }
            exec.execute(() -> executeSaveText(filename, content, mimeType));
        }

        @JavascriptInterface
        public void saveDataUrl(String dataUrl, String filename, String mimeType) {
            ExecutorService exec = ioExecutor;
            if (isDestroyedFlag || exec == null || exec.isShutdown()) {
                notifyDownloadResult(false, "App is closing.");
                return;
            }
            exec.execute(() -> executeSaveDataUrl(dataUrl, filename, mimeType));
        }

        @JavascriptInterface
        public void openExternalUrl(String url) {
            openExternalHttps(url);
        }

        @JavascriptInterface
        public void setPowerSaveRefreshCap(final boolean enabled) {
            mainHandler.post(() -> {
                if (isDestroyedFlag || isFinishing()) {
                    return;
                }
                Window w = getWindow();
                WindowManager.LayoutParams lp = w.getAttributes();
                float target = enabled ? 60f : 0f;
                if (lp.preferredRefreshRate != target) {
                    lp.preferredRefreshRate = target;
                    w.setAttributes(lp);
                }
            });
        }

        @JavascriptInterface
        public void setKeepScreenOn(final boolean enabled) {
            mainHandler.post(() -> {
                if (isDestroyedFlag || isFinishing()) {
                    return;
                }
                Window w = getWindow();
                if (enabled) {
                    w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                } else {
                    w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                }
            });
        }

        @JavascriptInterface
        public void showToast(final String message) {
            showToastOnMain(message);
        }

        @JavascriptInterface
        public String getHardwareProfileJson() {
            return buildHardwareProfileJson();
        }
    }
}
