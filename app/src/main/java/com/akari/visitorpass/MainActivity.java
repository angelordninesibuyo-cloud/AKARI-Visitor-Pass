package com.akari.visitorpass;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Akari Visitor Pass - WebView kiosk app.
 *
 * - Binubuksan ang Visitor Pass na naka-host sa local server (hal. http://192.168.1.50:8080).
 * - Ang server URL ay ise-set sa loob ng app (unang bukas), hindi naka-hardcode.
 * - Settings: i-tap nang 5 beses ang kanang-itaas na sulok, tapos ilagay ang admin PIN (default 1234).
 * - May camera / photo upload support, auto-retry kapag offline ang server, at fullscreen kiosk mode.
 */
public class MainActivity extends Activity {

    private static final int REQ_FILE = 100;
    private static final int REQ_CAMERA_PERM = 200;
    private static final long RETRY_MS = 10_000;
    private static final String DEFAULT_PIN = "1234";
    private static final String PREF_URL = "server_url";
    private static final String PREF_PIN = "admin_pin";

    private WebView webView;
    private LinearLayout offlineView;
    private TextView offlineDetail;
    private SharedPreferences prefs;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private boolean loadFailed = false;
    private ValueCallback<Uri[]> fileCallback;
    private Uri cameraUri;
    private PermissionRequest pendingPermission;

    private LocalBridge bridge;
    private int bridgePort = -1;

    private int cornerTaps = 0;
    private long firstTapTime = 0;

    private final Runnable retryRunnable = () -> {
        if (loadFailed) loadServer();
    };

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getSharedPreferences("akari", MODE_PRIVATE);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.WHITE);

        webView = new WebView(this);
        root.addView(webView, matchParent());

        offlineView = buildOfflineView();
        offlineView.setVisibility(View.GONE);
        root.addView(offlineView, matchParent());

        // Nakatagong pindutan sa kanang-itaas para sa admin settings
        View hotspot = new View(this);
        int size = dp(48);
        root.addView(hotspot, new FrameLayout.LayoutParams(size, size, Gravity.TOP | Gravity.END));
        hotspot.setOnClickListener(v -> onCornerTap());

        setContentView(root);
        setupWebView();
        hideSystemUi();

        if (!hasCameraPermission()) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA_PERM);
        }

        if (getServerUrl().isEmpty()) {
            showSettings(true);
        } else {
            loadServer();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        webView.onResume();
        hideSystemUi();
    }

    @Override
    protected void onPause() {
        webView.onPause();
        CookieManager.getInstance().flush();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (bridge != null) bridge.stop();
        webView.destroy();
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemUi();
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        // Kiosk: hindi lalabas ang app sa Back, babalik lang sa nakaraang page
        if (webView.canGoBack()) webView.goBack();
    }

    // ---------------------------------------------------------------- WebView

    private void setupWebView() {
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setAllowFileAccess(false);

        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                String scheme = u.getScheme();
                // Link na diretsong papunta sa server IP -> idaan sa local bridge (para gumana ang camera)
                String viaBridge = toBridgeUrl(u);
                if (viaBridge != null) {
                    view.loadUrl(viaBridge);
                    return true;
                }
                if ("http".equals(scheme) || "https".equals(scheme)) return false;
                // tel:, mailto:, atbp. -> ibang app
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, request.getUrl()));
                } catch (Exception ignored) {
                }
                return true;
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) {
                    showOffline(String.valueOf(error.getDescription()));
                }
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                CookieManager.getInstance().flush();
                if (!loadFailed) offlineView.setVisibility(View.GONE);
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> {
                    if (hasCameraPermission()) {
                        grantVideo(request);
                    } else {
                        pendingPermission = request;
                        requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA_PERM);
                    }
                });
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                openFileChooser(params);
                return true;
            }
        });
    }

    private void loadServer() {
        loadFailed = false;
        handler.removeCallbacks(retryRunnable);
        String target = getServerUrl();
        String viaBridge = toBridgeUrl(Uri.parse(target));
        webView.loadUrl(viaBridge != null ? viaBridge : target);
    }

    // ---------------------------------------------------------------- local bridge

    /**
     * Kung http:// ang server, sisimulan ang local bridge at ibabalik ang katumbas na
     * http://127.0.0.1:PORT/... URL. Null kung hindi kailangan (hal. https o ibang host).
     */
    private String toBridgeUrl(Uri url) {
        Uri server = Uri.parse(getServerUrl());
        if (!"http".equals(server.getScheme()) || server.getHost() == null) return null;
        if (!"http".equals(url.getScheme()) || url.getHost() == null) return null;

        String host = server.getHost();
        int port = server.getPort() == -1 ? 80 : server.getPort();
        int urlPort = url.getPort() == -1 ? 80 : url.getPort();
        if (!host.equalsIgnoreCase(url.getHost()) || port != urlPort) return null;

        if (!ensureBridge(host, port)) return null;

        String path = url.getEncodedPath() == null ? "/" : url.getEncodedPath();
        StringBuilder sb = new StringBuilder("http://127.0.0.1:").append(bridgePort).append(path);
        if (url.getEncodedQuery() != null) sb.append('?').append(url.getEncodedQuery());
        if (url.getEncodedFragment() != null) sb.append('#').append(url.getEncodedFragment());
        return sb.toString();
    }

    private boolean ensureBridge(String host, int port) {
        if (bridge != null && bridge.getTargetHost().equalsIgnoreCase(host)
                && bridge.getTargetPort() == port) {
            return true;
        }
        if (bridge != null) bridge.stop();
        // Sa background thread ang pag-bind para hindi ma-block ng Android (NetworkOnMainThread)
        final LocalBridge nb = new LocalBridge(host, port);
        final int[] result = {-1};
        Thread t = new Thread(() -> {
            try {
                result[0] = nb.start();
            } catch (IOException ignored) {
            }
        }, "bridge-start");
        t.start();
        try {
            t.join(3000);
        } catch (InterruptedException ignored) {
        }
        if (result[0] <= 0) {
            nb.stop();
            bridge = null;
            bridgePort = -1;
            return false;
        }
        bridge = nb;
        bridgePort = result[0];
        return true;
    }

    private void showOffline(String description) {
        loadFailed = true;
        offlineDetail.setText(getServerUrl() + "\n" + description
                + "\n\nSusubukan ulit kada 10 segundo.");
        offlineView.setVisibility(View.VISIBLE);
        handler.removeCallbacks(retryRunnable);
        handler.postDelayed(retryRunnable, RETRY_MS);
    }

    // ---------------------------------------------------------------- camera / file upload

    private boolean hasCameraPermission() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private void grantVideo(PermissionRequest request) {
        List<String> ok = new ArrayList<>();
        for (String r : request.getResources()) {
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)) ok.add(r);
        }
        if (ok.isEmpty()) request.deny();
        else request.grant(ok.toArray(new String[0]));
    }

    private boolean acceptsImages(WebChromeClient.FileChooserParams params) {
        String[] types = params.getAcceptTypes();
        if (types == null || types.length == 0) return true;
        boolean allEmpty = true;
        for (String t : types) {
            if (t == null || t.trim().isEmpty()) continue;
            allEmpty = false;
            String x = t.trim().toLowerCase();
            if (x.startsWith("image") || x.equals("*/*") || x.endsWith(".jpg")
                    || x.endsWith(".jpeg") || x.endsWith(".png")) return true;
        }
        return allEmpty;
    }

    private void openFileChooser(WebChromeClient.FileChooserParams params) {
        Intent camera = null;
        cameraUri = null;

        if (acceptsImages(params) && hasCameraPermission()) {
            try {
                File dir = new File(getCacheDir(), "camera");
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                File photo = File.createTempFile("visitor_", ".jpg", dir);
                cameraUri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", photo);
                camera = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
                camera.putExtra(MediaStore.EXTRA_OUTPUT, cameraUri);
                camera.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (IOException | IllegalArgumentException e) {
                camera = null;
                cameraUri = null;
            }
        }

        Intent toLaunch;
        if (camera != null && params.isCaptureEnabled()) {
            // <input type="file" capture> -> diretso sa camera
            toLaunch = camera;
        } else {
            toLaunch = Intent.createChooser(params.createIntent(), "Pumili ng larawan");
            if (camera != null) {
                toLaunch.putExtra(Intent.EXTRA_INITIAL_INTENTS, new Intent[]{camera});
            }
        }

        try {
            startActivityForResult(toLaunch, REQ_FILE);
        } catch (Exception e) {
            if (fileCallback != null) fileCallback.onReceiveValue(null);
            fileCallback = null;
            Toast.makeText(this, "Hindi mabuksan ang camera o file picker", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_FILE || fileCallback == null) return;

        Uri[] result = null;
        if (resultCode == RESULT_OK) {
            boolean hasPicked = data != null && (data.getData() != null || data.getClipData() != null);
            if (hasPicked) {
                result = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
            } else if (cameraUri != null) {
                result = new Uri[]{cameraUri};
            }
        }
        fileCallback.onReceiveValue(result);
        fileCallback = null;
        cameraUri = null;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_CAMERA_PERM || pendingPermission == null) return;
        boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (granted) grantVideo(pendingPermission);
        else pendingPermission.deny();
        pendingPermission = null;
    }

    // ---------------------------------------------------------------- settings

    private String getServerUrl() {
        return prefs.getString(PREF_URL, "");
    }

    private static String normalizeUrl(String raw) {
        String u = raw == null ? "" : raw.trim();
        if (u.isEmpty()) return "";
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://" + u;
        return u;
    }

    private void onCornerTap() {
        long now = System.currentTimeMillis();
        if (now - firstTapTime > 3000) {
            firstTapTime = now;
            cornerTaps = 0;
        }
        cornerTaps++;
        if (cornerTaps >= 5) {
            cornerTaps = 0;
            askPin();
        }
    }

    private void askPin() {
        EditText pin = new EditText(this);
        pin.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        pin.setHint("PIN");

        new AlertDialog.Builder(this)
                .setTitle("Admin PIN")
                .setView(padded(pin))
                .setPositiveButton("OK", (d, w) -> {
                    String saved = prefs.getString(PREF_PIN, DEFAULT_PIN);
                    if (saved.equals(pin.getText().toString())) {
                        showSettings(false);
                    } else {
                        Toast.makeText(this, "Maling PIN", Toast.LENGTH_SHORT).show();
                        hideSystemUi();
                    }
                })
                .setNegativeButton("Kanselahin", (d, w) -> hideSystemUi())
                .show();
    }

    private void showSettings(boolean firstRun) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        TextView urlLabel = label("Server URL (hal. http://192.168.1.50:8080)");
        EditText url = new EditText(this);
        url.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        url.setSingleLine(true);
        url.setText(getServerUrl());
        url.setHint("http://192.168.1.50:8080");

        TextView pinLabel = label(firstRun
                ? "Admin PIN (pambukas ng settings, default 1234)"
                : "Bagong Admin PIN (iwanang blangko kung hindi babaguhin)");
        EditText pin = new EditText(this);
        pin.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        pin.setHint(firstRun ? "1234" : "");

        box.addView(urlLabel);
        box.addView(url);
        box.addView(pinLabel);
        box.addView(pin);

        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("Akari Visitor Pass – Settings")
                .setView(padded(box))
                .setCancelable(!firstRun)
                .setPositiveButton("I-save", null);
        if (!firstRun) {
            b.setNegativeButton("Kanselahin", (d, w) -> hideSystemUi());
            b.setNeutralButton("Isara ang app", (d, w) -> finishAndRemoveTask());
        }

        AlertDialog dialog = b.create();
        dialog.setOnShowListener(x -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String u = normalizeUrl(url.getText().toString());
            if (u.isEmpty()) {
                url.setError("Ilagay ang server URL");
                return;
            }
            String newPin = pin.getText().toString().trim();
            if (!newPin.isEmpty() && newPin.length() < 4) {
                pin.setError("Dapat kahit 4 na numero");
                return;
            }
            SharedPreferences.Editor e = prefs.edit().putString(PREF_URL, u);
            if (!newPin.isEmpty()) e.putString(PREF_PIN, newPin);
            e.apply();
            dialog.dismiss();
            hideSystemUi();
            loadServer();
        }));
        dialog.show();
    }

    // ---------------------------------------------------------------- UI helpers

    private LinearLayout buildOfflineView() {
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        v.setGravity(Gravity.CENTER);
        v.setBackgroundColor(Color.WHITE);
        v.setPadding(dp(32), dp(32), dp(32), dp(32));
        v.setClickable(true);

        TextView title = new TextView(this);
        title.setText("Hindi makakonekta sa server");
        title.setTextSize(24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Color.parseColor("#1E3A8A"));
        title.setGravity(Gravity.CENTER);

        offlineDetail = new TextView(this);
        offlineDetail.setTextSize(15);
        offlineDetail.setTextColor(Color.DKGRAY);
        offlineDetail.setGravity(Gravity.CENTER);
        offlineDetail.setPadding(0, dp(12), 0, dp(20));

        Button retry = new Button(this);
        retry.setText("Subukan ulit");
        retry.setOnClickListener(x -> loadServer());

        Button settings = new Button(this);
        settings.setText("Settings");
        settings.setOnClickListener(x -> askPin());

        v.addView(title);
        v.addView(offlineDetail);
        v.addView(retry);
        v.addView(settings);
        return v;
    }

    private TextView label(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(13);
        t.setPadding(0, dp(12), 0, 0);
        return t;
    }

    private View padded(View child) {
        FrameLayout f = new FrameLayout(this);
        f.setPadding(dp(20), dp(8), dp(20), 0);
        f.addView(child);
        return f;
    }

    private static FrameLayout.LayoutParams matchParent() {
        return new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @SuppressWarnings("deprecation")
    private void hideSystemUi() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION);
        }
    }
}
