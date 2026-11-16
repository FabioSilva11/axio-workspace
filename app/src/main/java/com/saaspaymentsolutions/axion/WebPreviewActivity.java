package com.saaspaymentsolutions.axion;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** In-app WebView preview with a copyable JavaScript and resource error log. */
public final class WebPreviewActivity extends Activity {

    public static final String EXTRA_ROOT_PATH = "axion.web_preview.root";
    public static final String EXTRA_ENTRY_PATH = "axion.web_preview.entry";
    public static final String EXTRA_SOURCE_PATH = "axion.web_preview.source";

    private static final String LOCAL_HOST = "axion-preview.local";
    private static final String LOCAL_BASE_URL = "https://" + LOCAL_HOST + "/";
    private static final int MAX_PAGE_HTML_BYTES = 8 * 1024 * 1024;
    private static final int MAX_LOG_CHARS = 80_000;

    private final StringBuilder errorLog = new StringBuilder();
    private File previewRoot;
    private String entryPath;
    private String sourcePath;
    private WebView webView;
    private TextView logView;
    private ScrollView logScroll;
    private ProgressBar progressBar;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Color.rgb(28, 30, 38));
        getWindow().setNavigationBarColor(Color.rgb(28, 30, 38));

        String rootExtra = getIntent().getStringExtra(EXTRA_ROOT_PATH);
        entryPath = normalizePath(getIntent().getStringExtra(EXTRA_ENTRY_PATH));
        sourcePath = getIntent().getStringExtra(EXTRA_SOURCE_PATH);
        if (entryPath.isEmpty() || !isValidPreviewRoot(rootExtra)) {
            Toast.makeText(this, "Não foi possível carregar a página local.", Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        try {
            previewRoot = new File(rootExtra).getCanonicalFile();
        } catch (IOException e) {
            finish();
            return;
        }
        buildScreen();
        configureWebView();
        appendLog("INFO", "Abrindo " + safe(sourcePath, entryPath));
        webView.loadUrl(localUrl(entryPath));
    }

    private boolean isValidPreviewRoot(String rootPath) {
        if (rootPath == null || rootPath.trim().isEmpty()) return false;
        try {
            File allowedBase = new File(getCacheDir(), "local_web_previews").getCanonicalFile();
            File root = new File(rootPath).getCanonicalFile();
            String basePath = allowedBase.getPath() + File.separator;
            return root.isDirectory() && root.getPath().startsWith(basePath);
        } catch (IOException ignored) {
            return false;
        }
    }

    private void buildScreen() {
        LinearLayout screen = new LinearLayout(this);
        screen.setOrientation(LinearLayout.VERTICAL);
        screen.setBackgroundColor(Color.rgb(248, 248, 250));

        LinearLayout toolbar = new LinearLayout(this);
        toolbar.setGravity(android.view.Gravity.CENTER_VERTICAL);
        toolbar.setPadding(dp(10), dp(4), dp(10), dp(4));
        toolbar.setBackgroundColor(Color.rgb(28, 30, 38));

        Button back = toolbarButton("‹");
        back.setContentDescription("Voltar ao chat");
        back.setOnClickListener(v -> finish());
        toolbar.addView(back, new LinearLayout.LayoutParams(dp(46), dp(48)));

        TextView title = new TextView(this);
        title.setText(fileName(sourcePath, entryPath));
        title.setTextColor(Color.WHITE);
        title.setTextSize(16);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(0, dp(48), 1f);
        titleParams.leftMargin = dp(8);
        toolbar.addView(title, titleParams);

        Button reload = toolbarButton("↻");
        reload.setContentDescription("Recarregar página");
        reload.setOnClickListener(v -> webView.reload());
        toolbar.addView(reload, new LinearLayout.LayoutParams(dp(48), dp(48)));
        screen.addView(toolbar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56)));

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgressTintList(android.content.res.ColorStateList.valueOf(
                Color.rgb(105, 88, 238)));
        screen.addView(progressBar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(3)));

        webView = new WebView(this);
        screen.addView(webView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout logHeader = new LinearLayout(this);
        logHeader.setGravity(android.view.Gravity.CENTER_VERTICAL);
        logHeader.setPadding(dp(12), dp(5), dp(8), dp(5));
        logHeader.setBackgroundColor(Color.rgb(238, 237, 245));

        TextView logTitle = new TextView(this);
        logTitle.setText("Erros de execução");
        logTitle.setTextColor(Color.rgb(38, 39, 48));
        logTitle.setTextSize(14);
        logTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        logHeader.addView(logTitle, new LinearLayout.LayoutParams(0, dp(42), 1f));

        Button copy = toolbarButton("Copiar");
        copy.setTextColor(Color.rgb(78, 64, 188));
        copy.setOnClickListener(v -> copyErrors());
        logHeader.addView(copy, new LinearLayout.LayoutParams(dp(82), dp(42)));

        Button clear = toolbarButton("Limpar");
        clear.setTextColor(Color.rgb(78, 64, 188));
        clear.setOnClickListener(v -> clearErrors());
        logHeader.addView(clear, new LinearLayout.LayoutParams(dp(74), dp(42)));
        screen.addView(logHeader, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)));

        logScroll = new ScrollView(this);
        logScroll.setFillViewport(true);
        logView = new TextView(this);
        logView.setText("Nenhum erro registrado.");
        logView.setTextColor(Color.rgb(62, 63, 70));
        logView.setTextSize(12);
        logView.setTypeface(android.graphics.Typeface.MONOSPACE);
        logView.setPadding(dp(12), dp(9), dp(12), dp(12));
        logScroll.addView(logView);
        screen.addView(logScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(158)));

        setContentView(screen);
    }

    private Button toolbarButton(String text) {
        Button button = new Button(this);
        button.setText(text);
        button.setTextSize(14);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setPadding(dp(4), 0, dp(4), 0);
        button.setBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.WHITE));
        return button;
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void configureWebView() {
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setSupportMultipleWindows(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        webView.addJavascriptInterface(new ErrorBridge(), "AxionPreviewLog");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return interceptLocalAsset(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String scheme = request.getUrl().getScheme();
                if ("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme)) {
                    return false;
                }
                appendLog("BLOCKED", "Bloqueada navegação para esquema " + safe(scheme, "desconhecido")
                        + ": " + request.getUrl());
                return true;
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame() || isLocalPreviewUrl(request.getUrl())) {
                    appendLog("LOAD ERROR", request.getUrl() + " — " + error.getDescription()
                            + " (código " + error.getErrorCode() + ")");
                }
            }

            @Override
            public void onReceivedHttpError(WebView view, WebResourceRequest request,
                                            android.webkit.WebResourceResponse response) {
                if (response.getStatusCode() >= 400) {
                    appendLog("HTTP " + response.getStatusCode(), request.getUrl().toString());
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                progressBar.setVisibility(View.GONE);
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage message) {
                if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR
                        || message.messageLevel() == ConsoleMessage.MessageLevel.WARNING) {
                    appendLog(message.messageLevel().name(), message.message() + " — "
                            + message.sourceId() + ":" + message.lineNumber());
                }
                return true;
            }

            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                progressBar.setVisibility(newProgress >= 100 ? View.GONE : View.VISIBLE);
                progressBar.setProgress(newProgress);
            }

            @Override
            public void onPermissionRequest(PermissionRequest request) {
                request.deny();
                appendLog("BLOCKED", "A página pediu acesso a câmera, microfone ou outro recurso do aparelho.");
            }
        });
    }

    private WebResourceResponse interceptLocalAsset(Uri uri) {
        if (!isLocalPreviewUrl(uri)) return null;
        String relativePath = normalizePath(uri.getPath());
        if (relativePath.isEmpty()) return notFound();
        try {
            File file = new File(previewRoot, relativePath).getCanonicalFile();
            String rootPrefix = previewRoot.getCanonicalPath() + File.separator;
            if (!file.getPath().startsWith(rootPrefix) || !file.isFile()) {
                return notFound();
            }
            byte[] htmlOverride = null;
            if (relativePath.equals(entryPath) && isHtml(relativePath)) {
                long length = file.length();
                if (length <= MAX_PAGE_HTML_BYTES) {
                    byte[] original;
                    try (FileInputStream input = new FileInputStream(file)) {
                        original = readAllBytes(input, MAX_PAGE_HTML_BYTES);
                    }
                    htmlOverride = injectErrorReporter(new String(original, StandardCharsets.UTF_8))
                            .getBytes(StandardCharsets.UTF_8);
                }
            }
            String mimeType = mimeType(relativePath);
            if (htmlOverride != null) {
                return new WebResourceResponse(mimeType, "UTF-8",
                        new ByteArrayInputStream(htmlOverride));
            }
            return new WebResourceResponse(mimeType, null, new FileInputStream(file));
        } catch (Exception e) {
            appendLog("ASSET ERROR", "Não foi possível carregar " + relativePath + ": " + e.getMessage());
            return notFound();
        }
    }

    private static byte[] readAllBytes(FileInputStream input, int limit) throws IOException {
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = input.read(buffer)) != -1) {
            total += read;
            if (total > limit) throw new IOException("HTML page exceeds the preview limit");
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }

    private static String injectErrorReporter(String html) {
        String script = "<script>(function(){"
                + "function send(s){try{window.AxionPreviewLog.report(String(s));}catch(e){}}"
                + "window.addEventListener('error',function(e){send((e.message||'JavaScript error')"
                + "+' at '+(e.filename||location.href)+':'+(e.lineno||0)+':'+(e.colno||0));});"
                + "window.addEventListener('unhandledrejection',function(e){"
                + "var r=e.reason;send('Unhandled promise rejection: '+(r&&r.stack||r));});"
                + "})();</script>";
        int head = html.toLowerCase(Locale.ROOT).indexOf("<head");
        if (head >= 0) {
            int end = html.indexOf('>', head);
            if (end >= 0) return html.substring(0, end + 1) + script + html.substring(end + 1);
        }
        return script + html;
    }

    private WebResourceResponse notFound() {
        return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
                new java.util.HashMap<>(),
                new ByteArrayInputStream("Local web asset not found".getBytes(StandardCharsets.UTF_8)));
    }

    private static boolean isLocalPreviewUrl(Uri uri) {
        return uri != null && "https".equalsIgnoreCase(uri.getScheme())
                && LOCAL_HOST.equalsIgnoreCase(uri.getHost());
    }

    private static String localUrl(String path) {
        Uri.Builder builder = new Uri.Builder().scheme("https").authority(LOCAL_HOST);
        for (String segment : path.split("/")) {
            if (!segment.isEmpty()) builder.appendPath(segment);
        }
        return builder.build().toString();
    }

    private static String mimeType(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".html") || lower.endsWith(".htm")) return "text/html";
        if (lower.endsWith(".xhtml")) return "application/xhtml+xml";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".css")) return "text/css";
        if (lower.endsWith(".js") || lower.endsWith(".mjs")) return "application/javascript";
        if (lower.endsWith(".json") || lower.endsWith(".webmanifest")) return "application/json";
        if (lower.endsWith(".xml")) return "application/xml";
        if (lower.endsWith(".wasm")) return "application/wasm";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".avif")) return "image/avif";
        if (lower.endsWith(".ico")) return "image/x-icon";
        if (lower.endsWith(".woff")) return "font/woff";
        if (lower.endsWith(".woff2")) return "font/woff2";
        if (lower.endsWith(".ttf")) return "font/ttf";
        if (lower.endsWith(".otf")) return "font/otf";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".ogg")) return "audio/ogg";
        if (lower.endsWith(".wav")) return "audio/wav";
        if (lower.endsWith(".mp4")) return "video/mp4";
        if (lower.endsWith(".webm")) return "video/webm";
        return "text/plain";
    }

    private void appendLog(String level, String message) {
        String clean = message == null ? "" : message.trim();
        if (clean.isEmpty()) return;
        runOnUiThread(() -> {
            String stamp = new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date());
            errorLog.append('[').append(stamp).append("] [").append(level).append("] ")
                    .append(clean).append('\n');
            if (errorLog.length() > MAX_LOG_CHARS) {
                errorLog.delete(0, errorLog.length() - MAX_LOG_CHARS);
            }
            logView.setText(errorLog.toString());
            logScroll.post(() -> logScroll.fullScroll(ScrollView.FOCUS_DOWN));
        });
    }

    private void copyErrors() {
        String text = errorLog.length() == 0 ? "Nenhum erro registrado." : errorLog.toString();
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText("Erros da página web", text));
            Toast.makeText(this, "Log copiado", Toast.LENGTH_SHORT).show();
        }
    }

    private void clearErrors() {
        errorLog.setLength(0);
        logView.setText("Nenhum erro registrado.");
    }

    private static String normalizePath(String path) {
        if (path == null) return "";
        String value = path.replace('\\', '/');
        if (value.startsWith("/")) value = value.substring(1);
        StringBuilder out = new StringBuilder();
        for (String segment : value.split("/+")) {
            if (segment.isEmpty() || ".".equals(segment)) continue;
            if ("..".equals(segment) || segment.indexOf('\0') >= 0) return "";
            if (out.length() > 0) out.append('/');
            out.append(segment);
        }
        return out.toString();
    }

    private static boolean isHtml(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".html") || lower.endsWith(".htm");
    }

    private static String safe(String value, String fallback) {
        return value == null || value.trim().isEmpty() ? fallback : value;
    }

    private static String fileName(String source, String fallback) {
        String path = safe(source, fallback);
        int slash = path.lastIndexOf('/');
        return slash < 0 ? path : path.substring(slash + 1);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private final class ErrorBridge {
        @JavascriptInterface
        public void report(String message) {
            appendLog("JAVASCRIPT", message);
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        if (webView != null) {
            webView.removeJavascriptInterface("AxionPreviewLog");
            webView.stopLoading();
            webView.destroy();
        }
        super.onDestroy();
    }
}
