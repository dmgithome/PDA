package com.pda.hcw;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.util.Base64;

import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;

import com.pda.hcw.BuildConfig;

final class UpdateVerifier {
    private UpdateVerifier() {}

    static JSONObject verifyManifest(String json) throws Exception {
        if (BuildConfig.UPDATE_PUBLIC_KEY.isEmpty()) throw new SecurityException("本版本未配置更新公钥");
        JSONObject envelope = new JSONObject(json);
        String payload = envelope.getString("payload");
        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(KeyFactory.getInstance("RSA").generatePublic(
                new X509EncodedKeySpec(Base64.decode(BuildConfig.UPDATE_PUBLIC_KEY, Base64.DEFAULT))));
        verifier.update(payload.getBytes(StandardCharsets.UTF_8));
        if (!verifier.verify(Base64.decode(envelope.getString("signature"), Base64.DEFAULT))) {
            throw new SecurityException("更新清单签名无效");
        }
        JSONObject manifest = new JSONObject(payload);
        if (!"pda".equals(manifest.getString("app"))
                || !manifest.getString("file").matches("[A-Za-z0-9][A-Za-z0-9._+-]*[.]apk")
                || !manifest.getString("sha256").matches("[a-f0-9]{64}")
                || manifest.getLong("size") <= 0 || manifest.getLong("versionCode") <= 0
                || !(manifest.get("versionName") instanceof String)
                || (manifest.has("notes") && !(manifest.get("notes") instanceof String))
                || (manifest.has("publishedAt") && !(manifest.get("publishedAt") instanceof String))
                || manifest.getString("versionName").trim().isEmpty()) {
            throw new SecurityException("更新清单内容无效");
        }
        return manifest;
    }

    static void verifyApk(Context context, File apk, AppUpdateManager.UpdateManifest manifest) throws Exception {
        PackageManager pm = context.getPackageManager();
        PackageInfo current = pm.getPackageInfo(context.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
        PackageInfo candidate = pm.getPackageArchiveInfo(apk.getAbsolutePath(), PackageManager.GET_SIGNING_CERTIFICATES);
        if (candidate == null || !current.packageName.equals(candidate.packageName)
                || candidate.getLongVersionCode() != manifest.versionCode
                || !manifest.versionName.equals(candidate.versionName)
                || candidate.getLongVersionCode() <= current.getLongVersionCode()) {
            throw new SecurityException("安装包应用或版本与清单不符，或目标版本过低");
        }
        if (current.signingInfo == null || candidate.signingInfo == null
                || current.signingInfo.getApkContentsSigners().length == 0
                || !Arrays.equals(current.signingInfo.getApkContentsSigners(),
                                  candidate.signingInfo.getApkContentsSigners())) {
            throw new SecurityException("安装包签名与本机应用不一致");
        }
    }
}
