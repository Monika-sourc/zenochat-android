package io.github.monika_sourc.twa;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

public class IncomingCallService extends Service {

    public static final String ACTION_START_RINGING = "io.github.monika_sourc.twa.ACTION_START_RINGING";
    public static final String ACTION_STOP_RINGING = "io.github.monika_sourc.twa.ACTION_STOP_RINGING";
    public static final String ACTION_CALL_REMOTE_ENDED = "io.github.monika_sourc.twa.ACTION_CALL_REMOTE_ENDED";
    public static final String EXTRA_REMOTE_CALL_ID = "remote_call_id";

    public static final String CHANNEL_CALL_ID = "zenochat_calls_v3";
    private static final String API_BASE = "https://zenochat-api.noreplyinfo-pl.workers.dev";
    private static final String PREFS = "zenochat_prefs";

    public static final String EXTRA_CALL_ID = "call_id";
    public static final String EXTRA_CALLER_ID = "caller_id";
    public static final String EXTRA_CALLER_NAME = "caller_name";
    public static final String EXTRA_CALL_TYPE = "call_type";
    public static final String EXTRA_AVATAR_COLOR = "avatar_color";
    public static final String EXTRA_NOTIF_ID = "notif_id";

    private static final long POLL_INTERVAL_MS = 2000L;
    private static final long MAX_RING_DURATION_MS = 55000L;

    private MediaPlayer ringtonePlayer;
    private Vibrator vibrator;
    private PowerManager.WakeLock wakeLock;
    private Handler mainHandler;
    private Runnable pollRunnable;
    private Runnable timeoutRunnable;
    private boolean ringing = false;
    private int currentNotifId = 0;
    private String currentCallId = null;

    // ============================================================
    // MÉTHODES STATIQUES (appelées par MainActivity & FCM)
    // ============================================================
    public static void start(Context ctx, String callId, String callerId, String callerName,
                             String callType, String avatarColor, int notifId) {
        if (ctx == null || callId == null || callId.isEmpty()) return;
        Intent i = new Intent(ctx, IncomingCallService.class);
        i.setAction(ACTION_START_RINGING);
        i.putExtra(EXTRA_CALL_ID, callId);
        i.putExtra(EXTRA_CALLER_ID, callerId);
        i.putExtra(EXTRA_CALLER_NAME, callerName);
        i.putExtra(EXTRA_CALL_TYPE, callType);
        i.putExtra(EXTRA_AVATAR_COLOR, avatarColor);
        i.putExtra(EXTRA_NOTIF_ID, notifId);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ContextCompat.startForegroundService(ctx, i);
        } else {
            ctx.startService(i);
        }
    }

    public static void start(Context ctx, String callId, String callerId, String callerName, String callType) {
        int notifId = (callId != null && !callId.isEmpty()) ? callId.hashCode() : 1001;
        start(ctx, callId, callerId, callerName, callType, "#4f46e5", notifId);
    }

    public static void start(Context ctx, String callId, String callerName, String callType) {
        start(ctx, callId, "", callerName, callType);
    }

    public static void start(Context ctx, String callId) {
        start(ctx, callId, "", "ZenoChat", "audio");
    }

    public static void stop(Context ctx, String callId) {
        if (ctx == null) return;
        try {
            Intent i = new Intent(ctx, IncomingCallService.class);
            i.setAction(ACTION_STOP_RINGING);
            i.putExtra(EXTRA_CALL_ID, callId == null ? "" : callId);
            ctx.startService(i);
        } catch (Exception ignored) {
            try { ctx.stopService(new Intent(ctx, IncomingCallService.class)); } catch (Exception ignored2) {}
        }
    }

    public static void stop(Context ctx) {
        stop(ctx, "");
    }

    // ============================================================
    // CYCLE DE VIE
    // ============================================================
    @Override
    public void onCreate() {
        super.onCreate();
        mainHandler = new Handler(Looper.getMainLooper());
        vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        createCallChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopEverything(currentNotifId, currentCallId);
            return START_NOT_STICKY;
        }

        String action = intent.getAction();
        if (ACTION_STOP_RINGING.equals(action)) {
            stopEverything(currentNotifId, currentCallId);
            return START_NOT_STICKY;
        }

        if (ACTION_START_RINGING.equals(action)) {
            String callId = intent.getStringExtra(EXTRA_CALL_ID);
            String callerId = intent.getStringExtra(EXTRA_CALLER_ID);
            String callerName = intent.getStringExtra(EXTRA_CALLER_NAME);
            String callType = intent.getStringExtra(EXTRA_CALL_TYPE);
            String avatarColor = intent.getStringExtra(EXTRA_AVATAR_COLOR);
            int notifId = intent.getIntExtra(EXTRA_NOTIF_ID,
                    (callId != null && !callId.isEmpty()) ? callId.hashCode() : 1001);

            if (callId == null || callId.isEmpty()) {
                stopEverything(notifId, null);
                return START_NOT_STICKY;
            }

            if (currentNotifId != 0 && currentNotifId != notifId) {
                try {
                    NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                    if (nm != null) nm.cancel(currentNotifId);
                } catch (Exception ignored) {}
            }

            currentNotifId = notifId;
            currentCallId = callId;

            Notification notif = buildCallNotification(callId, callerId, callerName, callType, avatarColor, notifId);

            // ✅ Démarre en foreground avec type explicite (évite le crash Android 14+)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(notifId, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
                } else {
                    startForeground(notifId, notif);
                }
            } catch (Exception e) {
                // Fallback sans type si le constructeur refuse
                try { startForeground(notifId, notif); } catch (Exception ignored) {}
            }

            startRingtoneAndVibration();
            startPollingCallStatus(callId, notifId);

            return START_NOT_STICKY;
        }

        return START_NOT_STICKY;
    }

    // ============================================================
    // CANAL D'APPEL (IMPORTANCE_HIGH pour bannière heads-up)
    // ============================================================
    private void createCallChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;

            NotificationChannel ch = nm.getNotificationChannel(CHANNEL_CALL_ID);
            if (ch == null) {
                ch = new NotificationChannel(
                        CHANNEL_CALL_ID,
                        "Appels ZenoChat",
                        NotificationManager.IMPORTANCE_HIGH
                );
                ch.setDescription("Appels entrants ZenoChat");
                ch.enableLights(true);
                ch.setLightColor(Color.parseColor("#10B981"));
                // Son + vibration gérés en boucle par MediaPlayer/Vibrator
                ch.enableVibration(false);
                ch.setSound(null, null);
                ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
                nm.createNotificationChannel(ch);
            }

            try {
                NotificationChannel old1 = nm.getNotificationChannel("zenochat_calls");
                if (old1 != null) nm.deleteNotificationChannel("zenochat_calls");
                NotificationChannel old2 = nm.getNotificationChannel("zenochat_calls_v2");
                if (old2 != null) nm.deleteNotificationChannel("zenochat_calls_v2");
            } catch (Exception ignored) {}
        }
    }

    private Notification buildCallNotification(String callId, String callerId, String callerName,
                                                String callType, String avatarColor, int notifId) {
        Context ctx = getApplicationContext();

        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }

        // Intent "incoming" (ouvre l'écran d'appel)
        Intent fullIntent = new Intent(ctx, MainActivity.class);
        fullIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        fullIntent.putExtra(ZenoFirebaseMessagingService.EXTRA_CALL_ID, callId);
        fullIntent.putExtra(ZenoFirebaseMessagingService.EXTRA_CHAT_ID, callerId);
        fullIntent.putExtra(ZenoFirebaseMessagingService.EXTRA_SENDER_NAME, callerName);
        fullIntent.putExtra(ZenoFirebaseMessagingService.EXTRA_CALL_ACTION, "incoming");
        PendingIntent fullScreenPi = PendingIntent.getActivity(ctx, notifId, fullIntent, piFlags);

        // Intent "accept" (décroche immédiatement au clic sur Vidéo/Audio)
        Intent acceptIntent = new Intent(ctx, MainActivity.class);
        acceptIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        acceptIntent.putExtra(ZenoFirebaseMessagingService.EXTRA_CALL_ID, callId);
        acceptIntent.putExtra(ZenoFirebaseMessagingService.EXTRA_CHAT_ID, callerId);
        acceptIntent.putExtra(ZenoFirebaseMessagingService.EXTRA_SENDER_NAME, callerName);
        acceptIntent.putExtra(ZenoFirebaseMessagingService.EXTRA_CALL_ACTION, "accept");
        PendingIntent acceptPi = PendingIntent.getActivity(ctx, notifId + 3, acceptIntent, piFlags);

        // Intent "reject" (décline sans ouvrir l'app)
        Intent rejectIntent = new Intent(ctx, NotificationReplyReceiver.class);
        rejectIntent.setAction(ZenoFirebaseMessagingService.ACTION_CALL_REJECT);
        rejectIntent.putExtra(ZenoFirebaseMessagingService.EXTRA_CALL_ID, callId);
        rejectIntent.putExtra(ZenoFirebaseMessagingService.EXTRA_NOTIF_ID, notifId);
        PendingIntent rejectPi = PendingIntent.getBroadcast(ctx, notifId + 1, rejectIntent, piFlags);

        String title = (callerName != null && !callerName.isEmpty()) ? callerName : "ZenoChat";
        boolean isVideo = "video".equals(callType);
        String body = isVideo ? "📹 Appel vidéo entrant" : "📞 Appel vocal entrant";
        String acceptLabel = isVideo ? "Vidéo" : "Audio";

        Bitmap avatarBmp = buildAvatarBitmap(title, avatarColor);

        return new NotificationCompat.Builder(ctx, CHANNEL_CALL_ID)
                .setSmallIcon(R.drawable.ic_stat_zenochat)
                .setLargeIcon(avatarBmp)
                .setColor(Color.parseColor("#10B981"))
                .setContentTitle(title)
                .setContentText(body)
                .setTicker(title + " — " + body)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setAutoCancel(false)
                .setFullScreenIntent(fullScreenPi, true)
                .setContentIntent(fullScreenPi)
                .setWhen(System.currentTimeMillis())
                .setShowWhen(true)
                .addAction(R.drawable.ic_stat_zenochat, "Décliner", rejectPi)
                .addAction(R.drawable.ic_stat_zenochat, acceptLabel, acceptPi)
                .build();
    }

    private Bitmap buildAvatarBitmap(String name, String colorHex) {
        final int SIZE = 256;
        Bitmap bmp = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);

        int bgColor;
        try {
            bgColor = (colorHex != null && !colorHex.isEmpty())
                    ? Color.parseColor(colorHex)
                    : Color.parseColor("#4f46e5");
        } catch (Exception e) {
            bgColor = Color.parseColor("#4f46e5");
        }

        Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        bgPaint.setColor(bgColor);
        canvas.drawCircle(SIZE / 2f, SIZE / 2f, SIZE / 2f, bgPaint);

        String initials = computeInitials(name);
        Paint txtPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        txtPaint.setColor(Color.WHITE);
        txtPaint.setTextAlign(Paint.Align.CENTER);
        txtPaint.setTypeface(Typeface.DEFAULT_BOLD);
        txtPaint.setTextSize(SIZE * 0.42f);
        Paint.FontMetrics fm = txtPaint.getFontMetrics();
        float cy = SIZE / 2f - (fm.ascent + fm.descent) / 2f;
        canvas.drawText(initials, SIZE / 2f, cy, txtPaint);

        return bmp;
    }

    private String computeInitials(String name) {
        if (name == null || name.trim().isEmpty()) return "?";
        String[] parts = name.trim().split("\\s+");
        if (parts.length == 1) {
            String p = parts[0];
            return p.substring(0, Math.min(2, p.length())).toUpperCase();
        }
        return ("" + parts[0].charAt(0) + parts[parts.length - 1].charAt(0)).toUpperCase();
    }

    // ============================================================
    // RÉVEIL ÉCRAN + SONNERIE + VIBRATION EN BOUCLE
    // ============================================================
    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            releaseWakeLock();
            int flags = PowerManager.FULL_WAKE_LOCK
                    | PowerManager.ACQUIRE_CAUSES_WAKEUP
                    | PowerManager.ON_AFTER_RELEASE;
            wakeLock = pm.newWakeLock(flags, "ZenoChat:IncomingCallWakeLock");
            wakeLock.acquire(MAX_RING_DURATION_MS);
        } catch (Exception ignored) {}
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null) {
                if (wakeLock.isHeld()) wakeLock.release();
                wakeLock = null;
            }
        } catch (Exception ignored) {}
    }

    private void startRingtoneAndVibration() {
        stopRingtoneAndVibrationOnly();
        ringing = true;

        acquireWakeLock();

        try {
            Uri soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
            if (soundUri == null) {
                soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
            }
            ringtonePlayer = new MediaPlayer();
            ringtonePlayer.setDataSource(this, soundUri);
            ringtonePlayer.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build());
            ringtonePlayer.setLooping(true);
            ringtonePlayer.prepare();
            ringtonePlayer.start();
        } catch (Exception ignored) {}

        try {
            if (vibrator != null && vibrator.hasVibrator()) {
                long[] pattern = new long[]{0, 800, 500, 800, 500, 800};
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator.vibrate(VibrationEffect.createWaveform(pattern, 0));
                } else {
                    //noinspection deprecation
                    vibrator.vibrate(pattern, 0);
                }
            }
        } catch (Exception ignored) {}
    }

    private void stopRingtoneAndVibrationOnly() {
        ringing = false;
        releaseWakeLock();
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
    // SURVEILLANCE DE L'APPEL (arrêt si annulé / rejeté / décroché)
    // ============================================================
    private void startPollingCallStatus(String callId, int notifId) {
        if (mainHandler == null) mainHandler = new Handler(Looper.getMainLooper());

        if (pollRunnable != null) mainHandler.removeCallbacks(pollRunnable);
        if (timeoutRunnable != null) mainHandler.removeCallbacks(timeoutRunnable);

        pollRunnable = new Runnable() {
            @Override
            public void run() {
                if (!ringing) return;
                new Thread(() -> {
                    boolean shouldStop = false;
                    try {
                        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
                        String authToken = sp.getString("auth_token", null);
                        if (authToken != null && !authToken.isEmpty()) {
                            URL url = new URL(API_BASE + "/calls?id=" + Uri.encode(callId));
                            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                            conn.setRequestMethod("GET");
                            conn.setRequestProperty("Authorization", "Bearer " + authToken);
                            conn.setConnectTimeout(4000);
                            conn.setReadTimeout(4000);

                            int code = conn.getResponseCode();
                            if (code == 404 || code == 403) {
                                shouldStop = true;
                            } else if (code == 200) {
                                InputStream is = conn.getInputStream();
                                BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
                                StringBuilder sb = new StringBuilder();
                                String line;
                                while ((line = br.readLine()) != null) sb.append(line);
                                br.close();
                                conn.disconnect();

                                JSONObject root = new JSONObject(sb.toString());
                                JSONObject call = root.optJSONObject("call");
                                if (call == null) {
                                    shouldStop = true;
                                } else {
                                    String status = call.optString("status", "");
                                    if ("ended".equals(status)
                                            || "rejected".equals(status)
                                            || "missed".equals(status)
                                            || "accepted".equals(status)
                                            || "active".equals(status)) {
                                        shouldStop = true;
                                    }
                                }
                            } else {
                                conn.disconnect();
                            }
                        }
                    } catch (Exception ignored) {}

                    if (shouldStop) {
                        mainHandler.post(() -> stopEverything(notifId, callId));
                    } else if (ringing) {
                        mainHandler.postDelayed(this, POLL_INTERVAL_MS);
                    }
                }).start();
            }
        };
        mainHandler.postDelayed(pollRunnable, POLL_INTERVAL_MS);

        timeoutRunnable = () -> stopEverything(notifId, callId);
        mainHandler.postDelayed(timeoutRunnable, MAX_RING_DURATION_MS);
    }

    private void stopEverything(int notifId, String callId) {
        stopRingtoneAndVibrationOnly();
        if (mainHandler != null) {
            if (pollRunnable != null) mainHandler.removeCallbacks(pollRunnable);
            if (timeoutRunnable != null) mainHandler.removeCallbacks(timeoutRunnable);
        }

        if (callId != null && !callId.isEmpty()) {
            try {
                Intent endIntent = new Intent(ACTION_CALL_REMOTE_ENDED);
                endIntent.setPackage(getPackageName());
                endIntent.putExtra(EXTRA_REMOTE_CALL_ID, callId);
                sendBroadcast(endIntent);
            } catch (Exception ignored) {}
        }

        try {
            if (notifId != 0) {
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.cancel(notifId);
            }
        } catch (Exception ignored) {}
        stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        stopRingtoneAndVibrationOnly();
        if (mainHandler != null) {
            if (pollRunnable != null) mainHandler.removeCallbacks(pollRunnable);
            if (timeoutRunnable != null) mainHandler.removeCallbacks(timeoutRunnable);
        }
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
