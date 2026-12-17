package com.pda.hcw;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 先在本机保存本次提交，再发送。业务回执被本地应用之后才能删除原请求。 */
final class SubmissionQueue implements DefaultLifecycleObserver {
    interface Listener {
        void apply(String slot, JSONObject body, JSONObject display, JSONObject receipt)
                throws Exception;

        void showMessage(String message);

        default void onArchived(String slot) {}
    }

    private static final ExecutorService NETWORK = Executors.newFixedThreadPool(3);
    private final Handler main = new Handler(Looper.getMainLooper());
    private static final String JOURNAL = "stock_submissions_v1";
    private final SharedPreferences journal;

    static boolean hasUnconfirmed(Context context) {
        for (String key : context.getSharedPreferences(JOURNAL, Context.MODE_PRIVATE).getAll().keySet()) {
            if (!key.startsWith("archived/")) return true;
        }
        return false;
    }
    private final Context context;
    private final BaseActivity activity;
    private final ApiEndpoint endpoint;
    private final String mode;
    private final Listener listener;
    private final Set<String> sending = new HashSet<>();
    private final Set<String> paused = new HashSet<>();
    private boolean visible;
    private boolean reviewingLegacy;
    private final Set<String> legacyQueue = new java.util.LinkedHashSet<>();
    private final Runnable retry = () -> resumePending(false);

    SubmissionQueue(BaseActivity activity, ApiEndpoint endpoint, String mode, Listener listener) {
        this.activity = activity;
        this.context = activity.getApplicationContext();
        this.endpoint = endpoint;
        this.mode = mode;
        this.listener = listener;
        journal = context.getSharedPreferences(JOURNAL, Context.MODE_PRIVATE);
        activity.getLifecycle().addObserver(this);
    }

    private String prefix() {
        UserInfo user = SessionManager.getInstance(context).getCurrentUser();
        if (user == null) return null;
        String server = NetworkConfig.getInstance(context).getFullUrl(endpoint);
        return android.net.Uri.encode(server)
                + "/"
                + android.net.Uri.encode(user.getUserId())
                + "/"
                + mode
                + "/";
    }

    boolean hasPending(String slot) {
        String owner = prefix();
        return owner != null && journal.contains(owner + slot);
    }

    void submit(String slot, JSONObject body, JSONObject display) throws JSONException {
        String owner = prefix();
        if (owner == null) throw new IllegalStateException("用户未登录");
        String key = owner + slot;
        if (journal.contains(key)) {
            dispatch(key);
            return;
        }
        body.put("request_id", UUID.randomUUID().toString());
        JSONObject request =
                new JSONObject().put("protocol", 2).put("slot", slot).put("body", body).put("display", display);
        if (!journal.edit().putString(key, request.toString()).commit()) {
            throw new IllegalStateException("本机保存提交清单失败");
        }
        dispatch(key);
    }

    @Override
    public void onResume(@NonNull LifecycleOwner owner) {
        visible = true;
        resumePending();
    }

    @Override
    public void onPause(@NonNull LifecycleOwner owner) {
        visible = false;
        main.removeCallbacks(retry);
    }

    void resumePending() {
        resumePending(true);
    }

    private void resumePending(boolean explicit) {
        String owner = prefix();
        if (!visible || owner == null) return;
        for (String key : new ArrayList<>(journal.getAll().keySet())) {
            if (key.startsWith(owner) && (explicit || !paused.contains(key))) dispatch(key);
        }
    }

    // 旧服务器可能已经写入业务单据却没有保存 request_id。升级后不得自动重放这类请求。
    private void reviewLegacy(String owner, String key, String saved, JSONObject entry) throws JSONException {
        paused.add(key);
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (reviewingLegacy) {
            legacyQueue.add(key);
            return;
        }
        legacyQueue.remove(key);
        JSONObject body = entry.getJSONObject("body");
        ArrayList<String> tags = new ArrayList<>();
        for (String field : new String[]{"items", "rfid_list", "takeList", "returnList"}) {
            org.json.JSONArray rows = body.optJSONArray(field);
            if (rows == null) continue;
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                tags.add(row == null ? rows.optString(i) : row.optString("rfid"));
            }
        }
        String requestId = body.getString("request_id");
        String slot = entry.getString("slot");
        entry.put("protocol", 2);
        reviewingLegacy = true;
        new android.app.AlertDialog.Builder(activity)
                .setTitle("旧版提交待核对")
                .setMessage("请先核对后台单据和库存。若仅部分入账，请保留并联系管理员，勿整单重发。"
                        + "\n提交编号 " + requestId + "\n标签 " + android.text.TextUtils.join("、", tags))
                .setNeutralButton("稍后核对", null)
                .setPositiveButton("确认未入账，重发", (dialog, which) -> {
                    if (!visible || !owner.equals(prefix()) || !saved.equals(journal.getString(key, null))) return;
                    if (journal.edit().putString(key, entry.toString()).commit()) dispatch(key);
                    else listener.showMessage("无法保存核对结果");
                })
                .setNegativeButton("确认已入账，归档", (dialog, which) -> {
                    if (!visible || !owner.equals(prefix()) || !saved.equals(journal.getString(key, null))) return;
                    if (journal.edit().putString("archived/" + requestId, saved).remove(key).commit()) {
                        listener.showMessage("旧提交已在本机归档，未重发");
                        listener.onArchived(slot);
                    } else listener.showMessage("本机归档失败");
                })
                .setOnDismissListener(dialog -> {
                    reviewingLegacy = false;
                    if (!legacyQueue.isEmpty() && owner.equals(prefix()) && !saved.equals(journal.getString(key, null))) {
                        dispatch(legacyQueue.iterator().next());
                    }
                })
                .show();
    }

    private static final class ServerStatusException extends Exception {
        final int status;
        final boolean pauseRetry;

        ServerStatusException(int status, String message, boolean pauseRetry) {
            super(message);
            this.status = status;
            this.pauseRetry = pauseRetry;
        }
    }

    private void dispatch(String key) {
        if (!visible || !sending.add(key)) return;
        String saved = journal.getString(key, null);
        String owner = prefix();
        if (saved == null || owner == null || !key.startsWith(owner)) {
            sending.remove(key);
            return;
        }
        paused.remove(key);
        final JSONObject entry;
        try {
            entry = new JSONObject(saved);
            if (!entry.has("protocol")) {
                sending.remove(key);
                reviewLegacy(owner, key, saved, entry);
                return;
            }
            if (entry.getInt("protocol") != 2) throw new JSONException("未知的提交协议");
        } catch (JSONException e) {
            sending.remove(key);
            paused.add(key);
            listener.showMessage("本机提交记录无法识别，已暂停重试，请联系管理员");
            return;
        }
        final String url = NetworkConfig.getInstance(context).getFullUrl(endpoint);
        NETWORK.execute(
                () -> {
                    try {
                        JSONObject body = entry.getJSONObject("body");
                        if (!owner.equals(prefix())) throw new IllegalStateException("登录状态已改变");
                        String response =
                                ConsumableApiService.getInstance(context)
                                        .submitWithReceipt(url, body);
                        JSONObject receipt = new JSONObject(response);
                        int status = receipt.getInt("status");
                        if (!body.getString("request_id").equals(receipt.optString("request_id"))) {
                            throw new java.net.ProtocolException("回执编号不匹配，请核对后端版本和库存记录");
                        }
                        boolean businessError =
                                status >= 400
                                        && status < 500
                                        && status != 401
                                        && status != 403
                                        && status != 408
                                        && status != 429;
                        if (status != 200 && status != 207 && !businessError) {
                            String serverMessage = receipt.optString("message", "").trim();
                            if (serverMessage.isEmpty()) {
                                serverMessage = receipt.optString("msg", "").trim();
                            }
                            if (serverMessage.isEmpty()) {
                                serverMessage = "服务器返回状态 " + status + "，尚未收到最终业务回执";
                            }
                            boolean pause = (status == 401 || status == 403);
                            throw new ServerStatusException(status, serverMessage, pause);
                        }
                        main.post(
                                () -> {
                                    sending.remove(key);
                                    if (!visible
                                            || !owner.equals(prefix())
                                            || !saved.equals(journal.getString(key, null))) return;
                                    try {
                                        listener.apply(
                                                entry.getString("slot"),
                                                body,
                                                entry.getJSONObject("display"),
                                                receipt);
                                        if (!journal.edit().remove(key).commit())
                                            throw new IllegalStateException("本机回执未保存");
                                    } catch (Exception e) {
                                        waitForReceipt(key, e);
                                    }
                                });
                    } catch (Exception e) {
                        main.post(
                                () -> {
                                    sending.remove(key);
                                    if (visible
                                            && owner.equals(prefix())
                                            && saved.equals(journal.getString(key, null)))
                                        waitForReceipt(key, e);
                                });
                    }
                });
    }

    private void waitForReceipt(String key, Exception error) {
        android.util.Log.w("SubmissionQueue", "等待确认", error);
        if (error instanceof java.net.ProtocolException || error instanceof JSONException) {
            paused.add(key);
            String reason = error instanceof JSONException ? "回执格式异常，请核对后端版本" : error.getMessage();
            listener.showMessage(reason + "。已保留原提交，暂停自动重试");
            return;
        }
        if (error instanceof ServerStatusException) {
            ServerStatusException serverError = (ServerStatusException) error;
            String detail = serverError.getMessage();
            if (serverError.pauseRetry) {
                paused.add(key);
                listener.showMessage(detail + "（已保留原提交，请检查登录/权限后重试）");
                return;
            }
            listener.showMessage(detail + "（已保留原提交，将自动核对）");
            main.removeCallbacks(retry);
            main.postDelayed(retry, 10000);
            return;
        }
        if (error instanceof java.net.SocketTimeoutException) {
            listener.showMessage("请求超时，结果待确认，已保留原提交，将自动核对");
            main.removeCallbacks(retry);
            main.postDelayed(retry, 10000);
            return;
        }
        if (error instanceof java.io.IOException) {
            listener.showMessage("网络连接异常，结果待确认，已保留原提交。恢复连接后将自动核对");
            main.removeCallbacks(retry);
            main.postDelayed(retry, 10000);
            return;
        }
        String detail = error != null && error.getMessage() != null ? error.getMessage().trim() : "";
        if (detail.contains("(HTTP 401)") || detail.contains("(HTTP 403)")) {
            paused.add(key);
            listener.showMessage(detail + "（已保留原提交，请检查登录/权限后重试）");
            return;
        }
        if (!detail.isEmpty()) {
            listener.showMessage(detail + "（已保留原提交，将自动核对）");
        } else {
            listener.showMessage("提交未确认，已保留原提交，将自动核对");
        }
        main.removeCallbacks(retry);
        main.postDelayed(retry, 10000);
    }
}
