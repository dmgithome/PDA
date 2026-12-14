package com.pda.hcw;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.widget.ProgressBar;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.FileProvider;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * PDA 纯内网自更新管理器（兼容 Android 10 ~ Android 15）
 *
 * 更新源约定：<apiBaseUrl>/updates/pda/latest.json
 * 特点：
 * - 复用 NetworkConfig 内网地址，无需额外配置；
 * - 下载到应用专属目录（getExternalFilesDir），Android 10~15 无需存储权限；
 * - 强制 SHA-256 校验，通过 FileProvider 唤起系统安装器并支持未知来源权限自动续装。
 */
public class AppUpdateManager {

    private static final String TAG = "AppUpdateManager";
    private static final String UPDATE_BASE_PATH = "updates/pda";
    private static final String MANIFEST_FILE = "latest.json";

    private static volatile AppUpdateManager instance;

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "pda-updater");
        t.setDaemon(true);
        return t;
    });
    private final OkHttpClient httpClient;
    private final AtomicBoolean taskRunning = new AtomicBoolean(false);
    private final AtomicBoolean startupChecked = new AtomicBoolean(false);

    @Nullable
    private volatile File pendingInstallApk;

    public static class UpdateManifest {
        public final String app;
        public final long versionCode;
        public final String versionName;
        public final String file;
        public final String sha256;
        public final long size;
        public final boolean force;
        public final String notes;
        public final String publishedAt;

        public UpdateManifest(
                String app,
                long versionCode,
                String versionName,
                String file,
                String sha256,
                long size,
                boolean force,
                String notes,
                String publishedAt
        ) {
            this.app = app;
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.file = file;
            this.sha256 = sha256;
            this.size = size;
            this.force = force;
            this.notes = notes;
            this.publishedAt = publishedAt;
        }
    }

    public interface CheckCallback {
        void onUpdateAvailable(@NonNull UpdateManifest manifest);
        void onUpToDate(@NonNull String currentVersionName, long currentVersionCode);
        void onError(@NonNull String message);
    }

    public interface DownloadCallback {
        void onProgress(int percent, long downloadedBytes, long totalBytes);
        void onSuccess(@NonNull File apkFile);
        void onError(@NonNull String message);
    }

    private AppUpdateManager(Context context) {
        this.appContext = context.getApplicationContext();
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(120, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .build();
    }

    public static AppUpdateManager getInstance(Context context) {
        if (instance == null) {
            synchronized (AppUpdateManager.class) {
                if (instance == null) {
                    instance = new AppUpdateManager(context);
                }
            }
        }
        return instance;
    }

    public long getCurrentVersionCode() {
        try {
            PackageInfo info = appContext.getPackageManager().getPackageInfo(appContext.getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return info.getLongVersionCode();
            }
            @SuppressWarnings("deprecation")
            long legacy = info.versionCode;
            return legacy;
        } catch (Throwable t) {
            return 1L;
        }
    }

    public String getCurrentVersionName() {
        try {
            PackageInfo info = appContext.getPackageManager().getPackageInfo(appContext.getPackageName(), 0);
            return info.versionName != null ? info.versionName : "1.0";
        } catch (Throwable t) {
            return "1.0";
        }
    }

    @Nullable
    public String getManifestUrl() {
        NetworkConfig config = NetworkConfig.getInstance(appContext);
        if (!config.isValidConfig()) {
            return null;
        }
        return config.getFullApiUrl(UPDATE_BASE_PATH + "/" + MANIFEST_FILE);
    }

    private String buildApkUrl(String file) {
        if (file.startsWith("http://") || file.startsWith("https://")) {
            return file;
        }
        String cleanFile = file.startsWith("/") ? file.substring(1) : file;
        return NetworkConfig.getInstance(appContext).getFullApiUrl(UPDATE_BASE_PATH + "/" + cleanFile);
    }

    /**
     * 进程内仅执行一次的启动静默检查（无新版本或离线时完全静默）
     */
    public void checkOnceOnStartup(@NonNull Activity activity) {
        if (!startupChecked.compareAndSet(false, true)) {
            return;
        }
        mainHandler.postDelayed(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) {
                return;
            }
            if (TextUtils.isEmpty(getManifestUrl())) {
                return;
            }
            checkAndPrompt(activity, true, null);
        }, 3000L);
    }

    /**
     * 在 Activity.onResume() 调用：如果用户刚从系统“允许安装未知应用”设置页授权返回，自动续装 APK
     */
    public void resumePendingInstallIfPermitted(@NonNull Activity activity) {
        File apk = pendingInstallApk;
        if (apk == null || !apk.exists()) {
            pendingInstallApk = null;
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O
                || activity.getPackageManager().canRequestPackageInstalls()) {
            pendingInstallApk = null;
            installApkInternal(activity, apk);
        }
    }

    /**
     * 通用检查并弹窗引导更新流程（主页静默检查与设置页手动检查共用）
     */
    public void checkAndPrompt(
            @NonNull Activity activity,
            boolean silentIfUpToDate,
            @Nullable TextView statusView
    ) {
        if (!silentIfUpToDate && statusView != null) {
            statusView.setText("正在检查内网更新...");
        }
        checkForUpdate(new CheckCallback() {
            @Override
            public void onUpdateAvailable(@NonNull UpdateManifest manifest) {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                if (statusView != null) {
                    statusView.setText("发现新版本 v" + manifest.versionName + " (code " + manifest.versionCode + ")");
                }
                showUpdateAvailableDialog(activity, manifest, statusView);
            }

            @Override
            public void onUpToDate(@NonNull String currentVersionName, long currentVersionCode) {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                if (statusView != null) {
                    statusView.setText("当前已是最新版本 v" + currentVersionName + " (code " + currentVersionCode + ")");
                }
                if (!silentIfUpToDate) {
                    Toast.makeText(activity, "当前已是最新版本", Toast.LENGTH_SHORT).show();
                }
            }

            @Override
            public void onError(@NonNull String message) {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                if (statusView != null) {
                    statusView.setText("检查失败: " + message);
                }
                if (!silentIfUpToDate) {
                    Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
                }
            }
        });
    }

    public void checkForUpdate(@NonNull CheckCallback callback) {
        String manifestUrl = getManifestUrl();
        if (TextUtils.isEmpty(manifestUrl)) {
            post(() -> callback.onError("请先配置后端 API 服务器地址"));
            return;
        }
        if (!taskRunning.compareAndSet(false, true)) {
            post(() -> callback.onError("已有更新任务正在进行，请稍候"));
            return;
        }
        executor.execute(() -> {
            try {
                UpdateManifest manifest = fetchManifestSync(manifestUrl);
                long currentCode = getCurrentVersionCode();
                String currentName = getCurrentVersionName();
                if (manifest.versionCode > currentCode) {
                    post(() -> callback.onUpdateAvailable(manifest));
                } else {
                    post(() -> callback.onUpToDate(currentName, currentCode));
                }
            } catch (Throwable t) {
                String msg = t.getMessage() != null ? t.getMessage() : "未知错误";
                Log.w(TAG, "checkForUpdate failed: " + msg);
                post(() -> callback.onError("检查更新失败: " + msg));
            } finally {
                taskRunning.set(false);
            }
        });
    }

    public void downloadApk(@NonNull UpdateManifest manifest, @NonNull DownloadCallback callback) {
        if (!taskRunning.compareAndSet(false, true)) {
            post(() -> callback.onError("已有更新任务正在进行，请稍候"));
            return;
        }
        executor.execute(() -> {
            try {
                File apk = downloadAndVerifySync(manifest, callback);
                post(() -> callback.onSuccess(apk));
            } catch (Throwable t) {
                String msg = t.getMessage() != null ? t.getMessage() : "未知错误";
                Log.w(TAG, "downloadApk failed: " + msg);
                post(() -> callback.onError("下载或校验失败: " + msg));
            } finally {
                taskRunning.set(false);
            }
        });
    }

    private void showUpdateAvailableDialog(
            @NonNull Activity activity,
            @NonNull UpdateManifest manifest,
            @Nullable TextView statusView
    ) {
        StringBuilder msg = new StringBuilder();
        msg.append("当前版本: v").append(getCurrentVersionName())
                .append(" (").append(getCurrentVersionCode()).append(")\n");
        msg.append("最新版本: v").append(manifest.versionName)
                .append(" (").append(manifest.versionCode).append(")");
        if (manifest.size > 0) {
            msg.append(String.format(Locale.US, "\n安装包大小: %.2f MB", manifest.size / (1024.0 * 1024.0)));
        }
        if (!TextUtils.isEmpty(manifest.notes)) {
            msg.append("\n\n更新说明:\n").append(manifest.notes.trim());
        }

        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle("发现新版本")
                .setMessage(msg.toString())
                .setCancelable(!manifest.force)
                .setPositiveButton("立即更新", (d, w) -> startDownloadWithDialog(activity, manifest, statusView));
        if (!manifest.force) {
            builder.setNegativeButton("稍后", null);
        }
        builder.show();
    }

    private void startDownloadWithDialog(
            @NonNull Activity activity,
            @NonNull UpdateManifest manifest,
            @Nullable TextView statusView
    ) {
        int pad = (int) (20 * activity.getResources().getDisplayMetrics().density);
        LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(pad, pad, pad, pad / 2);

        TextView progressText = new TextView(activity);
        progressText.setText("正在连接内网服务器下载安装包...");
        progressText.setTextSize(14f);

        ProgressBar progressBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setIndeterminate(true);
        LinearLayout.LayoutParams barParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
        );
        barParams.topMargin = pad / 2;
        progressBar.setLayoutParams(barParams);

        container.addView(progressText);
        container.addView(progressBar);

        AlertDialog progressDialog = new AlertDialog.Builder(activity)
                .setTitle("正在下载 v" + manifest.versionName)
                .setView(container)
                .setCancelable(false)
                .create();
        progressDialog.show();

        downloadApk(manifest, new DownloadCallback() {
            @Override
            public void onProgress(int percent, long downloadedBytes, long totalBytes) {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                progressBar.setIndeterminate(false);
                progressBar.setProgress(percent);
                progressText.setText(String.format(
                        Locale.US,
                        "已下载 %d%% (%.2f / %.2f MB)",
                        percent,
                        downloadedBytes / (1024.0 * 1024.0),
                        totalBytes / (1024.0 * 1024.0)
                ));
            }

            @Override
            public void onSuccess(@NonNull File apkFile) {
                if (progressDialog.isShowing()) {
                    try { progressDialog.dismiss(); } catch (Throwable ignored) {}
                }
                if (activity.isFinishing() || activity.isDestroyed()) return;
                if (statusView != null) {
                    statusView.setText("安装包已校验完成，准备安装");
                }
                requestInstall(activity, apkFile);
            }

            @Override
            public void onError(@NonNull String message) {
                if (progressDialog.isShowing()) {
                    try { progressDialog.dismiss(); } catch (Throwable ignored) {}
                }
                if (activity.isFinishing() || activity.isDestroyed()) return;
                if (statusView != null) {
                    statusView.setText(message);
                }
                Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
            }
        });
    }

    public void requestInstall(@NonNull Activity activity, @NonNull File apkFile) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !activity.getPackageManager().canRequestPackageInstalls()) {
            pendingInstallApk = apkFile;
            new AlertDialog.Builder(activity)
                    .setTitle("需要开启安装权限")
                    .setMessage("Android 10+ 首次应用内升级需开启「允许安装未知应用」权限。\n\n请在打开的页面中勾选允许后返回，系统将自动继续安装。")
                    .setPositiveButton("去开启", (d, w) -> {
                        Intent intent = new Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + activity.getPackageName())
                        );
                        activity.startActivity(intent);
                    })
                    .setNegativeButton("取消", (d, w) -> pendingInstallApk = null)
                    .show();
            return;
        }
        installApkInternal(activity, apkFile);
    }

    private void installApkInternal(@NonNull Activity activity, @NonNull File apkFile) {
        try {
            Uri apkUri = FileProvider.getUriForFile(
                    activity,
                    activity.getPackageName() + ".fileprovider",
                    apkFile
            );
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(apkUri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to launch system installer", t);
            Toast.makeText(activity, "拉起安装界面失败: " + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private UpdateManifest fetchManifestSync(String manifestUrl) throws Exception {
        String urlWithTs = manifestUrl + (manifestUrl.contains("?") ? "&" : "?") + "t=" + System.currentTimeMillis();
        Request request = new Request.Builder()
                .url(urlWithTs)
                .header("Cache-Control", "no-cache")
                .get()
                .build();

        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new IllegalStateException("HTTP " + response.code());
            }
            ResponseBody body = response.body();
            if (body == null) {
                throw new IllegalStateException("更新清单为空");
            }
            JSONObject obj = new JSONObject(body.string());
            long versionCode = obj.optLong("versionCode", 0L);
            String versionName = obj.optString("versionName", "").trim();
            String file = obj.optString("file", "").trim();
            if (versionCode <= 0L || TextUtils.isEmpty(file)) {
                throw new IllegalStateException("latest.json 缺少有效的 versionCode 或 file 字段");
            }
            return new UpdateManifest(
                    obj.optString("app", "pda"),
                    versionCode,
                    TextUtils.isEmpty(versionName) ? String.valueOf(versionCode) : versionName,
                    file,
                    obj.optString("sha256", "").trim().toLowerCase(Locale.US),
                    obj.optLong("size", -1L),
                    obj.optBoolean("force", false),
                    obj.optString("notes", ""),
                    obj.optString("publishedAt", "")
            );
        }
    }

    private File downloadAndVerifySync(
            @NonNull UpdateManifest manifest,
            @Nullable DownloadCallback callback
    ) throws Exception {
        File updatesDir = getUpdatesDir();
        cleanupTempFiles(updatesDir);

        File tmpFile = new File(updatesDir, "pda-" + manifest.versionCode + ".apk.tmp");
        File targetFile = new File(updatesDir, "pda-" + manifest.versionCode + ".apk");

        if (targetFile.exists() && !TextUtils.isEmpty(manifest.sha256)) {
            if (manifest.sha256.equalsIgnoreCase(computeSha256(targetFile))) {
                if (callback != null) {
                    long len = targetFile.length();
                    post(() -> callback.onProgress(100, len, len));
                }
                return targetFile;
            }
            //noinspection ResultOfMethodCallIgnored
            targetFile.delete();
        }

        String apkUrl = buildApkUrl(manifest.file);
        Request request = new Request.Builder()
                .url(apkUrl)
                .header("Cache-Control", "no-cache")
                .get()
                .build();

        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new IllegalStateException("下载失败 HTTP " + response.code());
            }
            ResponseBody body = response.body();
            if (body == null) {
                throw new IllegalStateException("下载响应体为空");
            }
            long totalBytes = body.contentLength() > 0 ? body.contentLength() : manifest.size;
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long downloaded = 0L;
            int lastPercent = -1;

            try (InputStream in = body.byteStream();
                 FileOutputStream out = new FileOutputStream(tmpFile)) {
                byte[] buffer = new byte[16 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                    digest.update(buffer, 0, read);
                    downloaded += read;
                    if (callback != null && totalBytes > 0) {
                        int percent = (int) Math.min(100L, (downloaded * 100L) / totalBytes);
                        if (percent != lastPercent) {
                            lastPercent = percent;
                            final long d = downloaded;
                            final long t = totalBytes;
                            final int p = percent;
                            post(() -> callback.onProgress(p, d, t));
                        }
                    }
                }
                out.flush();
            }

            String actualSha256 = toHex(digest.digest());
            if (!TextUtils.isEmpty(manifest.sha256) && !manifest.sha256.equalsIgnoreCase(actualSha256)) {
                //noinspection ResultOfMethodCallIgnored
                tmpFile.delete();
                throw new IllegalStateException("APK SHA-256 校验失败，已丢弃损坏文件");
            }

            // 清理更旧版本的缓存 APK，节省手持机空间
            File[] oldFiles = updatesDir.listFiles();
            if (oldFiles != null) {
                for (File f : oldFiles) {
                    if (f.isFile() && f.getName().endsWith(".apk") && !f.getName().equals(targetFile.getName())) {
                        //noinspection ResultOfMethodCallIgnored
                        f.delete();
                    }
                }
            }

            if (targetFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                targetFile.delete();
            }
            if (!tmpFile.renameTo(targetFile)) {
                throw new IllegalStateException("无法保存更新安装包");
            }
            return targetFile;
        }
    }

    private File getUpdatesDir() {
        File dir = appContext.getExternalFilesDir("updates");
        if (dir == null) {
            dir = new File(appContext.getFilesDir(), "updates");
        }
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    private void cleanupTempFiles(File updatesDir) {
        File[] files = updatesDir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isFile() && f.getName().endsWith(".tmp")) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    private static String computeSha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                digest.update(buf, 0, n);
            }
        }
        return toHex(digest.digest());
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b));
        }
        return sb.toString();
    }

    private void post(Runnable r) {
        mainHandler.post(r);
    }
}
