package dev.dbevil.remotesms;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.PowerManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Date;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.mail.Authenticator;
import javax.mail.Message;
import javax.mail.PasswordAuthentication;
import javax.mail.Session;
import javax.mail.Transport;
import javax.mail.internet.InternetAddress;
import javax.mail.internet.MimeMessage;

final class EmailForwarder {
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();
    static final String ACTION_EMAIL_RETRY = "dev.dbevil.remotesms.EMAIL_RETRY";
    private static final String KEY_PENDING_EMAILS = "pending_email_jobs";
    private static final String KEY_SENT_EMAIL_IDS = "sent_email_ids";
    private static final int MAX_SENDS_PER_DRAIN = 3;
    private static final int MAX_SENT_EMAIL_IDS = 500;

    private EmailForwarder() {
    }

    static void forwardIncoming(Context context, SmsPayload payload, String source) {
        final Context appContext = context.getApplicationContext();
        final Config.EmailConfig config = Config.emailConfig(appContext);
        EmailJob job = EmailJob.incoming(payload, source);
        int queueDepth;
        synchronized (EmailForwarder.class) {
            if (hasSent(appContext, job.id)) {
                AppLog.add(appContext, "email", "邮件任务已去重 id=" + job.id + " reason=sent");
                return;
            }
            JSONArray queue = readQueue(appContext);
            if (containsJob(queue, job.id)) {
                AppLog.add(appContext, "email", "邮件任务已去重 id=" + job.id + " reason=queued");
                return;
            }
            queue.put(job.toJson());
            queueDepth = queue.length();
            writeQueue(appContext, queue);
        }
        AppLog.add(appContext, "email", "邮件已入队 id=" + job.id
                + " source=" + clean(source)
                + " smsReceivedAt=" + job.receivedAt
                + " queuedAt=" + job.createdAt
                + " queueDepth=" + queueDepth
                + " smtpConfigured=" + config.isConfigured());
        if (config.isConfigured()) drainPending(appContext);
    }

    static void forwardLowBattery(Context context, int level, boolean charging) {
        final Context appContext = context.getApplicationContext();
        final Config.EmailConfig config = Config.emailConfig(appContext);
        if (!config.isConfigured()) {
            return;
        }
        enqueue(appContext, EmailJob.lowBattery(level, charging));
    }

    static void drainPending(Context context) {
        final Context appContext = context.getApplicationContext();
        EXECUTOR.execute(() -> drainDue(appContext, 0));
    }

    static void onNetworkRestored(Context context) {
        final Context appContext = context.getApplicationContext();
        long restoredAt = System.currentTimeMillis();
        EXECUTOR.execute(() -> drainDue(appContext, restoredAt));
    }

    private static void enqueue(Context context, EmailJob job) {
        synchronized (EmailForwarder.class) {
            JSONArray queue = readQueue(context);
            queue.put(job.toJson());
            writeQueue(context, queue);
        }
        drainPending(context);
    }

    private static void drainDue(Context context, long restoredAt) {
        for (int attempted = 0; attempted < MAX_SENDS_PER_DRAIN; attempted++) {
            long now = System.currentTimeMillis();
            JSONArray queue = removeSentJobs(context, readQueue(context));
            long nextRetryAt = Long.MAX_VALUE;
            int index = -1;
            EmailJob selected = null;
            for (int i = 0; i < queue.length(); i++) {
                JSONObject json = queue.optJSONObject(i);
                if (json == null) continue;
                EmailJob job = EmailJob.fromJson(json);
                if (!EmailRetryPolicy.isDue(job.nextAttemptAt, job.networkFailureAt, restoredAt, now)) {
                    nextRetryAt = Math.min(nextRetryAt, job.nextAttemptAt);
                    continue;
                }
                if (selected == null || job.attempts == 0) {
                    selected = job;
                    index = i;
                    if (job.attempts == 0) break;
                }
            }
            if (selected == null) {
                if (nextRetryAt != Long.MAX_VALUE) scheduleRetry(context, nextRetryAt);
                return;
            }
            Config.EmailConfig config = Config.emailConfig(context);
            if (!config.isConfigured()) return;
            PowerManager.WakeLock wakeLock = SmsSyncService.acquireWakeLock(context, "RemoteSms:email");
            try {
                deliver(context, config, selected, index);
            } finally {
                SmsSyncService.releaseWakeLock(wakeLock);
            }
        }
        EXECUTOR.execute(() -> drainDue(context, restoredAt));
    }

    private static void deliver(Context context, Config.EmailConfig config, EmailJob job, int index) {
        Exception failure = null;
        long startedAt = System.currentTimeMillis();
        job.attempts++;
        try {
            send(config, job);
        } catch (Exception error) {
            failure = error;
            // A network change can arrive while the old SMTP socket is still timing out.
            job.networkFailureAt = EmailRetryPolicy.isNetworkFailure(error) ? startedAt : 0;
            job.nextAttemptAt = System.currentTimeMillis() + EmailRetryPolicy.nextDelayMs(job.attempts);
        }
        // Only this single worker removes jobs. Enqueues during SMTP can only append.
        synchronized (EmailForwarder.class) {
            JSONArray current = readQueue(context);
            current.remove(index);
            if (failure != null) current.put(job.toJson());
            writeQueue(context, current);
        }
        if (failure == null) markSent(context, job.id);
        long finishedAt = System.currentTimeMillis();
        AppLog.add(context, "email", (failure == null ? "邮件已发送" : "邮件发送失败，已加入重试队列")
                + " id=" + job.id
                + " source=" + clean(job.source)
                + " smsReceivedAt=" + job.receivedAt
                + " queuedAt=" + job.createdAt
                + " sendStartedAt=" + startedAt
                + " transportReturnedAt=" + finishedAt
                + " queueWaitMs=" + Math.max(0L, startedAt - job.createdAt)
                + " transportMs=" + Math.max(0L, finishedAt - startedAt)
                + " totalMs=" + (job.receivedAt > 0 ? Math.max(0L, finishedAt - job.receivedAt) : -1L)
                + " attempts=" + job.attempts
                + (failure == null ? "" : " nextRetryAt=" + job.nextAttemptAt + " error=" + errorText(failure)));
    }

    private static void send(Config.EmailConfig config, EmailJob job) throws Exception {
        final String username = config.effectiveUsername();
        Properties properties = new Properties();
        properties.put("mail.transport.protocol", "smtp");
        properties.put("mail.smtp.host", config.smtpHost);
        properties.put("mail.smtp.port", String.valueOf(config.portValue()));
        properties.put("mail.smtp.connectiontimeout", "15000");
        properties.put("mail.smtp.timeout", "20000");
        properties.put("mail.smtp.writetimeout", "20000");
        properties.put("mail.smtp.quitwait", "false");
        properties.put("mail.smtp.auth", String.valueOf(!username.isEmpty() || !config.smtpPassword.isEmpty()));
        if ("starttls".equals(config.smtpSecurity)) {
            properties.put("mail.smtp.starttls.enable", "true");
            properties.put("mail.smtp.starttls.required", "true");
        } else if ("ssl".equals(config.smtpSecurity)) {
            properties.put("mail.smtp.ssl.enable", "true");
            properties.put("mail.smtp.ssl.trust", config.smtpHost);
        }

        Session session = Session.getInstance(properties, new Authenticator() {
            @Override
            protected PasswordAuthentication getPasswordAuthentication() {
                return new PasswordAuthentication(username, config.smtpPassword);
            }
        });

        MimeMessage message = new MimeMessage(session);
        message.setFrom(new InternetAddress(config.senderEmail));
        message.setRecipient(Message.RecipientType.TO, new InternetAddress(config.recipientEmail));
        message.setSubject(job.subject, "UTF-8");
        message.setSentDate(new Date());
        message.setText(job.body, "UTF-8");

        Transport.send(message);
    }

    private static void scheduleRetry(Context context, long triggerAt) {
        try {
            AlarmManager alarm = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            if (alarm == null) return;
            Intent intent = new Intent(context, BootReceiver.class);
            intent.setAction(ACTION_EMAIL_RETRY);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
            PendingIntent pendingIntent = PendingIntent.getBroadcast(context, 8603, intent, flags);
            long at = Math.max(System.currentTimeMillis(), triggerAt);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                try {
                    alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pendingIntent);
                } catch (SecurityException denied) {
                    alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pendingIntent);
                }
            } else {
                alarm.set(AlarmManager.RTC_WAKEUP, at, pendingIntent);
            }
        } catch (Exception error) {
            AppLog.add(context, "email", "邮件重试闹钟设置失败：" + errorText(error));
        }
    }

    private static JSONArray readQueue(Context context) {
        try {
            return new JSONArray(Config.prefs(context).getString(KEY_PENDING_EMAILS, "[]"));
        } catch (Exception ignored) {
            return new JSONArray();
        }
    }

    private static void writeQueue(Context context, JSONArray queue) {
        Config.prefs(context).edit().putString(KEY_PENDING_EMAILS, queue.toString()).apply();
    }

    private static JSONArray removeSentJobs(Context context, JSONArray queue) {
        boolean changed = false;
        for (int i = queue.length() - 1; i >= 0; i--) {
            JSONObject item = queue.optJSONObject(i);
            if (item != null && hasSent(context, item.optString("id"))) {
                queue.remove(i);
                changed = true;
            }
        }
        if (changed) writeQueue(context, queue);
        return queue;
    }

    private static boolean containsJob(JSONArray queue, String id) {
        for (int i = 0; i < queue.length(); i++) {
            JSONObject item = queue.optJSONObject(i);
            if (item != null && id.equals(item.optString("id"))) return true;
        }
        return false;
    }

    private static boolean hasSent(Context context, String id) {
        try {
            JSONArray sent = new JSONArray(Config.prefs(context).getString(KEY_SENT_EMAIL_IDS, "[]"));
            for (int i = 0; i < sent.length(); i++) {
                if (id.equals(sent.optString(i))) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private static void markSent(Context context, String id) {
        if (!id.startsWith("sms:")) return;
        synchronized (EmailForwarder.class) {
            try {
                JSONArray sent = new JSONArray(Config.prefs(context).getString(KEY_SENT_EMAIL_IDS, "[]"));
                if (hasSent(context, id)) return;
                sent.put(id);
                while (sent.length() > MAX_SENT_EMAIL_IDS) sent.remove(0);
                Config.prefs(context).edit().putString(KEY_SENT_EMAIL_IDS, sent.toString()).apply();
            } catch (Exception ignored) {
            }
        }
    }

    private static String subjectForSender(String senderValue) {
        String sender = senderValue == null || senderValue.trim().isEmpty() ? "未知号码" : senderValue.trim();
        return "短信转发 - " + sender;
    }

    static String incomingJobId(SmsPayload payload) {
        return "sms:" + payload.id;
    }

    private static String errorText(Exception error) {
        Throwable cause = error.getCause();
        return error.getClass().getSimpleName() + (cause == null ? "" : "/" + cause.getClass().getSimpleName());
    }

    private static String clean(String value) {
        return value == null ? "" : value.replace('\n', ' ').replace('\r', ' ').trim();
    }

    private static final class EmailJob {
        final String id;
        final String source;
        final String sender;
        final String subject;
        final String body;
        final long receivedAt;
        final long createdAt;
        int attempts;
        long nextAttemptAt;
        long networkFailureAt;

        private EmailJob(String id, String source, String sender, String subject, String body,
                         long receivedAt, long createdAt, int attempts, long nextAttemptAt) {
            this.id = clean(id);
            this.source = clean(source);
            this.sender = clean(sender);
            this.subject = clean(subject);
            this.body = body == null ? "" : body;
            this.receivedAt = Math.max(0, receivedAt);
            this.createdAt = createdAt;
            this.attempts = Math.max(0, attempts);
            this.nextAttemptAt = Math.max(0, nextAttemptAt);
        }

        static EmailJob incoming(SmsPayload payload, String source) {
            String sender = payload.sender == null ? "" : payload.sender;
            String body = payload.body == null ? "" : payload.body;
            String id = incomingJobId(payload);
            return new EmailJob(id, source, sender, subjectForSender(sender), body,
                    payload.receivedAt, System.currentTimeMillis(), 0, 0);
        }

        static EmailJob lowBattery(int level, boolean charging) {
            String body = "设备电量低于 20%。\n\n当前电量：" + level + "%\n充电状态："
                    + (charging ? "充电中" : "未充电") + "\n时间：" + new Date();
            return new EmailJob("battery:" + System.currentTimeMillis(), "battery", "",
                    "短信接收助手电量低：" + level + "%", body, 0, System.currentTimeMillis(), 0, 0);
        }

        JSONObject toJson() {
            JSONObject json = new JSONObject();
            try {
                json.put("id", id);
                json.put("source", source);
                json.put("sender", sender);
                json.put("subject", subject);
                json.put("body", body);
                json.put("receivedAt", receivedAt);
                json.put("createdAt", createdAt);
                json.put("attempts", attempts);
                json.put("nextAttemptAt", nextAttemptAt);
                json.put("networkFailureAt", networkFailureAt);
            } catch (Exception ignored) {
            }
            return json;
        }

        static EmailJob fromJson(JSONObject json) {
            EmailJob job = new EmailJob(
                    json.optString("id", ""),
                    json.optString("source", ""),
                    json.optString("sender", ""),
                    json.optString("subject", "短信接收助手通知"),
                    json.optString("body", ""),
                    json.optLong("receivedAt", 0),
                    json.optLong("createdAt", System.currentTimeMillis()),
                    json.optInt("attempts", 0),
                    json.optLong("nextAttemptAt", 0)
            );
            job.networkFailureAt = json.optLong("networkFailureAt", 0);
            return job;
        }
    }
}
