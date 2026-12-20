package com.pandora.demo;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.ActivityNotFoundException;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.graphics.Color;
import android.graphics.Insets;
import android.net.Uri;
import android.view.DisplayCutout;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.ValueCallback;
import android.widget.FrameLayout;
import android.widget.Toast;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.Arrays;

public final class MainActivity extends Activity {
    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private CrmDeviceBridge crmDevice;
    private byte[] template;
    private static final int TEMPLATE_REQUEST = 102;
    private static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    private static final int AVATAR_REQUEST = 101;
    private static final String ORIGIN = "appassets.androidplatform.net";
    private static final Set<String> FILES = new HashSet<>(Arrays.asList(
        "index.html", "favicon.svg", "src/app.js", "src/domain.js", "src/date-picker.js", "src/crm.js", "src/style.css", "src/mobile.css"
    ));
    // Generated from the build configuration; release builds require HTTPS.
    private static final String API_BASE = BuildConfig.API_BASE;

    private int systemBarHeight(String name, int fallback) {
        int resource = getResources().getIdentifier(name, "dimen", "android");
        return resource == 0 ? fallback : getResources().getDimensionPixelSize(resource);
    }

    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!BuildConfig.ALLOW_SCREEN_CAPTURE) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        final int pageBackground = Color.rgb(247, 249, 246);
        getWindow().setStatusBarColor(pageBackground);
        getWindow().setNavigationBarColor(Color.WHITE);
        // 由根容器处理安全区，避免系统和容器重复预留状态栏高度。
        int systemUi = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
        } else {
            systemUi |= View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_STABLE;
        }
        getWindow().getDecorView().setSystemUiVisibility(systemUi);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(pageBackground);
        web = new WebView(this);
        web.setBackgroundColor(pageBackground);
        root.addView(web, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        final float density = getResources().getDisplayMetrics().density;
        final int statusBarHeight = systemBarHeight("status_bar_height", Math.round(24 * density));
        final int extraTop = Math.round(10 * density);
        final int extraBottom = Math.round(4 * density);
        root.setPadding(0, statusBarHeight + extraTop, 0, extraBottom);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(bars.left, Math.max(bars.top, statusBarHeight) + extraTop,
                        bars.right, bars.bottom + extraBottom);
                return WindowInsets.CONSUMED;
            }
            int left = insets.getSystemWindowInsetLeft();
            int top = insets.getSystemWindowInsetTop();
            int right = insets.getSystemWindowInsetRight();
            int bottom = insets.getSystemWindowInsetBottom();
            if (Build.VERSION.SDK_INT >= 28) {
                DisplayCutout cutout = insets.getDisplayCutout();
                if (cutout != null) {
                    left = Math.max(left, cutout.getSafeInsetLeft());
                    top = Math.max(top, cutout.getSafeInsetTop());
                    right = Math.max(right, cutout.getSafeInsetRight());
                    bottom = Math.max(bottom, cutout.getSafeInsetBottom());
                }
                insets = insets.consumeDisplayCutout();
            }
            view.setPadding(left, Math.max(top, statusBarHeight) + extraTop, right, bottom + extraBottom);
            return insets.consumeSystemWindowInsets();
        });
        setContentView(root);
        root.requestApplyInsets();
        if (Build.VERSION.SDK_INT >= 33) {
            String perm = "android.permission.POST_NOTIFICATIONS";
            if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED
                    && !getSharedPreferences("pandora_prefs", MODE_PRIVATE).getBoolean("notif_prompted", false)) {
                getSharedPreferences("pandora_prefs", MODE_PRIVATE).edit().putBoolean("notif_prompted", true).apply();
                requestPermissions(new String[]{perm}, 103);
            }
        }
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(true);
        settings.setMixedContentMode(BuildConfig.ALLOW_HTTP ? WebSettings.MIXED_CONTENT_ALWAYS_ALLOW : WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setUserAgentString(settings.getUserAgentString() + " PandoraAndroid/" + BuildConfig.VERSION_NAME);
        crmDevice = new CrmDeviceBridge(this);
        web.addJavascriptInterface(crmDevice, "PandoraCrmDevice");
        web.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                String[] acceptTypes = params != null && params.getAcceptTypes() != null ? params.getAcceptTypes() : new String[0];
                boolean spreadsheet = false;
                for (String type : acceptTypes) {
                    if (type == null) continue;
                    String lower = type.toLowerCase(java.util.Locale.ROOT);
                    if (XLSX.equals(lower) || lower.contains("spreadsheet") || lower.contains("excel")
                            || lower.contains(".xlsx") || lower.contains("csv") || lower.contains(".csv")) {
                        spreadsheet = true;
                        break;
                    }
                }
                if (!spreadsheet && params != null && params.getFilenameHint() != null) {
                    String hint = params.getFilenameHint().toLowerCase(java.util.Locale.ROOT);
                    if (hint.endsWith(".xlsx") || hint.endsWith(".csv")) spreadsheet = true;
                }
                intent.setType(spreadsheet ? "*/*" : "image/*");
                intent.putExtra(Intent.EXTRA_MIME_TYPES, spreadsheet
                        ? new String[]{XLSX, "application/vnd.ms-excel", "text/csv", "text/comma-separated-values",
                                "application/csv", "text/plain", "application/octet-stream", "application/zip"}
                        : new String[]{"image/jpeg", "image/png", "image/webp"});
                try { startActivityForResult(intent, AVATAR_REQUEST); }
                catch (ActivityNotFoundException e) {
                    fileCallback.onReceiveValue(null); fileCallback = null;
                    Toast.makeText(MainActivity.this, "未找到可用的文件选择器", Toast.LENGTH_SHORT).show();
                }
                return true;
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                return !isLocal(req.getUrl());
            }
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                Uri url = req.getUrl();
                // 本地资源由本应用提供；只允许构建时指定的 API 来源。
                if (!isLocal(url)) {
                    if (!req.isForMainFrame() && apiOrigin().equals(url.getScheme() + "://" + url.getAuthority())) return null;
                    return response(403, "Forbidden", "text/plain", "External requests disabled");
                }
                String path = req.getUrl().getPath();
                String file = path.equals("/") ? "index.html" : path.substring(1);
                if (!FILES.contains(file)) return response(404, "Not Found", "text/plain", "Not found");
                try {
                    String mime = file.endsWith(".js") ? "text/javascript" : file.endsWith(".css") ? "text/css" : file.endsWith(".svg") ? "image/svg+xml" : "text/html";
                    Map<String, String> headers = new HashMap<>();
                    String csp = "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; connect-src 'self' " + apiOrigin() + "; object-src 'none'; frame-src 'none'; base-uri 'self'";
                    InputStream body;
                    if (file.equals("index.html")) {
                        // 在页面脚本执行前注入 API 基地址；nonce 保证 CSP 下仅这段内联脚本可执行
                        InputStream in = getAssets().open("web/" + file);
                        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
                        byte[] chunk = new byte[4096];
                        int n;
                        while ((n = in.read(chunk)) != -1) buffer.write(chunk, 0, n);
                        in.close();
                        String html = new String(buffer.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
                        String nonce = java.util.UUID.randomUUID().toString();
                        html = html.replace("<head>", "<head><script nonce=\"" + nonce + "\">window.__PANDORA_API_BASE__=\"" + API_BASE + "\";</script>");
                        csp = csp.replace("script-src 'self'", "script-src 'self' 'nonce-" + nonce + "'");
                        body = new ByteArrayInputStream(html.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    } else {
                        body = getAssets().open("web/" + file);
                    }
                    headers.put("Content-Security-Policy", csp);
                    headers.put("X-Content-Type-Options", "nosniff");
                    return new WebResourceResponse(mime, "UTF-8", 200, "OK", headers, body);
                } catch (Exception e) { return response(500, "Error", "text/plain", "Local resource unavailable"); }
            }
        });
        web.loadUrl("https://" + ORIGIN + "/index.html");
    }
    private String apiOrigin() { Uri api = Uri.parse(API_BASE); return api.getScheme() + "://" + api.getAuthority(); }
    private boolean isLocal(Uri url) { return "https".equals(url.getScheme()) && ORIGIN.equals(url.getHost()) && (url.getPort() == -1 || url.getPort() == 443); }
    private WebResourceResponse response(int status, String reason, String mime, String text) {
        return new WebResourceResponse(mime, "UTF-8", status, reason, new HashMap<>(), new ByteArrayInputStream(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }
    void saveExcelTemplate(byte[] bytes) {
        saveExcelFile(bytes, "线上商城订单导入模板.xlsx");
    }

    void saveExcelFile(byte[] bytes, String fileName) {
        if (template != null) return;
        template = bytes;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(XLSX);
        intent.putExtra(Intent.EXTRA_TITLE, (fileName == null || fileName.trim().isEmpty()) ? "潘多拉导出台账.xlsx" : fileName);
        try { startActivityForResult(intent, TEMPLATE_REQUEST); }
        catch (ActivityNotFoundException unavailable) {
            template = null;
            Toast.makeText(this, "未找到可用的文件保存位置", Toast.LENGTH_SHORT).show();
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == TEMPLATE_REQUEST) {
            byte[] bytes = template;
            template = null;
            if (resultCode == RESULT_OK && bytes != null && data != null && data.getData() != null) {
                try (java.io.OutputStream output = getContentResolver().openOutputStream(data.getData(), "wt")) {
                    if (output == null) throw new java.io.IOException("no output stream");
                    output.write(bytes);
                    Toast.makeText(this, "Excel 文件已保存", Toast.LENGTH_SHORT).show();
                } catch (Exception unavailable) {
                    Toast.makeText(this, "无法保存 Excel 文件", Toast.LENGTH_SHORT).show();
                }
            } else if (resultCode != RESULT_OK) {
                Toast.makeText(this, "已取消保存 Excel 文件", Toast.LENGTH_SHORT).show();
            }
        }
        if (requestCode == AVATAR_REQUEST && fileCallback != null) {
            fileCallback.onReceiveValue(resultCode == RESULT_OK && data != null && data.getData() != null ? new Uri[]{data.getData()} : null);
            fileCallback = null;
        }
    }
    @Override public void onBackPressed() {
        web.evaluateJavascript("Boolean(window.pandoraBack && window.pandoraBack())", result -> {
            if (!"true".equals(result)) new AlertDialog.Builder(this).setTitle("退出潘多拉？").setMessage("确认关闭当前应用吗？")
                .setPositiveButton("退出", (dialog, which) -> finish()).setNegativeButton("继续使用", null).show();
        });
    }
    @Override protected void onDestroy() { if (fileCallback != null) {fileCallback.onReceiveValue(null);fileCallback=null;} if (crmDevice != null) crmDevice.clear(); web.destroy(); super.onDestroy(); }
}
