package io.github.monika_sourc.twa;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Vibrator;
import android.provider.Settings;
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
    private static final int NOTIF_PERM_REQ_CODE = 2001;
    private static final int MAX_AUTO_RETRY = 20;

    private WebView webView;
    private ValueCallback<Uri[]> fileCallback;
    private PermissionRequest pendingPermissionRequest;
    private int retryCount = 0;
    private boolean retryScheduled = false;

    private AudioManager audioManager;
    private AudioFocusRequest audioFocusRequest;
    private boolean audioFocusActive = false;
    private MediaPlayer ringtonePlayer;
    private Vibrator vibrator;

    // État d'appel courant (pour showWhenLocked conditionnel)
    private volatile boolean isCallActive = false;
    private boolean hasIncomingCallIntent = false;
    private String incomingCallId = null;
    private String incomingCallerId = null;
    private String incomingCallerName = null;

    // Évite de spammer les dialogs
    private boolean settingsDialogShownThisSession = false;
    private boolean fullScreenDialogShownThisSession = false;

    private final Handler syncHandler = new Handler(Looper.getMainLooper());
    private final Runnable syncRunnable = new Runnable() {
        @Override
        public void run() {
            injectTokenSync();
            syncHandler.postDelayed(this, 1500);
        }
    };

    // ✅ Reçoit le broadcast du service quand un appel se termine à distance (annulé, manqué, rejeté)
    private final BroadcastReceiver callEndedReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String callId = intent.getStringExtra(IncomingCallService.EXTRA_REMOTE_CALL_ID);
            if (callId != null && callId.equals(incomingCallId)) {
                isCallActive = false;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    setShowWhenLocked(false);
                    setTurnScreenOn(false);
                }
                hasIncomingCallIntent = false;
                incomingCallId = null;
                incomingCallerId = null;
                incomingCallerName = null;
            }
        }
    };

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        createNotificationChannel();
        requestNotificationPermission();
        maybeRequestFullScreenIntentPermission();

        // ⚠️ IMPORTANT : ne JAMAIS appeler setShowWhenLocked(true) ici.
        // On l'active UNIQUEMENT quand un appel est en cours (voir handleIntent).
        // Sinon la discussion s'afficherait au-dessus de l'écran verrouillé (dangereux).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(false);
            setTurnScreenOn(false);
        }

        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);

        // Enregistre le receiver pour la fin d'appel distant
        try {
            IntentFilter filter = new IntentFilter(IncomingCallService.ACTION_CALL_REMOTE_ENDED);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(callEndedReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(callEndedReceiver, filter);
            }
        } catch (Exception ignored) {}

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
                dispatchPendingIncomingCall();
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

    // ============================================================
    // DEMANDE DES PERMISSIONS — VERSION ROBUSTE
    // ============================================================
    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return;

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED) {
            return;
        }

        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        boolean hasAsked = prefs.getBoolean("asked_notif_perm", false);

        if (hasAsked) {
            boolean canAsk = ActivityCompat.shouldShowRequestPermissionRationale(
                    this, Manifest.permission.POST_NOTIFICATIONS);
            if (!canAsk) {
                // Refusée définitivement → le dialog settings sera affiché dans onResume
                return;
            }
        } else {
            prefs.edit().putBoolean("asked_notif_perm", true).apply();
        }

        ActivityCompat.requestPermissions(
                this,
                new String[]{Manifest.permission.POST_NOTIFICATIONS},
                NOTIF_PERM_REQ_CODE
        );
    }

    private void checkNotificationPermissionOnResume() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return;

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED) {
            return;
        }

        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        boolean hasAsked = prefs.getBoolean("asked_notif_perm", false);
        if (!hasAsked) return;

        boolean canAsk = ActivityCompat.shouldShowRequestPermissionRationale(
                this, Manifest.permission.POST_NOTIFICATIONS);

        if (!canAsk && !settingsDialogShownThisSession) {
            settingsDialogShownThisSession = true;
            showNotificationSettingsDialog();
        }
    }

    private void showNotificationSettingsDialog() {
        new AlertDialog.Builder(this)
                .setTitle("Notifications désactivées")
                .setMessage("Pour recevoir les appels et les messages de ZenoChat (bannière, sonnerie, vibration), autorisez les notifications dans les paramètres de l'application.")
                .setPositiveButton("Ouvrir les paramètres", (d, w) -> {
                    try {
                        Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                        i.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
                        startActivity(i);
                    } catch (Exception e) {
                        try {
                            Intent i2 = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                            i2.setData(Uri.parse("package:" + getPackageName()));
                            startActivity(i2);
                        } catch (Exception ignored) {}
                    }
                })
                .setNegativeButton("Plus tard", (d, w) -> {})
                .show();
    }

    private void maybeRequestFullScreenIntentPermission() {
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null && !nm.canUseFullScreenIntent()) {
                    if (fullScreenDialogShownThisSession) return;
                    fullScreenDialogShownThisSession = true;

                    AlertDialog.Builder b = new AlertDialog.Builder(this);
                    b.setTitle("Appels entrants");
                    b.setMessage("Pour recevoir les appels ZenoChat en plein écran quand le téléphone est verrouillé, autorisez les notifications plein écran.");
                    b.setPositiveButton("Autoriser", (d, w) -> {
                        try {
                            Intent i = new Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT);
                            i.setData(Uri.parse("package:" + getPackageName()));
                            startActivity(i);
                        } catch (Exception e) {
                            try {
                                Intent i2 = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                                i2.setData(Uri.parse("package:" + getPackageName()));
                                startActivity(i2);
                            } catch (Exception ignored) {}
                        }
                    });
                    b.setNegativeButton("Plus tard", (d, w) -> {});
                    b.setCancelable(true);
                    b.show();
                }
            } catch (Exception ignored) {}
        }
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
        if (requestCode == NOTIF_PERM_REQ_CODE) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                // Permission accordée → reset flag pour futures demandes
                SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
                prefs.edit().putBoolean("asked_notif_perm", false).apply();
            }
            // Si refusée : hasAsked reste true. Au prochain lancement → dialogue settings
        }
    }

    // ============================================================
    // CANAL MESSAGES
    // ============================================================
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

            try {
                NotificationChannel old1 = nm.getNotificationChannel("zenochat_calls");
                if (old1 != null) nm.deleteNotificationChannel("zenochat_calls");
                NotificationChannel old2 = nm.getNotificationChannel("zenochat_calls_v2");
                if (old2 != null) nm.deleteNotificationChannel("zenochat_calls_v2");
            } catch (Exception ignored) {}
        }
    }

    // ============================================================
    // NOTIFICATION DE TEST
    // ============================================================
    private void showLocalTestNotification() {
        runOnUiThread(() -> {
            createNotificationChannel();
            if (!hasNotificationPermission()) {
                requestNotificationPermission();
                Toast.makeText(MainActivity.this, "Autorisez les notifications pour ZenoChat", Toast.LENGTH_LONG).show();
                return;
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

    // ============================================================
    // FCM
    // ============================================================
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

    // ============================================================
    // MODE AUDIO APPEL
    // ============================================================
    private void enterCallAudioMode() {
        try {
            if (audioManager == null) audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (audioManager == null) return;

            audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
            audioManager.setSpeakerphoneOn(false);

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build();

                audioFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                        .setAudioAttributes(attrs)
                        .setAcceptsDelayedFocusGain(false)
                        .setOnAudioFocusChangeListener(focusChange -> {})
                        .build();

                audioManager.requestAudioFocus(audioFocusRequest);
                audioFocusActive = true;
            } else {
                //noinspection deprecation
                audioManager.requestAudioFocus(null, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT);
                audioFocusActive = true;
            }
        } catch (Exception ignored) {}
    }

    private void leaveCallAudioMode() {
        try {
            if (audioManager != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && audioFocusRequest != null && audioFocusActive) {
                    audioManager.abandonAudioFocusRequest(audioFocusRequest);
                } else if (audioFocusActive) {
                    //noinspection deprecation
                    audioManager.abandonAudioFocus(null);
                }
                audioFocusActive = false;
                audioManager.setMode(AudioManager.MODE_NORMAL);
                audioManager.setSpeakerphoneOn(false);
            }
        } catch (Exception ignored) {}
    }

    private void setSpeakerphone(boolean on) {
        try {
            if (audioManager != null) {
                audioManager.setSpeakerphoneOn(on);
            }
        } catch (Exception ignored) {}
    }

    private void stopIncomingRingtone() {
        try {
            if (ringtonePlayer != null) {
                if (ringtonePlayer.isPlaying()) ringtonePlayer.stop();
                ringtonePlayer.release();
                ringtonePlayer = null;
            }
        } catch (Exception ignored) {}

        try {
            if (vibrator != null) vibrator.cancel();
        } catch (Exception ignored) {}
    }

    // ============================================================
    // NAVIGATION / INTENT
    // ============================================================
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

    private void handleIntent(Intent intent) {
        if (intent == null) return;

        String callId = intent.getStringExtra(ZenoFirebaseMessagingService.EXTRA_CALL_ID);
        String callAction = intent.getStringExtra(ZenoFirebaseMessagingService.EXTRA_CALL_ACTION);

        if (callId != null && !callId.isEmpty() && "incoming".equals(callAction)) {
            // ✅ Appel entrant → activer showWhenLocked
            isCallActive = true;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                setShowWhenLocked(true);
                setTurnScreenOn(true);
            }
            incomingCallId = callId;
            incomingCallerId = intent.getStringExtra(ZenoFirebaseMessagingService.EXTRA_CHAT_ID);
            incomingCallerName = intent.getStringExtra(ZenoFirebaseMessagingService.EXTRA_SENDER_NAME);
            hasIncomingCallIntent = true;

            IncomingCallService.stop(MainActivity.this, incomingCallId);
            stopIncomingRingtone();
            dispatchPendingIncomingCall();
            return;
        }

        // ✅ Intent NON-appel : si aucun appel actif, désactiver showWhenLocked
        //    → la discussion ne s'affiche plus jamais sur l'écran verrouillé
        if (!isCallActive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(false);
            setTurnScreenOn(false);
        }

        String chatId = intent.getStringExtra("chat_id");
        String action = intent.getStringExtra("action");

        if ("mark_read".equals(action) && chatId != null && !chatId.isEmpty()) {
            markChatRead(chatId);
        }
    }

    private void dispatchPendingIncomingCall() {
        if (!hasIncomingCallIntent) return;
        if (webView == null) return;

        String cid = incomingCallId;
        String callerId = incomingCallerId;
        String callerName = incomingCallerName;
        if (cid == null || cid.isEmpty()) return;

        final String js = "(function(){" +
                "try{" +
                "if(window.ZenoHandleIncomingCall){" +
                "window.ZenoHandleIncomingCall(" +
                "'" + cid.replace("'", "\\'") + "'," +
                "'" + (callerId == null ? "" : callerId.replace("'", "\\'")) + "'," +
                "'" + (callerName == null ? "" : callerName.replace("'", "\\'")) + "'" +
                ");" +
                "}" +
                "}catch(e){}" +
                "})();";

        webView.evaluateJavascript(js, null);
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

        // Vérifie l'état des permissions
        checkNotificationPermissionOnResume();
        maybeRequestFullScreenIntentPermission();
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
        try { unregisterReceiver(callEndedReceiver); } catch (Exception ignored) {}

        if (incomingCallId != null && !incomingCallId.isEmpty()) {
            IncomingCallService.stop(MainActivity.this, incomingCallId);
        } else {
            IncomingCallService.stop(MainActivity.this);
        }
        stopIncomingRingtone();
        leaveCallAudioMode();
        if (webView != null) {
            webView.destroy();
        }
        super.onDestroy();
    }

    // ============================================================
    // PONT JS
    // ============================================================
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

        @JavascriptInterface
        public void startCallAudio(final String callType) {
            runOnUiThread(() -> {
                isCallActive = true;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    setShowWhenLocked(true);
                    setTurnScreenOn(true);
                }
                IncomingCallService.stop(MainActivity.this, incomingCallId);
                stopIncomingRingtone();
                enterCallAudioMode();
                if ("video".equals(callType)) {
                    setSpeakerphone(true);
                }
            });
        }

        @JavascriptInterface
        public void stopCallAudio() {
            runOnUiThread(() -> {
                isCallActive = false;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    setShowWhenLocked(false);
                    setTurnScreenOn(false);
                }
                IncomingCallService.stop(MainActivity.this, incomingCallId);
                leaveCallAudioMode();
            });
        }

        @JavascriptInterface
        public void setSpeaker(final boolean on) {
            runOnUiThread(() -> setSpeakerphone(on));
        }

        @JavascriptInterface
        public void stopIncomingRingtoneNative() {
            runOnUiThread(() -> {
                IncomingCallService.stop(MainActivity.this, incomingCallId);
                stopIncomingRingtone();
            });
        }

        @JavascriptInterface
        public void acceptIncomingCallNative() {
            runOnUiThread(() -> {
                isCallActive = true;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    setShowWhenLocked(true);
                    setTurnScreenOn(true);
                }
                IncomingCallService.stop(MainActivity.this, incomingCallId);
                stopIncomingRingtone();
                enterCallAudioMode();
                hasIncomingCallIntent = false;
            });
        }

        @JavascriptInterface
        public void rejectIncomingCallNative() {
            runOnUiThread(() -> {
                isCallActive = false;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    setShowWhenLocked(false);
                    setTurnScreenOn(false);
                }
                IncomingCallService.stop(MainActivity.this, incomingCallId);
                stopIncomingRingtone();
                leaveCallAudioMode();
                hasIncomingCallIntent = false;
                incomingCallId = null;
                incomingCallerId = null;
                incomingCallerName = null;
            });
        }
    }
}
