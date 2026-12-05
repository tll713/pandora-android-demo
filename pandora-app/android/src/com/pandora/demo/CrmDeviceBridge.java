package com.pandora.demo;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.webkit.JavascriptInterface;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.UUID;

public final class CrmDeviceBridge {
    private static final String PROVIDER = "AndroidKeyStore";
    private static final String ALIAS = "pandora-crm-device";
    private String session;
    private final MainActivity activity;

    CrmDeviceBridge(MainActivity activity) {
        this.activity = activity;
    }

    @JavascriptInterface
    public synchronized String attest(String challenge) {
        if (challenge == null || !challenge.matches("[A-Za-z0-9_-]{43}")) return null;
        try {
            clear();
            byte[] challengeBytes = Base64.decode(challenge, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
            KeyPairGenerator generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER);
            try {
                generator.initialize(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                        .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                        .setDigests(KeyProperties.DIGEST_SHA256)
                        .setAttestationChallenge(challengeBytes)
                        .build());
                generator.generateKeyPair();
            } catch (Exception hardwareUnavailable) {
                // 部分无硬件证明或无 GMS 机型不支持 AttestationChallenge，回退到常规 KeyStore EC 密钥对供 compat 模式验证
                clear();
                generator.initialize(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                        .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                        .setDigests(KeyProperties.DIGEST_SHA256)
                        .build());
                generator.generateKeyPair();
            }
            Certificate[] certs = keyStore().getCertificateChain(ALIAS);
            if (certs == null || certs.length == 0) {
                clear();
                return null;
            }
            JSONArray chain = new JSONArray();
            for (Certificate certificate : certs) {
                if (certificate != null) chain.put(Base64.encodeToString(certificate.getEncoded(), Base64.NO_WRAP));
            }
            if (chain.length() == 0) {
                clear();
                return null;
            }
            return new JSONObject().put("challenge", challenge).put("certificates", chain)
                    .put("signature", sign("PANDORA-ENROLL\n" + challenge)).toString();
        } catch (Exception unavailable) {
            clear();
            return null;
        }
    }

    @JavascriptInterface
    public synchronized boolean activate(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_-]{43}")) return false;
        session = value;
        return true;
    }

    @JavascriptInterface
    public synchronized String proof(String method, String path, String bodyHash, String writeKey) {
        String safeKey = writeKey == null ? "" : writeKey;
        if (session == null || method == null || path == null || bodyHash == null
                || !method.matches("GET|POST|PUT|DELETE")
                || !path.matches("/api/app/crm/[a-zA-Z0-9/_.%-]+")
                || path.contains("..")
                || path.startsWith("/api/app/crm/session/") || !bodyHash.matches("[a-f0-9]{64}")
                || !safeKey.matches("|[a-f0-9]{32}")) return null;
        String nonce = System.currentTimeMillis() + "." + UUID.randomUUID().toString().replace("-", "");
        try {
            String message = String.join("\n", "PANDORA-CRM", session, nonce, method, path, bodyHash, safeKey);
            return new JSONObject().put("session", session).put("nonce", nonce)
                    .put("signature", sign(message)).toString();
        } catch (Exception unavailable) {
            return null;
        }
    }

    @JavascriptInterface
    public synchronized void clear() {
        session = null;
        try { keyStore().deleteEntry(ALIAS); }
        catch (Exception unavailable) { /* No session remains usable in the bridge. */ }
    }

    private static final int MAX_EXPORT_BASE64_LEN = 28_000_000;

    @JavascriptInterface
    public void saveTemplate(String base64) {
        saveExport(base64, "线上商城订单导入模板.xlsx");
    }

    @JavascriptInterface
    public void saveExport(String base64, String fileName) {
        if (base64 == null || base64.isEmpty()) {
            activity.runOnUiThread(() -> android.widget.Toast.makeText(activity, "导出文件内容为空，请重试", android.widget.Toast.LENGTH_SHORT).show());
            return;
        }
        if (base64.length() > MAX_EXPORT_BASE64_LEN) {
            activity.runOnUiThread(() -> android.widget.Toast.makeText(activity, "导出文件超过 20 MB 上限，请按条件缩小范围或在 Web 端分批导出", android.widget.Toast.LENGTH_LONG).show());
            return;
        }
        String safeName = (fileName == null || fileName.trim().isEmpty()) ? "潘多拉导出台账.xlsx"
                : fileName.replaceAll("[\\\\/:*?\"<>|\\r\\n]", "_").trim();
        if (!safeName.toLowerCase(java.util.Locale.ROOT).endsWith(".xlsx")) safeName = safeName + ".xlsx";
        final String targetName = safeName;
        try {
            byte[] bytes = Base64.decode(base64, Base64.NO_WRAP);
            activity.runOnUiThread(() -> activity.saveExcelFile(bytes, targetName));
        } catch (IllegalArgumentException malformed) {
            activity.runOnUiThread(() -> android.widget.Toast.makeText(activity, "导出文件编码异常，请重试", android.widget.Toast.LENGTH_SHORT).show());
        }
    }

    private static KeyStore keyStore() throws Exception {
        KeyStore store = KeyStore.getInstance(PROVIDER);
        store.load(null);
        return store;
    }

    private static String sign(String value) throws Exception {
        PrivateKey key = (PrivateKey) keyStore().getKey(ALIAS, null);
        Signature signature = Signature.getInstance("SHA256withECDSA");
        signature.initSign(key);
        signature.update(value.getBytes(StandardCharsets.UTF_8));
        return Base64.encodeToString(signature.sign(), Base64.NO_WRAP);
    }
}
