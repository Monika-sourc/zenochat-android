package io.github.monika_sourc.twa;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.media.RingtoneManager;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;
import androidx.core.app.RemoteInput;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

import java.util.Map;

public class ZenoFirebaseMessagingService extends FirebaseMessagingService {

    public static final String CHANNEL_ID = "zenochat_messages_v2";
    public static final String KEY_REPLY = "zc_direct_reply";
    public static final String ACTION_REPLY = "io.github.monika_sourc.twa.ACTION_REPLY";
    public static final String ACTION_MARK_READ = "io.github.monika_sourc.twa.ACTION_MARK_READ";
    public static final String EXTRA_CHAT_ID = "chat_id";
    public static final String EXTRA_SENDER_NAME = "sender_name";
    public static final String EXTRA_NOTIF_ID = "notif_id";

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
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
                channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
                channel.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION), null);
                nm.createNotificationChannel(channel);
            }
        }
    }

    @Override
    public void onMessageReceived(@NonNull RemoteMessage remoteMessage) {
        super.onMessageReceived(remoteMessage);
        createNotificationChannel();

        Map<String, String> data = remoteMessage.getData();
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
            int mutableFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                mutableFlags |= PendingIntent.FLAG_MUTABLE;
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                mutableFlags |= PendingIntent.FLAG_IMMUTABLE;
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
                    ctx,
                    notifId + 1,
                    replyIntent,
                    mutableFlags
            );

            NotificationCompat.Action replyAction = new NotificationCompat.Action.Builder(
                    R.drawable.ic_stat_zenochat,
                    "Répondre",
                    replyPending
            )
                    .addRemoteInput(remoteInput)
                    .setAllowGeneratedReplies(true)
                    .build();

            Intent readIntent = new Intent(ctx, NotificationReplyReceiver.class);
            readIntent.setAction(ACTION_MARK_READ);
            readIntent.putExtra(EXTRA_CHAT_ID, chatId);
            readIntent.putExtra(EXTRA_NOTIF_ID, notifId);

            PendingIntent readPending = PendingIntent.getBroadcast(
                    ctx,
                    notifId + 2,
                    readIntent,
                    immutableFlags
            );

            NotificationCompat.Action readAction = new NotificationCompat.Action.Builder(
                    R.drawable.ic_stat_zenochat,
                    "Marquer comme lu",
                    readPending
            ).build();

            builder.addAction(replyAction);
            builder.addAction(readAction);
        }

        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(notifId, builder.build());
        }
    }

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
