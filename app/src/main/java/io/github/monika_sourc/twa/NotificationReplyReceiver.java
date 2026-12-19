package io.github.monika_sourc.twa;

import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;

import androidx.core.app.RemoteInput;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

public class NotificationReplyReceiver extends BroadcastReceiver {

    private static final String API_BASE = "https://zenochat-api.noreplyinfo-pl.workers.dev";
    private static final String PREFS = "zenochat_prefs";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;

        String action = intent.getAction();
        String chatId = intent.getStringExtra(ZenoFirebaseMessagingService.EXTRA_CHAT_ID);
        int notifId = intent.getIntExtra(ZenoFirebaseMessagingService.EXTRA_NOTIF_ID, 0);

        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null && notifId != 0) {
            nm.cancel(notifId);
        }

        if (chatId == null || chatId.isEmpty()) return;

        SharedPreferences sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String authToken = sp.getString("auth_token", null);
        if (authToken == null || authToken.isEmpty()) return;

        final PendingResult pendingResult = goAsync();

        if (ZenoFirebaseMessagingService.ACTION_REPLY.equals(action)) {
            CharSequence replyCharSeq = getReplyText(intent);
            String replyText = replyCharSeq != null ? replyCharSeq.toString().trim() : "";
            if (replyText.isEmpty()) {
                pendingResult.finish();
                return;
            }

            new Thread(() -> {
                try {
                    URL url = new URL(API_BASE + "/messages");
                    HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                    conn.setRequestMethod("POST");
                    conn.setRequestProperty("Content-Type", "application/json");
                    conn.setRequestProperty("Authorization", "Bearer " + authToken);
                    conn.setDoOutput(true);

                    JSONObject body = new JSONObject();
                    body.put("toUserId", chatId);
                    body.put("content", replyText);

                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                    }

                    conn.getResponseCode();
                    conn.disconnect();
                } catch (Exception ignored) {
                } finally {
                    pendingResult.finish();
                }
            }).start();

        } else if (ZenoFirebaseMessagingService.ACTION_MARK_READ.equals(action)) {
            new Thread(() -> {
                try {
                    URL url = new URL(API_BASE + "/messages?with=" + Uri.encode(chatId));
                    HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                    conn.setRequestMethod("GET");
                    conn.setRequestProperty("Authorization", "Bearer " + authToken);
                    conn.getResponseCode();
                    conn.disconnect();
                } catch (Exception ignored) {
                } finally {
                    pendingResult.finish();
                }
            }).start();
        } else {
            pendingResult.finish();
        }
    }

    private CharSequence getReplyText(Intent intent) {
        android.os.Bundle results = RemoteInput.getResultsFromIntent(intent);
        if (results != null) {
            return results.getCharSequence(ZenoFirebaseMessagingService.KEY_REPLY);
        }
        return null;
    }
}
