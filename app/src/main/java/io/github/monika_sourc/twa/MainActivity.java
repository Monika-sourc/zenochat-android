package io.github.monika_sourc.twa;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import com.google.firebase.messaging.FirebaseMessaging;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

public class MainActivity extends AppCompatActivity {

    private static final String WEB_URL = "https://monika-sourc.github.io/Zenochat/";
    private static final String API_BASE = "https://zenochat-api.noreplyinfo-pl.workers.dev";
    private static final String PREFS = "zenochat_prefs";
    private static final String CHANNEL_ID = "zenochat_messages";
    private static final int FILE_CHOOSER_CODE = 1001;
    private static final int PERM_REQ_CODE = 1002;
    private static final int MAX_AUTO_RETRY = 20;

    private WebView webView;
    private ValueCallback<Uri[]> fileCallback;
    private PermissionRequest pendingPermissionRequest;
    private int retryCount = 0;
    private boolean retryScheduled = false;

    private final Handler syncHandler = new Handler(Looper.getMainLooper());
    private final Runnable syncRunnable = new Runnable() {
        @Override
        public void run() {
            injectTokenSync();
            syncHandler.postDelayed(this, 1500);
        }
    };

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        createNotificationChannel();
        requestNotificationPermission();

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#070B14"));
        setContentView(webView);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        settings.setUserAgentString(settings.getUserAgentString() + " ZenoChatNative/1.0");

        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                if (url.startsWith("https://monika-sourc.github.io") || url.startsWith("https://zenochat-api")) {
                    return false;
                }
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                } catch (Exception ignored) {}
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                    retryCount = 0;
                    retryScheduled = false;
                }
                injectTokenSync();
                initFcmToken();
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(view, request, error);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && request != null && request.isForMainFrame()) {
                    scheduleRetry();
                }
            }

            @SuppressWarnings("deprecation")
            @Override
            public void onReceivedError(WebView view, int errorCode, String description, String failingUrl) {
                super.onReceivedError(view, errorCode, description, failingUrl);
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                    scheduleRetry();
                }
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> {
                    if (hasMediaPermissions()) {
                        request.grant(request.getResources());
                    } else {
                        pendingPermissionRequest = request;
                        ActivityCompat.requestPermissions(
                                MainActivity.this,
                                new String[]{
                                        Manifest.permission.RECORD_AUDIO,
                                        Manifest.permission.CAMERA
                                },
                                PERM_REQ_CODE
                        );
                    }
                });
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) {
                    fileCallback.onReceiveValue(null);
                }
                fileCallback = callback;
                Intent intent = params.createIntent();
                try {
                    startActivityForResult(intent, FILE_CHOOSER_CODE);
                } catch (Exception e) {
                    fileCallback = null;
                    Toast.makeText(MainActivity.this, "Sélecteur de fichier indisponible", Toast.LENGTH_SHORT).show();
                    return false;
                }
                return true;
            }

            @Override
            public boolean onJsAlert(WebView view, String url, String message, final android.webkit.JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("ZenoChat")
                        .setMessage(message)
                        .setPositiveButton("OK", (d, w) -> result.confirm())
                        .setOnCancelListener(d -> result.confirm())
                        .show();
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, final android.webkit.JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("ZenoChat")
                        .setMessage(message)
                        .setPositiveButton("OK", (d, w) -> result.confirm())
                        .setNegativeButton("Annuler", (d, w) -> result.cancel())
                        .setOnCancelListener(d -> result.cancel())
                        .show();
                return true;
            }
        });

        initFcmToken();
        handleIntent(getIntent());
        loadStartUrl();
    }

    private void loadStartUrl() {
        if (webView == null) return;
        String startUrl = WEB_URL;
        String chatId = getIntent().getStringExtra("chat_id");
        if (chatId != null && !chatId.isEmpty()) {
            startUrl = WEB_URL + "?chat=" + Uri.encode(chatId);
        }
        webView.loadUrl(startUrl);
    }

    private void scheduleRetry() {
        if (webView == null) return;
        if (retryScheduled) return;
        if (retryCount >= MAX_AUTO_RETRY) return;

        retryScheduled = true;
        retryCount++;

        webView.postDelayed(() -> {
            retryScheduled = false;
            if (webView == null) return;
            if (retryCount <= MAX_AUTO_RETRY) {
                loadStartUrl();
            }
        }, 1500);
    }

    private boolean hasMediaPermissions() {
        boolean audio = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
        boolean cam = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED;
        return audio && cam;
    }

    private boolean hasNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == PERM_REQ_CODE && pendingPermissionRequest != null) {
            if (hasMediaPermissions()) {
                pendingPermissionRequest.grant(pendingPermissionRequest.getResources());
            } else {
                pendingPermissionRequest.deny();
            }
            pendingPermissionRequest = null;
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel existing = nm.getNotificationChannel(CHANNEL_ID);
            if (existing == null) {
                NotificationChannel channel = new NotificationChannel(
                        CHANNEL_ID,
                        "Messages ZenoChat",
                        NotificationManager.IMPORTANCE_HIGH
                );
                channel.setDescription("Notifications des nouveaux messages ZenoChat");
                channel.enableLights(true);
                channel.setLightColor(Color.parseColor("#4F46E5"));
                channel.enableVibration(true);
                channel.setVibrationPattern(new long[]{0, 400, 200, 400});
                channel.setLockscreenVisibility(android.app.Notification.VISIBILITY_PUBLIC);
                channel.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION), null);
                nm.createNotificationChannel(channel);
            }
        }
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(
                        this,
                        new String[]{Manifest.permission.POST_NOTIFICATIONS},
                        2001
                );
            }
        }
    }

    private void showLocalTestNotification() {
        runOnUiThread(() -> {
            createNotificationChannel();
            if (!hasNotificationPermission()) {
                requestNotificationPermission();
                Toast.makeText(MainActivity.this, "Autorisez les notifications pour ZenoChat", Toast.LENGTH_LONG).show();
            }

            Intent openIntent = new Intent(MainActivity.this, MainActivity.class);
            openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);

            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent contentIntent = PendingIntent.getActivity(this, 9999, openIntent, flags);

            NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_zenochat)
                    .setColor(Color.parseColor("#4F46E5"))
                    .setContentTitle("ZenoChat — Test")
                    .setContentText("La notification native fonctionne ! 🎉")
                    .setStyle(new NotificationCompat.BigTextStyle().bigText("La notification native fonctionne ! 🎉"))
                    .setPriority(NotificationCompat.PRIORITY_MAX)
                    .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setAutoCancel(true)
                    .setDefaults(NotificationCompat.DEFAULT_ALL)
                    .setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION))
                    .setVibrate(new long[]{0, 400, 200, 400})
                    .setContentIntent(contentIntent);

            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(9999, builder.build());
            }
        });
    }

    private void initFcmToken() {
        FirebaseMessaging.getInstance().getToken().addOnCompleteListener(task -> {
            if (!task.isSuccessful() || task.getResult() == null) return;
            String token = task.getResult();
            SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
            sp.edit().putString("fcm_token", token).apply();
            syncFcmWithBackend(token);
        });
    }

    private void syncFcmWithBackend(String fcmToken) {
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        final String authToken = sp.getString("auth_token", null);
        if (authToken == null || authToken.isEmpty()) return;
        if (fcmToken == null || fcmToken.isEmpty()) return;

        new Thread(() -> {
            try {
                URL url = new URL(API_BASE + "/push/subscribe");
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("Authorization", "Bearer " + authToken);
                conn.setDoOutput(true);

                JSONObject body = new JSONObject();
                body.put("fcmToken", fcmToken);

                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
                conn.getResponseCode();
                conn.disconnect();
            } catch (Exception ignored) {}
        }).start();
    }

    private void injectTokenSync() {
        if (webView == null) return;
        String js = "(function(){" +
                "try{" +
                "var t=localStorage.getItem('zenochat_token');" +
                "var u=localStorage.getItem('zenochat_user');" +
                "var uid='';" +
                "if(u){try{uid=JSON.parse(u).id||'';}catch(e){}}" +
                "if(window.AndroidBridge && t){window.AndroidBridge.syncAuth(t, uid);}" +
                "}catch(e){}" +
                "})();";
        webView.evaluateJavascript(js, null);
    }

    private void handleIntent(Intent intent) {
        if (intent == null) return;
        String chatId = intent.getStringExtra("chat_id");
        String action = intent.getStringExtra("action");

        if ("mark_read".equals(action) && chatId != null && !chatId.isEmpty()) {
            markChatRead(chatId);
        }
    }

    private void markChatRead(String chatId) {
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        final String authToken = sp.getString("auth_token", null);
        if (authToken == null || authToken.isEmpty()) return;

        new Thread(() -> {
            try {
                URL url = new URL(API_BASE + "/messages?with=" + Uri.encode(chatId));
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setRequestProperty("Authorization", "Bearer " + authToken);
                conn.getResponseCode();
                conn.disconnect();
            } catch (Exception ignored) {}
        }).start();
    }

    @Override
    protected void onResume() {
        super.onResume();
        syncHandler.removeCallbacks(syncRunnable);
        syncHandler.post(syncRunnable);
        injectTokenSync();
    }

    @Override
    protected void onPause() {
        super.onPause();
        syncHandler.removeCallbacks(syncRunnable);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
        String chatId = intent.getStringExtra("chat_id");
        if (chatId != null && !chatId.isEmpty() && webView != null) {
            String safeId = chatId.replace("'", "\\'");
            String js = "(function(){" +
                    "if(window.ZenoOpenChat){window.ZenoOpenChat('" + safeId + "');}" +
                    "else{location.href='" + WEB_URL + "?chat=" + Uri.encode(chatId) + "';}" +
                    "})();";
            webView.evaluateJavascript(js, null);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == FILE_CHOOSER_CODE && fileCallback != null) {
            Uri[] results = null;
            if (resultCode == Activity.RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int count = data.getClipData().getItemCount();
                    results = new Uri[count];
                    for (int i = 0; i < count; i++) {
                        results[i] = data.getClipData().getItemAt(i).getUri();
                    }
                } else if (data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
            }
            fileCallback.onReceiveValue(results);
            fileCallback = null;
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
        syncHandler.removeCallbacks(syncRunnable);
        if (webView != null) {
            webView.destroy();
        }
        super.onDestroy();
    }

    private class AndroidBridge {
        @JavascriptInterface
        public String getFcmToken() {
            SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
            return sp.getString("fcm_token", "");
        }

        @JavascriptInterface
        public void showTestNotification() {
            showLocalTestNotification();
        }

        @JavascriptInterface
        public void syncAuth(String token, String userId) {
            if (token == null || token.isEmpty()) return;
            SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
            sp.edit()
                    .putString("auth_token", token)
                    .putString("user_id", userId == null ? "" : userId)
                    .apply();

            String fcm = sp.getString("fcm_token", "");
            if (fcm == null || fcm.isEmpty()) {
                initFcmToken();
            } else {
                syncFcmWithBackend(fcm);
            }
        }

        @JavascriptInterface
        public void openChat(final String chatId) {
            runOnUiThread(() -> {
                if (webView != null && chatId != null && !chatId.isEmpty()) {
                    String safeId = chatId.replace("'", "\\'");
                    String js = "(function(){" +
                            "if(window.ZenoOpenChat){window.ZenoOpenChat('" + safeId + "');}" +
                            "else{location.href='" + WEB_URL + "?chat=" + Uri.encode(chatId) + "';}" +
                            "})();";
                    webView.evaluateJavascript(js, null);
                }
            });
        }
    }
}
