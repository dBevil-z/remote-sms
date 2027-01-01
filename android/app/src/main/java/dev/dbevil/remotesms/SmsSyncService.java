package dev.dbevil.remotesms;

import android.Manifest;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Telephony;
import android.util.Log;

import org.json.JSONObject;

import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class SmsSyncService extends Service {
    private static final String TAG = "RemoteSms";
    private static final String CHANNEL_ID = "remote_sms_sync";
    private static final int NOTIFICATION_ID = 8601;
    private static final String KEY_LOW_BATTERY_ALERT_ACTIVE = "low_battery_alert_active";
    static final String ACTION_WATCHDOG = "dev.dbevil.remotesms.WATCHDOG";
    static final String ACTION_SMS_RECEIVED_CHECK = "dev.dbevil.remotesms.SMS_RECEIVED_CHECK";
    static final String ACTION_FORCE_WATCHDOG = "dev.dbevil.remotesms.FORCE_WATCHDOG";
    private static volatile long serviceStartedAt;
    private static volatile long lastWatchdogAt;
    private static volatile boolean lastWatchdogImmediate;
    private static volatile Boolean networkConnectedState;
    private static volatile Boolean localWebReachable;
    private static volatile Boolean publicReachable;
    private static volatile long lastLocalCheckAt;
    private static volatile long lastPublicCheckAt;
    private static volatile long lastPublicOkAt;
    private static volatile String localWebError = "";
    private static volatile String publicError = "";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService watchdogExecutor = Executors.newSingleThreadExecutor();
    private boolean watchdogRunning;
    private boolean checkAgain;
    private PowerManager.WakeLock tunnelWakeLock;
    private WifiManager.WifiLock wifiLock;
    private final Runnable checkTunnel = () -> requestWatchdog(true);
    private Boolean lastNetworkOk;
    private Boolean lastLocalWebOk;
    private Boolean lastFrpOk;
    private boolean frpMissingLogged;
    private long lastFrpCheckAt;

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            requestWatchdog(false);
            syncRecentInbox();
            handler.postDelayed(this, ServicePowerPolicy.POLL_INTERVAL_MS);
        }
    };

    static void start(Context context) {
        Intent intent = new Intent(context, SmsSyncService.class);
        start(context, intent);
    }

    static void startAfterSms(Context context) {
        Intent intent = new Intent(context, SmsSyncService.class);
        intent.setAction(ACTION_SMS_RECEIVED_CHECK);
        start(context, intent);
    }

    static void requestHealthCheck(Context context) {
        Intent intent = new Intent(context, SmsSyncService.class);
        intent.setAction(ACTION_FORCE_WATCHDOG);
        start(context, intent);
    }

    private static void start(Context context, Intent intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
        scheduleWatchdog(context);
    }

    static void scheduleWatchdog(Context context) {
        Context app = context.getApplicationContext();
        AlarmManager alarm = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
        if (alarm == null) return;
        PendingIntent pendingIntent = watchdogIntent(app);
        long triggerAt = System.currentTimeMillis() + ServicePowerPolicy.WATCHDOG_INTERVAL_MS;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent);
            } catch (SecurityException denied) {
                alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent);
            }
        } else {
            alarm.set(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent);
        }
    }

    private static PendingIntent watchdogIntent(Context context) {
        Intent intent = new Intent(context, BootReceiver.class);
        intent.setAction(ACTION_WATCHDOG);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
        return PendingIntent.getBroadcast(context, 8602, intent, flags);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        startForeground(NOTIFICATION_ID, notification());
        EmbeddedHttpServer.start(this);
        scheduleWatchdog(this);
        serviceStartedAt = System.currentTimeMillis();
        AppLog.add(this, "service", "短信服务启动，Web 端口 8787");
        handler.postDelayed(poll, ServicePowerPolicy.POLL_INTERVAL_MS);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        scheduleWatchdog(this);
        String action = intent == null ? "" : intent.getAction();
        boolean fromSms = ACTION_SMS_RECEIVED_CHECK.equals(action);
        boolean forceWatchdog = ACTION_FORCE_WATCHDOG.equals(action);
        if (fromSms) {
            AppLog.add(this, "watchdog", "收到短信后触发服务健康检查");
        }
        requestWatchdog(fromSms || forceWatchdog);
        if (!fromSms && !forceWatchdog) {
            syncRecentInbox();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        updateTunnelLocks(false);
        scheduleWatchdog(this);
        AppLog.add(this, "service", "短信服务销毁，等待系统自动拉起");
        watchdogExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private Notification notification() {
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "短信接收服务",
                    NotificationManager.IMPORTANCE_LOW
            );
            manager.createNotificationChannel(channel);
        }

        Intent activity = new Intent(this, MainActivity.class);
        PendingIntent pendingIntent = PendingIntent.getActivity(
                this,
                0,
                activity,
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0
        );

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

        return builder
                .setSmallIcon(R.drawable.ic_stat_sms)
                .setContentTitle("短信接收助手正在运行")
                .setContentText("正在监听短信并提供网页访问")
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .build();
    }

    private void requestWatchdog(boolean immediate) {
        if (watchdogExecutor.isShutdown()) return;
        if (watchdogRunning) {
            checkAgain |= immediate;
            return;
        }
        boolean tunnelRunning = FrpClient.ensureRunning(this);
        updateTunnelLocks(tunnelRunning);
        watchdogRunning = true;
        watchdogExecutor.execute(new Runnable() {
            @Override
            public void run() {
                PowerManager.WakeLock wakeLock = acquireWakeLock(SmsSyncService.this, "RemoteSms:watchdog");
                try {
                    runWatchdog(immediate, tunnelRunning);
                } finally {
                    releaseWakeLock(wakeLock);
                    handler.post(() -> {
                        watchdogRunning = false;
                        if (checkAgain) {
                            checkAgain = false;
                            requestWatchdog(true);
                        }
                    });
                }
            }
        });
    }

    private void runWatchdog(boolean immediate, boolean tunnelRunning) {
        EmbeddedHttpServer.start(this);
        lastWatchdogAt = System.currentTimeMillis();
        lastWatchdogImmediate = immediate;
        EmailForwarder.drainPending(this);
        checkBatteryAlert();
        boolean networkOk = isNetworkConnected();
        networkConnectedState = networkOk;
        if (lastNetworkOk == null || lastNetworkOk != networkOk) {
            AppLog.add(this, "watchdog", networkOk ? "网络已连接" : "网络不可用，frp 入口可能无法访问");
            lastNetworkOk = networkOk;
        }

        CheckResult localResult = checkHttpWithRetries("http://127.0.0.1:8787/health", 1500, 3, 350);
        boolean localWebOk = localResult.ok;
        if (!localWebOk) {
            AppLog.add(this, "watchdog", "本机 Web 健康检查失败，尝试重启 8787 服务");
            EmbeddedHttpServer.restart(this);
            localResult = checkHttpWithRetries("http://127.0.0.1:8787/health", 1800, 3, 500);
            localWebOk = localResult.ok;
        }
        lastLocalCheckAt = System.currentTimeMillis();
        localWebReachable = localWebOk;
        localWebError = localWebOk ? "" : localResult.error;
        if (lastLocalWebOk == null || lastLocalWebOk != localWebOk) {
            AppLog.add(this, "watchdog", localWebOk ? "本机 Web 服务正常" : "本机 Web 服务仍不可用");
            lastLocalWebOk = localWebOk;
        }

        long now = System.currentTimeMillis();
        if (!networkOk || !localWebOk) {
            publicReachable = false;
            publicError = networkOk ? "本机 Web 服务异常" : "网络不可用";
            FrpClient.clearPublicFailures();
            if (tunnelRunning) scheduleTunnelCheck(false);
        } else if (immediate || now - lastFrpCheckAt >= ServicePowerPolicy.FRP_CHECK_INTERVAL_MS) {
            lastFrpCheckAt = now;
            checkFrpEntry(tunnelRunning);
        }
    }

    private void checkFrpEntry(boolean tunnelRunning) {
        handler.removeCallbacks(checkTunnel);
        Config.FrpConfig frp = Config.frpConfig(this);
        if (frp.publicUrl.isEmpty()) {
            if (!frpMissingLogged) {
                AppLog.add(this, "frp", "未配置公网入口，无法检测远程访问是否正常");
                frpMissingLogged = true;
            }
            lastFrpOk = null;
            publicReachable = null;
            publicError = "";
            FrpClient.clearPublicFailures();
            return;
        }
        frpMissingLogged = false;
        String healthUrl = healthUrl(frp.publicUrl);
        CheckResult result = checkHttpResult(healthUrl, 4500);
        if (!result.ok && FrpRuntimeSupport.isRecoverablePublicCheckError(result.error)) {
            sleep(1000);
            result = checkHttpResult(healthUrl, 4500);
        }
        boolean ok = result.ok;
        lastPublicCheckAt = System.currentTimeMillis();
        publicReachable = ok;
        publicError = ok ? "" : result.error;
        if (ok) {
            lastPublicOkAt = lastPublicCheckAt;
            FrpClient.clearPublicFailures();
        } else {
            FrpClient.recoverFromPublicFailure(this, result.error);
        }
        if (tunnelRunning) {
            scheduleTunnelCheck(!ok && !Boolean.FALSE.equals(lastFrpOk)
                    && FrpRuntimeSupport.isRecoverablePublicCheckError(result.error));
        }
        if (lastFrpOk == null || lastFrpOk != ok) {
            AppLog.add(this, "frp", ok
                    ? "公网入口可访问" : "公网入口检测失败，远程可能连不上");
            lastFrpOk = ok;
        }
    }

    private void scheduleTunnelCheck(boolean recheck) {
        if (watchdogExecutor.isShutdown()) return;
        handler.removeCallbacks(checkTunnel);
        handler.postDelayed(checkTunnel, recheck
                ? ServicePowerPolicy.TUNNEL_RECHECK_MS : ServicePowerPolicy.TUNNEL_CHECK_MS);
    }

    private boolean isNetworkConnected() {
        try {
            ConnectivityManager manager = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            NetworkInfo info = manager == null ? null : manager.getActiveNetworkInfo();
            return info != null && info.isConnected();
        } catch (Exception ignored) {
            return false;
        }
    }

    private void checkBatteryAlert() {
        BatterySnapshot battery = BatterySnapshot.read(this);
        if (battery.level < 0) return;
        boolean alertActive = Config.prefs(this).getBoolean(KEY_LOW_BATTERY_ALERT_ACTIVE, false);
        if (EmailRetryPolicy.shouldSendLowBatteryAlert(battery.level, battery.charging, alertActive)) {
            Config.prefs(this).edit().putBoolean(KEY_LOW_BATTERY_ALERT_ACTIVE, true).apply();
            AppLog.add(this, "battery", "电量低于 20%，已加入邮件提醒队列 level=" + battery.level);
            EmailForwarder.forwardLowBattery(this, battery.level, battery.charging);
        } else if (alertActive && EmailRetryPolicy.shouldResetLowBatteryAlert(battery.level, battery.charging)) {
            Config.prefs(this).edit().putBoolean(KEY_LOW_BATTERY_ALERT_ACTIVE, false).apply();
            AppLog.add(this, "battery", "低电量提醒状态已重置 level=" + battery.level
                    + " charging=" + battery.charging);
        }
    }

    private void updateTunnelLocks(boolean running) {
        if (!running) {
            releaseWakeLock(tunnelWakeLock);
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
            return;
        }
        // Power saving is the default. Keep a short CPU window for checks and retries,
        // and only hold Wi-Fi continuously when the user explicitly chooses online mode.
        try {
            if (Config.powerSaving(this)) {
                releaseWakeLock(tunnelWakeLock);
                if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
                return;
            }
            if (tunnelWakeLock == null) {
                PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
                tunnelWakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RemoteSms:tunnel");
                tunnelWakeLock.setReferenceCounted(false);
            }
            tunnelWakeLock.acquire(ServicePowerPolicy.CONTINUOUS_TUNNEL_WAKE_LOCK_TIMEOUT_MS);
            if (wifiLock == null) {
                WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                if (wifi != null) wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL, "RemoteSms:wifi");
            }
            if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
        } catch (Exception error) {
            AppLog.add(this, "service", "隧道保活失败：" + error);
        }
    }

    static PowerManager.WakeLock acquireWakeLock(Context context, String tag) {
        try {
            PowerManager powerManager = (PowerManager) context.getSystemService(POWER_SERVICE);
            if (powerManager == null) return null;
            PowerManager.WakeLock wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag);
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire(ServicePowerPolicy.WATCHDOG_WAKE_LOCK_TIMEOUT_MS);
            return wakeLock;
        } catch (Exception error) {
            AppLog.add(context, "watchdog", "短时唤醒锁获取失败：" + error);
            return null;
        }
    }

    static void releaseWakeLock(PowerManager.WakeLock wakeLock) {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) {
        }
    }

    static JSONObject stateSnapshot() throws Exception {
        JSONObject json = new JSONObject();
        json.put("serviceStartedAt", serviceStartedAt > 0 ? serviceStartedAt : JSONObject.NULL);
        json.put("lastWatchdogAt", lastWatchdogAt > 0 ? lastWatchdogAt : JSONObject.NULL);
        json.put("lastWatchdogImmediate", lastWatchdogImmediate);
        json.put("networkConnected", networkConnectedState == null ? JSONObject.NULL : networkConnectedState);
        json.put("localWebReachable", localWebReachable == null ? JSONObject.NULL : localWebReachable);
        json.put("publicReachable", publicReachable == null ? JSONObject.NULL : publicReachable);
        json.put("lastLocalCheckAt", lastLocalCheckAt > 0 ? lastLocalCheckAt : JSONObject.NULL);
        json.put("lastPublicCheckAt", lastPublicCheckAt > 0 ? lastPublicCheckAt : JSONObject.NULL);
        json.put("lastPublicOkAt", lastPublicOkAt > 0 ? lastPublicOkAt : JSONObject.NULL);
        json.put("localWebError", localWebError == null ? "" : localWebError);
        json.put("publicError", publicError == null ? "" : publicError);
        return json;
    }

    private CheckResult checkHttpResult(String url, int timeoutMs) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setConnectTimeout(timeoutMs);
            connection.setReadTimeout(timeoutMs);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("Connection", "close");
            int status = connection.getResponseCode();
            return status >= 200 && status < 300
                    ? CheckResult.ok()
                    : CheckResult.fail("HTTP " + status);
        } catch (Exception error) {
            Log.w(TAG, "health check failed: " + error.getClass().getSimpleName());
            return CheckResult.fail(describeError(error));
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private CheckResult checkHttpWithRetries(String url, int timeoutMs, int attempts, long delayMs) {
        CheckResult last = CheckResult.fail("未开始检测");
        for (int i = 0; i < attempts; i++) {
            last = checkHttpResult(url, timeoutMs);
            if (last.ok) return last;
            sleep(delayMs);
        }
        return last;
    }

    private String describeError(Exception error) {
        String name = error.getClass().getSimpleName();
        String detail = error.getMessage();
        if (detail == null || detail.trim().isEmpty()) return name;
        String compact = detail.replace('\n', ' ').replace('\r', ' ').trim();
        return name + ": " + compact;
    }

    private void sleep(long delayMs) {
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    private String healthUrl(String publicUrl) {
        String trimmed = publicUrl.trim();
        int query = trimmed.indexOf('?');
        if (query >= 0) trimmed = trimmed.substring(0, query);
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed + "/health";
    }

    private void syncRecentInbox() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
            return;
        }

        long lastDate = Config.prefs(this).getLong(Config.KEY_LAST_SMS_DATE, 0);
        Uri uri = Telephony.Sms.Inbox.CONTENT_URI;
        String[] projection = {
                Telephony.Sms._ID,
                Telephony.Sms.ADDRESS,
                Telephony.Sms.BODY,
                Telephony.Sms.DATE
        };
        String selection = lastDate > 0 ? Telephony.Sms.DATE + " > ?" : null;
        String[] args = lastDate > 0 ? new String[]{String.valueOf(lastDate)} : null;
        String sort = Telephony.Sms.DATE + " ASC";
        long newest = lastDate;

        try (Cursor cursor = getContentResolver().query(uri, projection, selection, args, sort)) {
            if (cursor == null) return;
            int senderIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.ADDRESS);
            int bodyIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.BODY);
            int dateIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.DATE);

            while (cursor.moveToNext()) {
                String sender = cursor.getString(senderIndex);
                String body = cursor.getString(bodyIndex);
                long date = cursor.getLong(dateIndex);
                if (date > newest) newest = date;
                SmsPayload payload = new SmsPayload(sender, body, date, -1);
                LocalMessageStore.add(this, payload);
                EmailForwarder.forwardIncoming(this, payload, "sync");
            }
        } catch (Exception error) {
            Log.w(TAG, "inbox backfill failed", error);
            AppLog.add(this, "sync", "收件箱同步失败：" + error);
            return;
        }

        if (newest > lastDate) {
            Config.prefs(this).edit().putLong(Config.KEY_LAST_SMS_DATE, newest).apply();
            AppLog.add(this, "sync", "收件箱同步完成，最新时间 " + newest);
        }
    }

    private static final class CheckResult {
        final boolean ok;
        final String error;

        private CheckResult(boolean ok, String error) {
            this.ok = ok;
            this.error = error == null ? "" : error;
        }

        static CheckResult ok() {
            return new CheckResult(true, "");
        }

        static CheckResult fail(String error) {
            return new CheckResult(false, error);
        }
    }

    private static final class BatterySnapshot {
        final int level;
        final boolean charging;

        private BatterySnapshot(int level, boolean charging) {
            this.level = level;
            this.charging = charging;
        }

        static BatterySnapshot read(Context context) {
            Intent battery = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            int rawLevel = battery == null ? -1 : battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = battery == null ? -1 : battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
            int status = battery == null ? -1 : battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            int percent = rawLevel >= 0 && scale > 0 ? Math.round(rawLevel * 100f / scale) : -1;
            boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL;
            return new BatterySnapshot(percent, charging);
        }
    }
}
