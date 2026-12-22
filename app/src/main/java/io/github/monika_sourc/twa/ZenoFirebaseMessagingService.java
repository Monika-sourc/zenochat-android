package io.github.monika_sourc.twa;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;
import androidx.core.app.RemoteInput;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

import java.util.Map;

public class ZenoFirebaseMessagingService extends FirebaseMessagingService {

    public static final String CHANNEL_ID = "zenochat_messages";
    // ✅ v2 : nouveau channel ID pour forcer Android à recréer le canal avec sonnerie + vibration
    public static final String CHANNEL_CALL_ID = "zenochat_calls_v2";
    public static final String KEY_REPLY = "zc_direct_reply";
    public static final String ACTION_REPLY = "io.github.monika_sourc.twa.ACTION_REPLY";
    public static final String ACTION_MARK_READ = "io.github.monika_sourc.twa.ACTION_MARK_READ";
    public static final String ACTION_CALL_REJECT = "io.github.monika_sourc.twa.ACTION_CALL_REJECT";
    public static final String EXTRA_CHAT_ID = "chat_id";
    public static final String EXTRA_SENDER_NAME = "sender_name";
    public static final String EXTRA_NOTIF_ID = "notif_id";
    public static final String EXTRA_CALL_ID = "call_id";
    public static final String EXTRA_CALL_ACTION = "call_action";

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannels();
    }

    // ============================================================
    // CANAUX DE NOTIFICATION
    // ============================================================
    private void createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;

            // ===== Canal messages =====
            NotificationChannel msgCh = nm.getNotificationChannel(CHANNEL_ID);
            if (msgCh == null) {
                msgCh = new NotificationChannel(
                        CHANNEL_ID,
                        "Messages ZenoChat",
                        NotificationManager.IMPORTANCE_HIGH
                );
                msgCh.setDescription("Notifications des nouveaux messages ZenoChat");
                msgCh.enableLights(true);
                msgCh.setLightColor(Color.parseColor("#4F46E5"));
                msgCh.enableVibration(true);
                msgCh.setVibrationPattern(new long[]{0, 400, 200, 400});
                msgCh.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
                msgCh.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION), null);
                nm.createNotificationChannel(msgCh);
            }

            // ===== Canal appels v2 : sonnerie système + vibration =====
            NotificationChannel callCh = nm.getNotificationChannel(CHANNEL_CALL_ID);
            if (callCh == null) {
                callCh = new NotificationChannel(
                        CHANNEL_CALL_ID,
                        "Appels ZenoChat",
                        NotificationManager.IMPORTANCE_HIGH
                );
                callCh.setDescription("Appels entrants ZenoChat");
                callCh.enableLights(true);
                callCh.setLightColor(Color.parseColor("#10B981"));
                callCh.enableVibration(true);
                callCh.setVibrationPattern(new long[]{0, 800, 500, 800, 500, 800});
                callCh.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);

                // Sonnerie système + AudioAttributes RINGTONE
                Uri ringtone = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
                if (ringtone == null) {
                    ringtone = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
                }
                AudioAttributes callAudioAttrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build();
                callCh.setSound(ringtone, callAudioAttrs);

                nm.createNotificationChannel(callCh);
            }

            // Nettoyage de l'ancien canal silencieux (inoffensif)
            try {
                NotificationChannel old = nm.getNotificationChannel("zenochat_calls");
                if (old != null) nm.deleteNotificationChannel("zenochat_calls");
            } catch (Exception ignored) {}
        }
    }

    // ============================================================
    // RÉCEPTION D'UN MESSAGE FCM — ROUTAGE ULTRA-ROBUSTE
    // ============================================================
    @Override
    public void onMessageReceived(@NonNull RemoteMessage remoteMessage) {
        super.onMessageReceived(remoteMessage);
        createNotificationChannels();

        Map<String, String> data = remoteMessage.getData();

        String type = data.get("type");
        String callId = data.get("callId");
        String action = data.get("action");
        String callerName = data.get("callerName");
        String callType = data.get("callType");

        // ✅ FIX v5 : routage ULTRA-ROBUSTE — 4 critères au lieu d'1 seul.
        //    Si N'IMPORTE LEQUEL est présent → c'est un appel.
        //    Impossible que l'appel soit pris pour un message.
        boolean isCall = "call".equals(type)
                || (callId != null && !callId.isEmpty())
                || "incoming".equals(action)
                || (callerName != null && !callerName.isEmpty()
                        && callType != null && !callType.isEmpty());

        if (isCall) {
            handleIncomingCall(data);
            return;
        }

        handleMessageNotification(remoteMessage, data);
    }

    // ============================================================
    // APPEL ENTRANT — style WhatsApp (bannière + sonnerie + vibration)
    // ============================================================
    private void handleIncomingCall(Map<String, String> data) {
        String callId = data.get("callId");
        String callerId = data.get("callerId");
        String callerName = data.get("callerName");
        String callType = data.get("callType");
        String avatarColor = data.get("avatarColor");

        if (callId == null || callId.isEmpty()) return;

        int notifId = callId.hashCode();
        Context ctx = getApplicationContext();

        // Intent principal (ouvre l'écran d'appel en plein écran)
        Intent fullIntent = new Intent(ctx, MainActivity.class);
        fullIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        fullIntent.putExtra(EXTRA_CALL_ID, callId);
        fullIntent.putExtra(EXTRA_CHAT_ID, callerId);
        fullIntent.putExtra(EXTRA_SENDER_NAME, callerName);
        fullIntent.putExtra(EXTRA_CALL_ACTION, "incoming");

        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent fullScreenPi = PendingIntent.getActivity(ctx, notifId, fullIntent, piFlags);

        // Bouton "Décliner"
        Intent rejectIntent = new Intent(ctx, NotificationReplyReceiver.class);
        rejectIntent.setAction(ACTION_CALL_REJECT);
        rejectIntent.putExtra(EXTRA_CALL_ID, callId);
        rejectIntent.putExtra(EXTRA_NOTIF_ID, notifId);
        PendingIntent rejectPi = PendingIntent.getBroadcast(ctx, notifId + 1, rejectIntent, piFlags);

        String title = (callerName != null && !callerName.isEmpty()) ? callerName : "ZenoChat";
        boolean isVideo = "video".equals(callType);
        String body = isVideo ? "📹 Appel vidéo entrant" : "📞 Appel vocal entrant";
        String acceptLabel = isVideo ? "Vidéo" : "Audio";

        // Avatar circulaire avec initiales
        Bitmap avatarBmp = buildAvatarBitmap(title, avatarColor);

        // Sonnerie + vibration explicites (compat Android 7 + 8+)
        Uri soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
        if (soundUri == null) {
            soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
        }
        long[] vibratePattern = new long[]{0, 800, 500, 800, 500, 800};

        NotificationCompat.Builder builder = new NotificationCompat.Builder(ctx, CHANNEL_CALL_ID)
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
                .setFullScreenIntent(fullScreenPi, true)   // plein écran si verrouillé, bannière sinon
                .setContentIntent(fullScreenPi)
                .setWhen(System.currentTimeMillis())
                .setShowWhen(true)
                .setSound(soundUri)                         // compat Android 7
                .setVibrate(vibratePattern)                 // compat Android 7
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .addAction(R.drawable.ic_stat_zenochat, "Décliner", rejectPi)
                .addAction(R.drawable.ic_stat_zenochat, acceptLabel, fullScreenPi);

        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(notifId, builder.build());
        }
    }

    // ============================================================
    // AVATAR CIRCULAIRE AVEC INITIALES
    // ============================================================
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
    // NOTIFICATIONS MESSAGES (inchangées)
    // ============================================================
    private void handleMessageNotification(RemoteMessage remoteMessage, Map<String, String> data) {
        String chatId = data.get("chatId");
        String senderName = data.get("senderName");
        String title = data.get("title");
        String body = data.get("body");

        if (remoteMessage.getNotification() != null) {
            if (title == null || title.isEmpty()) title = remoteMessage.getNotification().getTitle();
            if (body == null || body.isEmpty()) body = remoteMessage.getNotification().getBody();
        }

        if (title == null || title.isEmpty()) {
            title = (senderName != null && !senderName.isEmpty()) ? senderName : "ZenoChat";
        }
        if (body == null || body.isEmpty()) {
            body = "Nouveau message";
        }

        int notifId = (chatId != null && !chatId.isEmpty())
                ? chatId.hashCode()
                : (int) (System.currentTimeMillis() & 0x7FFFFFFF);

        Context ctx = getApplicationContext();

        Intent openIntent = new Intent(ctx, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        if (chatId != null) openIntent.putExtra(EXTRA_CHAT_ID, chatId);

        int immutableFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            immutableFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent contentIntent = PendingIntent.getActivity(ctx, notifId, openIntent, immutableFlags);

        NotificationCompat.Builder builder = new NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_zenochat)
                .setColor(Color.parseColor("#4F46E5"))
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setAutoCancel(true)
                .setWhen(System.currentTimeMillis())
                .setShowWhen(true)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION))
                .setVibrate(new long[]{0, 400, 200, 400})
                .setContentIntent(contentIntent);

        if (chatId != null && !chatId.isEmpty()) {
            int replyFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                replyFlags |= PendingIntent.FLAG_MUTABLE;
            }

            RemoteInput remoteInput = new RemoteInput.Builder(KEY_REPLY)
                    .setLabel("Répondre...")
                    .build();

            Intent replyIntent = new Intent(ctx, NotificationReplyReceiver.class);
            replyIntent.setAction(ACTION_REPLY);
            replyIntent.putExtra(EXTRA_CHAT_ID, chatId);
            replyIntent.putExtra(EXTRA_SENDER_NAME, senderName);
            replyIntent.putExtra(EXTRA_NOTIF_ID, notifId);

            PendingIntent replyPending = PendingIntent.getBroadcast(
                    ctx, notifId + 1, replyIntent, replyFlags
            );

            NotificationCompat.Action replyAction = new NotificationCompat.Action.Builder(
                    R.drawable.ic_stat_zenochat, "Répondre", replyPending
            )
                    .addRemoteInput(remoteInput)
                    .setAllowGeneratedReplies(true)
                    .build();

            Intent readIntent = new Intent(ctx, NotificationReplyReceiver.class);
            readIntent.setAction(ACTION_MARK_READ);
            readIntent.putExtra(EXTRA_CHAT_ID, chatId);
            readIntent.putExtra(EXTRA_NOTIF_ID, notifId);

            PendingIntent readPending = PendingIntent.getBroadcast(
                    ctx, notifId + 2, readIntent, immutableFlags
            );

            NotificationCompat.Action readAction = new NotificationCompat.Action.Builder(
                    R.drawable.ic_stat_zenochat, "Marquer comme lu", readPending
            ).build();

            builder.addAction(replyAction);
            builder.addAction(readAction);
        }

        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(notifId, builder.build());
        }
    }

    // ============================================================
    // NOUVEAU TOKEN FCM
    // ============================================================
    @Override
    public void onNewToken(@NonNull String token) {
        super.onNewToken(token);
        getSharedPreferences("zenochat_prefs", MODE_PRIVATE)
                .edit()
                .putString("fcm_token", token)
                .apply();

        String auth = getSharedPreferences("zenochat_prefs", MODE_PRIVATE)
                .getString("auth_token", null);

        if (auth != null && !auth.isEmpty()) {
            final String fcmToken = token;
            new Thread(() -> {
                try {
                    java.net.URL url = new java.net.URL("https://zenochat-api.noreplyinfo-pl.workers.dev/push/subscribe");
                    java.net.HttpURLConnection conn = (java.net.HttpURLConnection) url.openConnection();
                    conn.setRequestMethod("POST");
                    conn.setRequestProperty("Content-Type", "application/json");
                    conn.setRequestProperty("Authorization", "Bearer " + auth);
                    conn.setDoOutput(true);

                    org.json.JSONObject body = new org.json.JSONObject();
                    body.put("fcmToken", fcmToken);

                    try (java.io.OutputStream os = conn.getOutputStream()) {
                        os.write(body.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    }
                    conn.getResponseCode();
                    conn.disconnect();
                } catch (Exception ignored) {}
            }).start();
        }
    }
}
