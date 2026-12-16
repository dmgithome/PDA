package com.pda.hcw;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.provider.Settings;
import android.view.View;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.FileProvider;
import androidx.fragment.app.FragmentActivity;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.Observer;

import java.io.File;
import java.util.Locale;

import com.pda.hcw.R;
import com.pda.hcw.AppUpdateManager.Stage;
import com.pda.hcw.AppUpdateManager.Status;
import com.pda.hcw.AppUpdateManager.UpdateManifest;

/** 状态由当前界面观察。后台检查不弹窗，不发起下载或安装。 */
public final class UpdatePanel {
    private UpdatePanel() {}

    private static final String DISPLAY_PREF = "update_display";
    private static final String VIEWED = "viewed_version";

    private static boolean newlyInstalled(Context context, long version) {
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return info.lastUpdateTime > info.firstInstallTime &&
                    context.getSharedPreferences(DISPLAY_PREF, Context.MODE_PRIVATE).getLong(VIEWED, 0) != version;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean newer(AppUpdateManager manager, Status state) {
        return state.manifest != null && state.manifest.versionCode > manager.getCurrentVersionCode();
    }

    public static String label(Context context, Status state) {
        AppUpdateManager manager = AppUpdateManager.getInstance(context);
        String prefix = manager.version() + "   ·   ";
        if (state.stage == Stage.DOWNLOADING) return prefix + "下载中 " + state.progress + "%";
        if (state.stage == Stage.READY || state.stage == Stage.VERIFYING) return prefix + "待安装";
        if (newer(manager, state)) return prefix + "有新版本";
        if (newlyInstalled(context, manager.getCurrentVersionCode())) return prefix + "已更新";
        return prefix + "版本详情";
    }

    public static void bind(FragmentActivity activity, LifecycleOwner owner, TextView entry) {
        AppUpdateManager manager = AppUpdateManager.getInstance(activity);
        manager.startPeriodicCheck();
        manager.status().observe(owner, state -> {
            entry.setText(label(activity, state));
            entry.setActivated(newer(manager, state));
        });
        entry.setOnClickListener(view -> show(activity));
    }

    public static void show(FragmentActivity activity) {
        if (!resumed(activity)) return;
        AppUpdateManager manager = AppUpdateManager.getInstance(activity);
        activity.getSharedPreferences(DISPLAY_PREF, Context.MODE_PRIVATE).edit()
                .putLong(VIEWED, manager.getCurrentVersionCode()).apply();
        View content = activity.getLayoutInflater().inflate(R.layout.dialog_app_update, null);
        TextView version = content.findViewById(R.id.release_version);
        TextView detail = content.findViewById(R.id.release_detail);
        TextView notes = content.findViewById(R.id.release_notes);
        TextView hint = content.findViewById(R.id.release_hint);
        ProgressBar bar = content.findViewById(R.id.release_progress);
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("版本与更新")
                .setView(content)
                .setNegativeButton("稍后处理", null)
                .setPositiveButton("检查更新", null)
                .create();
        dialog.show();
        TextView action = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        Observer<Status> render = state -> {
            if (!dialog.isShowing()) return;
            UpdateManifest item = state.manifest;
            boolean available = newer(manager, state);
            boolean ready = state.stage == Stage.READY;
            boolean permitted = activity.getPackageManager().canRequestPackageInstalls();
            version.setText(available ? "新版本  v" + item.versionName + " (" + item.versionCode + ")"
                    : "当前版本  " + manager.version());
            String summary = available ? "当前版本  " + manager.version() + "    ·    " +
                    String.format(Locale.CHINA, "%.2f MB", item.size / 1048576.0) : "";
            if (item != null && item.publishedAt.length() >= 10) {
                summary += (available ? "\n" : "") + item.publishedAt.substring(0, 10) + " 发布";
            }
            detail.setText(summary);
            detail.setVisibility(summary.isEmpty() ? View.GONE : View.VISIBLE);
            notes.setText(item != null && !item.notes.trim().isEmpty() ? item.notes.trim() :
                    available ? "此版本未提供更新说明。" : activity.getString(R.string.installed_release_notes));
            bar.setVisibility(state.stage == Stage.DOWNLOADING ? View.VISIBLE : View.GONE);
            bar.setProgress(state.progress);
            if (ready) {
                hint.setText(permitted ? "安装包已校验。请先完成当前业务，再确认安装。"
                        : "安装包已校验。请允许本应用安装更新，返回后再点击确认安装。");
            } else if (state.stage == Stage.AVAILABLE) {
                hint.setText("下载不会安装，可在业务空闲时再确认。");
            } else {
                hint.setText(state.message);
            }
            boolean download = state.stage == Stage.AVAILABLE;
            action.setEnabled(!state.busy());
            action.setText(ready ? (permitted ? "确认安装" : "去授权") : download ? "下载更新" :
                    state.stage == Stage.ERROR ? "重新检查" : state.busy() ? "请稍候" : "检查更新");
            action.setOnClickListener(view -> {
                if (!resumed(activity) || state.busy()) return;
                if (download) {
                    manager.download(state);
                } else if (ready) {
                    if (!canInstall(activity)) return;
                    if (!activity.getPackageManager().canRequestPackageInstalls()) {
                        try {
                            activity.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + activity.getPackageName())));
                        } catch (RuntimeException error) {
                            hint.setText("请在系统设置中允许本应用安装更新，再返回确认。");
                        }
                        return;
                    }
                    manager.confirmInstall(state, file -> {
                        if (dialog.isShowing() && resumed(activity) && canInstall(activity)) {
                            launchInstaller(activity, file);
                        }
                    });
                } else {
                    manager.checkForUpdate();
                }
            });
        };
        DefaultLifecycleObserver lifecycle = new DefaultLifecycleObserver() {
            @Override public void onResume(@NonNull LifecycleOwner owner) {
                // 授权页面返回只刷新按钮，仍需用户再次点击。
                Status current = manager.status().getValue();
                if (current != null) render.onChanged(current);
            }
            @Override public void onDestroy(@NonNull LifecycleOwner owner) { dialog.dismiss(); }
        };
        dialog.setOnDismissListener(d -> {
            manager.status().removeObserver(render);
            activity.getLifecycle().removeObserver(lifecycle);
        });
        activity.getLifecycle().addObserver(lifecycle);
        manager.status().observe(activity, render);
        manager.checkForUpdate();
    }

    private static boolean resumed(FragmentActivity activity) {
        return !activity.isFinishing() && !activity.isDestroyed() &&
                activity.getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.RESUMED);
    }

    private static boolean canInstall(FragmentActivity activity) {
        if (SubmissionQueue.hasUnconfirmed(activity)) {
            Toast.makeText(activity, "存在未确认的补传单据，请先处理完再安装。", Toast.LENGTH_LONG).show();
            return false;
        }
        return true;
    }

    private static void launchInstaller(FragmentActivity activity, File apk) {
        try {
            Uri uri = FileProvider.getUriForFile(activity, activity.getPackageName() + ".fileprovider", apk);
            activity.startActivity(new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (RuntimeException error) {
            Toast.makeText(activity, "无法打开系统安装器，请稍后重试", Toast.LENGTH_LONG).show();
        }
    }
}
