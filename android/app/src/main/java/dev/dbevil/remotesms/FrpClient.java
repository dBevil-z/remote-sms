package dev.dbevil.remotesms;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

final class FrpClient {
    private static final String ASSET_ARM64 = "bin/frpc-arm64-v8a";
    private static final String FALLBACK_DNS = "114.114.114.114";
    private static final String[] FALLBACK_DNS_SERVERS = {
            "114.114.114.114",
            "223.5.5.5",
            "8.8.8.8",
            "1.1.1.1"
    };
    private static final long NETWORK_REFRESH_DELAY_MS = 1_000L;
    private static final int LOCAL_PORT = 8787;
    private static final String LOG_TAG = "frp";

    private static FrpClient instance;

    private final Context context;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "remote-sms-frp-scheduler");
        thread.setDaemon(true);
        return thread;
    });
    private Process process;
    private ConnectivityManager.NetworkCallback networkCallback;
    private ScheduledFuture<?> pendingExitRetry;
    private ScheduledFuture<?> pendingNetworkRefresh;
    private ScheduledFuture<?> pendingHealthCheck;
    private boolean stopRequested;
    private int consecutiveExitFailures;
    private int consecutivePublicFailures;
    private String lastTransientErrorKey = "";
    private long lastTransientLogAt;
    private Network activeNetwork;
    private Boolean networkValidated;
    private String systemDnsServer = FALLBACK_DNS;
    private String activeSignature = "";
    private String activeProxyName = "";
    private String activeDnsServer = "";
    private String forcedDnsServer = "";
    private String activeServerAddr = "";
    private int activeServerPort;
    private int activeRemotePort;
    private long lastStartAt;
    private long lastConnectedAt;
    private long lastExitAt;
    private long lastPublicFailureRecoverAt;
    private int lastExitCode = Integer.MIN_VALUE;
    private String lastError = "";
    private String lastInfo = "未启动";
    private String binaryPath = "";

    private FrpClient(Context context) {
        this.context = context.getApplicationContext();
        registerNetworkMonitoring();
    }

    static synchronized boolean ensureRunning(Context context) {
        if (instance == null) instance = new FrpClient(context);
        instance.ensureRunningInternal();
        return FrpRuntimeSupport.isProcessAlive(instance.process);
    }

    static synchronized void restart(Context context, String reason) {
        if (instance == null) instance = new FrpClient(context);
        AppLog.add(context, LOG_TAG, "请求重启 frp：" + safeText(reason));
        instance.forcedDnsServer = "";
        instance.stopInternal("准备重启");
        instance.ensureRunningInternal();
    }

    static synchronized void recoverFromPublicFailure(Context context, String error) {
        if (instance == null) instance = new FrpClient(context);
        instance.recoverFromPublicFailureInternal(error);
    }

    static synchronized void clearPublicFailures() {
        if (instance != null) instance.consecutivePublicFailures = 0;
    }

    static synchronized void stop(Context context, String reason) {
        if (instance == null) return;
        instance.stopInternal(reason);
    }

    static synchronized JSONObject snapshot(Context context) throws Exception {
        if (instance == null) instance = new FrpClient(context);
        return instance.snapshotInternal();
    }

    private void ensureRunningInternal() {
        Network network = currentNetwork();
        String dns = pickSystemDnsServer(network);
        boolean firstCheck = networkValidated == null;
        boolean validated = isValidated(network);
        boolean networkChanged = network != null && !network.equals(activeNetwork);
        boolean becameOffline = network == null && (firstCheck || activeNetwork != null);
        if (networkChanged || (validated && Boolean.FALSE.equals(networkValidated))) {
            EmailForwarder.onNetworkRestored(context);
        }
        boolean refresh = FrpRuntimeSupport.shouldRestartForNetwork(systemDnsServer, dns,
                network != null, networkChanged);
        activeNetwork = network;
        networkValidated = validated;
        systemDnsServer = dns;
        if (refresh) forcedDnsServer = "";

        RuntimeConfig runtime = desiredConfig();
        if (!runtime.enabled) {
            stopInternal(runtime.message);
            return;
        }
        if (network == null) {
            consecutivePublicFailures = 0;
            lastInfo = "等待网络恢复";
            if (becameOffline) AppLog.add(context, LOG_TAG, "网络不可用，frp 等待自动恢复");
            return;
        }
        if (FrpRuntimeSupport.isProcessAlive(process)) {
            if (!refresh && runtime.signature.equals(activeSignature)) return;
            stopInternal(refresh ? "网络或 DNS 已变化" : "配置已变更");
        }
        try {
            File binary = ensureBinary();
            File configFile = writeRuntimeConfig(binary.getParentFile(), runtime);
            List<String> command = new ArrayList<>();
            command.add(binary.getAbsolutePath());
            command.add("-c");
            command.add(configFile.getAbsolutePath());

            ProcessBuilder builder = new ProcessBuilder(command);
            builder.directory(binary.getParentFile());
            builder.redirectErrorStream(true);
            stopRequested = false;
            cancelExitRetry();
            process = builder.start();
            activeSignature = runtime.signature;
            activeProxyName = runtime.proxyName;
            activeDnsServer = runtime.dnsServer;
            activeServerAddr = runtime.serverAddr;
            activeServerPort = runtime.serverPort;
            activeRemotePort = runtime.remotePort;
            lastStartAt = System.currentTimeMillis();
            consecutivePublicFailures = 0;
            lastInfo = "frp 隧道启动中";
            lastError = "";
            AppLog.add(context, LOG_TAG, networkChanged && !firstCheck
                    ? "启动 frp 隧道，网络已恢复或切换" : "启动 frp 隧道");
            startLogReader(process);
            startExitWatcher(process);
        } catch (Exception error) {
            lastError = compactError(error);
            lastInfo = "frp 隧道启动失败";
            AppLog.add(context, LOG_TAG, "frp 启动失败：" + lastError);
        }
    }

    private void stopInternal(String reason) {
        stopRequested = true;
        cancelExitRetry();
        if (process == null) {
            activeSignature = "";
            activeProxyName = "";
            return;
        }
        Process current = process;
        process = null;
        activeSignature = "";
        activeProxyName = "";
        lastInfo = "frp 隧道已停止";
        AppLog.add(context, LOG_TAG, "停止 frp 隧道：" + safeText(reason));
        try {
            current.destroy();
        } catch (Exception ignored) {
        }
    }

    private void startLogReader(Process current) {
        Thread reader = new Thread(() -> {
            try (BufferedReader bufferedReader = new BufferedReader(new InputStreamReader(
                    current.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = bufferedReader.readLine()) != null) {
                    String clean = sanitizeLine(line);
                    if (clean.isEmpty()) continue;
                    boolean writeLog = true;
                    synchronized (FrpClient.class) {
                        if (current != process) return;
                        lastInfo = clean;
                        boolean proxyReady = clean.contains("start proxy success");
                        if (proxyReady || clean.contains("login to server success")) {
                            lastConnectedAt = System.currentTimeMillis();
                            consecutivePublicFailures = 0;
                            lastError = "";
                            lastInfo = proxyReady ? "frp 已连接，隧道运行中" : "frp 已登录，等待代理启动";
                            clearTransientLogState();
                            if (proxyReady) {
                                consecutiveExitFailures = 0;
                                requestFollowUpHealthCheck(current);
                            }
                        } else if (isErrorLine(clean)) {
                            lastError = clean;
                            if (FrpRuntimeSupport.isTransientNetworkError(clean)) {
                                String key = FrpRuntimeSupport.transientErrorKey(clean);
                                long now = System.currentTimeMillis();
                                writeLog = FrpRuntimeSupport.shouldLogTransient(
                                        key, lastTransientErrorKey, lastTransientLogAt, now
                                );
                                if (writeLog) {
                                    lastTransientErrorKey = key;
                                    lastTransientLogAt = now;
                                }
                            }
                        }
                    }
                    if (writeLog) AppLog.add(context, LOG_TAG, clean);
                }
            } catch (Exception error) {
                synchronized (FrpClient.class) {
                    if (current == process) {
                        lastError = compactError(error);
                        lastInfo = "读取 frp 日志失败";
                    }
                }
            }
        }, "remote-sms-frp-log");
        reader.setDaemon(true);
        reader.start();
    }

    private void startExitWatcher(Process current) {
        Thread waiter = new Thread(() -> {
            int exitCode = Integer.MIN_VALUE;
            try {
                exitCode = current.waitFor();
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
            synchronized (FrpClient.class) {
                if (current != process) return;
                process = null;
                lastExitAt = System.currentTimeMillis();
                lastExitCode = exitCode;
                if (exitCode != Integer.MIN_VALUE) {
                    lastInfo = "frp 进程退出";
                    if (lastError.isEmpty()) lastError = "frp 进程退出 code=" + exitCode;
                    AppLog.add(context, LOG_TAG, "frp 进程退出 code=" + exitCode);
                }
                if (!stopRequested && desiredConfig().enabled) scheduleExitRetry(consecutiveExitFailures++);
            }
        }, "remote-sms-frp-exit");
        waiter.setDaemon(true);
        waiter.start();
    }

    private JSONObject snapshotInternal() throws Exception {
        RuntimeConfig runtime = desiredConfig();
        JSONObject json = new JSONObject();
        json.put("supported", supportsCurrentAbi());
        json.put("enabled", runtime.enabled);
        json.put("running", FrpRuntimeSupport.isProcessAlive(process));
        json.put("serverAddr", runtime.serverAddr);
        json.put("serverPort", runtime.serverPort > 0 ? runtime.serverPort : JSONObject.NULL);
        json.put("remotePort", runtime.remotePort > 0 ? runtime.remotePort : JSONObject.NULL);
        json.put("proxyName", activeProxyName.isEmpty() ? runtime.proxyName : activeProxyName);
        json.put("dnsServer", activeDnsServer.isEmpty() ? runtime.dnsServer : activeDnsServer);
        json.put("binaryPath", binaryPath.isEmpty() ? JSONObject.NULL : binaryPath);
        json.put("lastStartAt", lastStartAt > 0 ? lastStartAt : JSONObject.NULL);
        json.put("lastConnectedAt", lastConnectedAt > 0 ? lastConnectedAt : JSONObject.NULL);
        json.put("lastExitAt", lastExitAt > 0 ? lastExitAt : JSONObject.NULL);
        json.put("lastExitCode", lastExitCode == Integer.MIN_VALUE ? JSONObject.NULL : lastExitCode);
        json.put("lastError", lastError);
        json.put("lastInfo", lastInfo);
        json.put("publicUrl", runtime.publicUrl);
        json.put("message", runtime.message);
        return json;
    }

    private RuntimeConfig desiredConfig() {
        Config.FrpConfig frp = Config.frpConfig(context);
        String serverAddr = clean(frp.serverAddr);
        String publicUrl = clean(frp.publicUrl);
        if (serverAddr.isEmpty()) serverAddr = hostFromUrl(publicUrl);
        int serverPort = parseInt(frp.serverPort, 7000);
        int remotePort = parseInt(frp.remotePort, portFromUrl(publicUrl));
        if (!supportsCurrentAbi()) {
            return RuntimeConfig.disabled(publicUrl, "当前设备架构暂不支持内置 frpc");
        }
        if (serverAddr.isEmpty()) return RuntimeConfig.disabled(publicUrl, "未配置 frp 服务器地址");
        if (serverPort <= 0) return RuntimeConfig.disabled(publicUrl, "frp 服务端口无效");
        if (remotePort <= 0) return RuntimeConfig.disabled(publicUrl, "frp 远端端口无效");
        String resolvedPublicUrl = publicUrl.isEmpty() ? "http://" + serverAddr + ":" + remotePort : publicUrl;
        String dnsServer = forcedDnsServer.isEmpty() ? systemDnsServer : forcedDnsServer;
        String proxyName = "remote_sms_" + Integer.toHexString(Config.deviceId(context).hashCode()).replace("-", "x");
        String signature = serverAddr + ":" + serverPort + "|" + remotePort + "|" + frp.authToken + "|" + dnsServer;
        return RuntimeConfig.enabled(resolvedPublicUrl, serverAddr, serverPort, remotePort, frp.authToken, dnsServer, proxyName, signature);
    }

    private File ensureBinary() throws Exception {
        String assetName = assetName();
        if (assetName.isEmpty()) throw new IllegalStateException("没有找到匹配设备架构的 frpc 二进制");
        File dir = new File(context.getFilesDir(), "frp");
        if (!dir.exists() && !dir.mkdirs()) throw new IllegalStateException("无法创建 frp 目录");
        File binary = new File(dir, "frpc");
        if (!binary.exists() || binary.length() == 0) {
            try (InputStream input = context.getAssets().open(assetName);
                 FileOutputStream output = new FileOutputStream(binary)) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    output.write(buffer, 0, count);
                }
            }
        }
        if (!binary.setExecutable(true, true)) {
            throw new IllegalStateException("无法赋予 frpc 执行权限");
        }
        binaryPath = binary.getAbsolutePath();
        return binary;
    }

    private File writeRuntimeConfig(File directory, RuntimeConfig runtime) throws Exception {
        File target = new File(directory, "frpc.toml");
        File temporary = new File(directory, "frpc.toml.tmp");
        String content = FrpRuntimeSupport.toml(
                runtime.serverAddr,
                runtime.serverPort,
                runtime.remotePort,
                runtime.authToken,
                runtime.dnsServer,
                runtime.proxyName,
                LOCAL_PORT
        );
        try (FileOutputStream output = new FileOutputStream(temporary, false)) {
            output.write(content.getBytes(StandardCharsets.UTF_8));
            output.getFD().sync();
        }
        if (target.exists() && !target.delete()) {
            throw new IllegalStateException("无法更新 frpc 配置文件");
        }
        if (!temporary.renameTo(target)) {
            throw new IllegalStateException("无法启用新的 frpc 配置文件");
        }
        target.setReadable(false, false);
        target.setWritable(false, false);
        target.setReadable(true, true);
        target.setWritable(true, true);
        return target;
    }

    private void registerNetworkMonitoring() {
        try {
            ConnectivityManager manager = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (manager == null) return;
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    scheduleNetworkRefresh();
                }

                @Override
                public void onLost(Network network) {
                    scheduleNetworkRefresh();
                }

                @Override
                public void onCapabilitiesChanged(Network network, NetworkCapabilities capabilities) {
                    synchronized (FrpClient.class) {
                        if (network.equals(activeNetwork) && networkValidated != null
                                && networkValidated != capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                            scheduleNetworkRefresh();
                        }
                    }
                }

                @Override
                public void onLinkPropertiesChanged(Network network, LinkProperties linkProperties) {
                    scheduleNetworkRefresh();
                }
            };
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                manager.registerDefaultNetworkCallback(networkCallback);
            } else {
                NetworkRequest request = new NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build();
                manager.registerNetworkCallback(request, networkCallback);
            }
        } catch (Exception error) {
            AppLog.add(context, LOG_TAG, "注册网络变化监听失败：" + compactError(error));
        }
    }

    private void scheduleNetworkRefresh() {
        synchronized (FrpClient.class) {
            if (pendingNetworkRefresh != null) pendingNetworkRefresh.cancel(false);
            pendingNetworkRefresh = scheduler.schedule(() -> {
                synchronized (FrpClient.class) {
                    if (instance != FrpClient.this) return;
                    pendingNetworkRefresh = null;
                    ensureRunningInternal();
                }
            }, NETWORK_REFRESH_DELAY_MS, TimeUnit.MILLISECONDS);
        }
    }

    private void recoverFromPublicFailureInternal(String error) {
        Network network = currentNetwork();
        if (network == null || !network.equals(activeNetwork) || !FrpRuntimeSupport.isRecoverablePublicCheckError(error)) {
            consecutivePublicFailures = 0;
            return;
        }
        long now = System.currentTimeMillis();
        if (!FrpRuntimeSupport.shouldRecoverPublicFailure(++consecutivePublicFailures,
                now - Math.max(lastStartAt, lastConnectedAt), now - lastPublicFailureRecoverAt)) return;
        RuntimeConfig runtime = desiredConfig();
        if (!runtime.enabled) return;
        if (FrpRuntimeSupport.isDnsError(error) || FrpRuntimeSupport.isDnsError(lastError)) {
            forcedDnsServer = FrpRuntimeSupport.nextDnsAfterFailure(
                    runtime.dnsServer, systemDnsServer, FALLBACK_DNS_SERVERS
            );
        }
        lastPublicFailureRecoverAt = now;
        AppLog.add(context, LOG_TAG, "公网入口连续检测失败，重启 frp 隧道");
        stopInternal("公网入口连续检测失败");
        ensureRunningInternal();
    }

    private Network currentNetwork() {
        try {
            ConnectivityManager manager = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (manager == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null;
            // Android 8 can report a working default VPN without NET_CAPABILITY_INTERNET.
            return manager.getActiveNetwork();
        } catch (Exception ignored) {
            return null;
        }
    }

    private boolean isValidated(Network network) {
        if (network == null) return false;
        try {
            ConnectivityManager manager = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkCapabilities caps = manager == null ? null : manager.getNetworkCapabilities(network);
            return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        } catch (Exception ignored) {
            return false;
        }
    }

    private void scheduleExitRetry(int failureCount) {
        cancelExitRetry();
        long delayMs = FrpRuntimeSupport.retryDelayMs(failureCount);
        pendingExitRetry = scheduler.schedule(() -> {
            synchronized (FrpClient.class) {
                if (instance != FrpClient.this || stopRequested) return;
                pendingExitRetry = null;
                AppLog.add(context, LOG_TAG, "frp 进程退出后自动重连，等待 " + (delayMs / 1000) + " 秒");
                ensureRunningInternal();
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    private void cancelExitRetry() {
        if (pendingExitRetry == null) return;
        pendingExitRetry.cancel(false);
        pendingExitRetry = null;
    }

    private void clearTransientLogState() {
        lastTransientErrorKey = "";
        lastTransientLogAt = 0;
    }

    private boolean supportsCurrentAbi() {
        return !assetName().isEmpty();
    }

    private String assetName() {
        String[] abis = Build.SUPPORTED_ABIS;
        if (abis == null) return "";
        for (String abi : abis) {
            if ("arm64-v8a".equals(abi)) return ASSET_ARM64;
        }
        return "";
    }

    private String pickSystemDnsServer(Network network) {
        try {
            ConnectivityManager manager = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (manager != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                LinkProperties linkProperties = network == null ? null : manager.getLinkProperties(network);
                if (linkProperties != null) {
                    for (InetAddress dns : linkProperties.getDnsServers()) {
                        if (dns instanceof Inet4Address && !dns.isLoopbackAddress()) {
                            return dns.getHostAddress();
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return FALLBACK_DNS;
    }

    private String hostFromUrl(String value) {
        try {
            if (value == null || value.trim().isEmpty()) return "";
            URI uri = URI.create(value.trim());
            return clean(uri.getHost());
        } catch (Exception ignored) {
            return "";
        }
    }

    private int portFromUrl(String value) {
        try {
            if (value == null || value.trim().isEmpty()) return 0;
            URI uri = URI.create(value.trim());
            return uri.getPort();
        } catch (Exception ignored) {
            return 0;
        }
    }

    private int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(clean(value));
        } catch (Exception ignored) {
            return fallback;
        }
    }

    private String sanitizeLine(String line) {
        if (line == null) return "";
        return line.replaceAll("\\u001B\\[[;\\d]*m", "").trim();
    }

    private boolean isErrorLine(String line) {
        String lower = line.toLowerCase(Locale.US);
        return lower.contains(" error")
                || lower.contains("failed")
                || lower.contains("refused")
                || lower.contains("timeout")
                || lower.contains("closed");
    }

    private String compactError(Exception error) {
        String detail = error.getMessage();
        return error.getClass().getSimpleName() + (detail == null || detail.trim().isEmpty() ? "" : ": " + detail.trim());
    }

    private void requestFollowUpHealthCheck(Process current) {
        if (pendingHealthCheck != null) pendingHealthCheck.cancel(false);
        pendingHealthCheck = scheduler.schedule(() -> {
            synchronized (FrpClient.class) {
                if (current != process || !FrpRuntimeSupport.isProcessAlive(current)) return;
            }
            try {
                SmsSyncService.requestHealthCheck(context);
            } catch (RuntimeException error) {
                AppLog.add(context, LOG_TAG, "连接后请求巡检失败：" + compactError(error));
            }
        }, 1200L, TimeUnit.MILLISECONDS);
    }

    private static String clean(String value) {
        return value == null ? "" : value.trim();
    }

    private static String safeText(String value) {
        String text = clean(value);
        return text.isEmpty() ? "未说明原因" : text;
    }

    private static final class RuntimeConfig {
        final boolean enabled;
        final String publicUrl;
        final String serverAddr;
        final int serverPort;
        final int remotePort;
        final String authToken;
        final String dnsServer;
        final String proxyName;
        final String signature;
        final String message;

        private RuntimeConfig(boolean enabled, String publicUrl, String serverAddr, int serverPort, int remotePort,
                              String authToken, String dnsServer, String proxyName, String signature, String message) {
            this.enabled = enabled;
            this.publicUrl = publicUrl == null ? "" : publicUrl;
            this.serverAddr = serverAddr == null ? "" : serverAddr;
            this.serverPort = serverPort;
            this.remotePort = remotePort;
            this.authToken = authToken == null ? "" : authToken;
            this.dnsServer = dnsServer == null ? FALLBACK_DNS : dnsServer;
            this.proxyName = proxyName == null ? "remote_sms" : proxyName;
            this.signature = signature == null ? "" : signature;
            this.message = message == null ? "" : message;
        }

        static RuntimeConfig enabled(String publicUrl, String serverAddr, int serverPort, int remotePort,
                                     String authToken, String dnsServer, String proxyName, String signature) {
            return new RuntimeConfig(true, publicUrl, serverAddr, serverPort, remotePort,
                    authToken, dnsServer, proxyName, signature, "已配置");
        }

        static RuntimeConfig disabled(String publicUrl, String message) {
            return new RuntimeConfig(false, publicUrl, "", 0, 0, "", FALLBACK_DNS, "remote_sms", "", message);
        }
    }
}
