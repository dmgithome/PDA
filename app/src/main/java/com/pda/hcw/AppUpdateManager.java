package com.pda.hcw;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

import java.util.concurrent.ScheduledExecutorService;

import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;

/** 内网更新按检查、下载、确认安装分段执行。 */
public final class AppUpdateManager {
    private static final String UPDATE_BASE_PATH = "updates/pda";
    private static final String MANIFEST_FILE = "latest.json";
    private final OkHttpClient httpClient;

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

        private UpdateManifest(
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
        return NetworkConfig.getInstance(appContext).getFullApiUrl(UPDATE_BASE_PATH + "/" + file);
    }

    public enum Stage { IDLE, CHECKING, CURRENT, AVAILABLE, DOWNLOADING, READY, VERIFYING, ERROR }

    public static final class Status {
        public final Stage stage;
        @Nullable public final UpdateManifest manifest;
        public final String message;
        public final int progress;

        Status(Stage stage, @Nullable UpdateManifest manifest, String message, int progress) {
            this.stage = stage;
            this.manifest = manifest;
            this.message = message;
            this.progress = progress;
        }

        boolean busy() {
            return stage == Stage.CHECKING || stage == Stage.DOWNLOADING || stage == Stage.VERIFYING;
        }
    }

    private final MutableLiveData<Status> status = new MutableLiveData<>(
            new Status(Stage.IDLE, null, "", 0));
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private static volatile AppUpdateManager instance;
    private String checkedUrl;

    public LiveData<Status> status() { return status; }

    public String version() {
        return "v" + getCurrentVersionName() + " (" + getCurrentVersionCode() + ")";
    }

    public void startPeriodicCheck() {
        if (scheduled.compareAndSet(false, true)) {
            worker.scheduleWithFixedDelay(() -> post(this::checkForUpdate), 8, 7200, TimeUnit.SECONDS);
        }
    }

    /** 定时任务只检查签名清单。设备即使保留旧升级偏好也不会自行下载或安装。 */
    public void checkForUpdate() {
        Status before = status.getValue();
        if (before != null && before.busy()) return;
        String url = getManifestUrl();
        if (TextUtils.isEmpty(url)) {
            fail("请先设置 API 服务器地址");
            return;
        }
        status.setValue(new Status(Stage.CHECKING, before == null ? null : before.manifest, "正在检查更新…", 0));
        worker.execute(() -> {
            try {
                UpdateManifest next = fetchManifestSync(url);
                long current = getCurrentVersionCode();
                boolean newer = next.versionCode > current;
                boolean downloaded = newer && verifiedFile(next) != null;
                post(() -> {
                    if (!url.equals(getManifestUrl())) {
                        fail("服务器地址已变化，请重新检查");
                        return;
                    }
                    checkedUrl = url;
                    Stage stage = !newer ? Stage.CURRENT : downloaded ? Stage.READY : Stage.AVAILABLE;
                    status.setValue(new Status(stage, next.versionCode >= current ? next : null,
                            newer ? "" : "已是最新版本", 0));
                });
            } catch (Exception e) {
                post(() -> fail("检查更新失败，请重试。 " + e.getMessage()));
            }
        });
    }

    private void fail(String message) {
        status.setValue(new Status(Stage.ERROR, null, message, 0));
    }

    @Nullable private File verifiedFile(UpdateManifest manifest) throws Exception {
        File file = new File(getUpdatesDir(), "pda-" + manifest.versionCode + ".apk");
        if (!file.isFile() || file.length() != manifest.size || !manifest.sha256.equals(computeSha256(file))) return null;
        UpdateVerifier.verifyApk(appContext, file, manifest);
        return file;
    }

    private void verifyChoice(String url, UpdateManifest choice) throws Exception {
        if (url == null || !url.equals(getManifestUrl())) throw new IllegalStateException("服务器已切换，请重新检查");
        UpdateManifest latest = fetchManifestSync(url);
        if (!url.equals(getManifestUrl()) || latest.versionCode <= getCurrentVersionCode()
                || latest.versionCode != choice.versionCode || !latest.versionName.equals(choice.versionName)
                || !latest.sha256.equals(choice.sha256) || latest.size != choice.size || !latest.file.equals(choice.file)
                || !latest.notes.equals(choice.notes) || !latest.publishedAt.equals(choice.publishedAt)
                || latest.force != choice.force) {
            throw new SecurityException("更新已变化，请重新查看版本和说明");
        }
    }

    public void download(Status choice) {
        if (choice != status.getValue() || choice.stage != Stage.AVAILABLE || choice.manifest == null) return;
        final String url = checkedUrl;
        final UpdateManifest selected = choice.manifest;
        status.setValue(new Status(Stage.DOWNLOADING, selected, "正在连接更新服务…", 0));
        worker.execute(() -> {
            try {
                verifyChoice(url, selected);
                downloadAndVerifySync(selected, (percent, bytes, total) -> status.setValue(
                        new Status(Stage.DOWNLOADING, selected, percent == 100 ? "正在校验安装包…" : "正在下载 " + percent + "%", percent)));
                post(() -> {
                    if (!url.equals(getManifestUrl())) fail("服务器已切换，请重新检查");
                    else status.setValue(new Status(Stage.READY, selected, "", 100));
                });
            } catch (Exception e) {
                post(() -> fail("下载或校验失败。 " + e.getMessage()));
            }
        });
    }

    /** 只能从用户点击安装的回调进入。校验期间离开当前界面时不得拉起安装器。 */
    public void confirmInstall(Status choice, InstallAction action) {
        if (choice != status.getValue() || choice.stage != Stage.READY || choice.manifest == null) return;
        final String url = checkedUrl;
        status.setValue(new Status(Stage.VERIFYING, choice.manifest, "正在复核版本和签名…", 100));
        worker.execute(() -> {
            try {
                verifyChoice(url, choice.manifest);
                File apk = verifiedFile(choice.manifest);
                if (apk == null) throw new SecurityException("本地安装包已变化，请重新下载");
                post(() -> {
                    if (!url.equals(getManifestUrl())) {
                        fail("服务器已切换，请重新检查");
                        return;
                    }
                    status.setValue(choice);
                    action.openInstaller(apk);
                });
            } catch (Exception e) {
                post(() -> fail("安装已暂停。 " + e.getMessage()));
            }
        });
    }

    public interface InstallAction { void openInstaller(File verified); }
    private interface DownloadCallback { void onProgress(int percent, long downloadedBytes, long totalBytes); }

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
            JSONObject obj = UpdateVerifier.verifyManifest(body.string());
            return new UpdateManifest(
                    obj.getString("app"),
                    obj.getLong("versionCode"),
                    obj.getString("versionName"),
                    obj.getString("file"),
                    obj.getString("sha256"),
                    obj.getLong("size"),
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

        if (targetFile.isFile() && targetFile.length() == manifest.size) {
            if (manifest.sha256.equalsIgnoreCase(computeSha256(targetFile))) {
                if (callback != null) {
                    long len = targetFile.length();
                    post(() -> callback.onProgress(100, len, len));
                }
                UpdateVerifier.verifyApk(appContext, targetFile, manifest);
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
            long totalBytes = manifest.size;
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long downloaded = 0L;
            int lastPercent = -1;

            try (InputStream in = body.byteStream();
                 FileOutputStream out = new FileOutputStream(tmpFile)) {
                byte[] buffer = new byte[16 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    if (downloaded + read > manifest.size) throw new SecurityException("安装包超出清单大小");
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
            if (downloaded != manifest.size || !manifest.sha256.equals(actualSha256)) {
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
            UpdateVerifier.verifyApk(appContext, targetFile, manifest);
            return targetFile;
        }
    }

    private File getUpdatesDir() {
        File dir = new File(appContext.getFilesDir(), "updates");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IllegalStateException("无法创建应用私有更新目录");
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
