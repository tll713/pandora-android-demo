package com.pandora.server.crm;

import org.bouncycastle.asn1.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.*;
import java.time.Duration;
import java.util.*;

@Service
public class CrmAppSessions {
    private static final String ATTESTATION = "1.3.6.1.4.1.11129.2.1.17";
    private static final int LIMIT = 2048;
    private static final long NONCE_LIFETIME = Duration.ofSeconds(90).toMillis();
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Challenge> challenges = new HashMap<>();
    private final Map<String, DeviceSession> sessions = new HashMap<>();
    private final Set<TrustAnchor> roots = new HashSet<>();
    private final Set<String> signers = new HashSet<>();
    private final boolean compatMode;

    record Challenge(String value, long expires) {}
    record DeviceSession(String tokenHash, PublicKey publicKey, long expires, Map<String, Long> nonces) {}
    public record Enrollment(String challenge, List<String> certificates, String signature) {}

    public CrmAppSessions(String allowedSigners) throws GeneralSecurityException, java.io.IOException {
        this(allowedSigners, "strict");
    }

    @Autowired
    public CrmAppSessions(@Value("${pandora.crm.android-signers:}") String allowedSigners,
                          @Value("${pandora.crm.attestation-mode:strict}") String attestationMode)
            throws GeneralSecurityException, java.io.IOException {
        try (var input = new ClassPathResource("android-attestation-roots.pem").getInputStream()) {
            for (var certificate : CertificateFactory.getInstance("X.509").generateCertificates(input)) {
                roots.add(new TrustAnchor((X509Certificate) certificate, null));
            }
        }
        for (String signer : allowedSigners.split(",")) {
            String normalized = signer.strip().replace(":", "").toLowerCase(Locale.ROOT);
            if (normalized.isEmpty()) continue;
            if (!normalized.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Android 签名须为 SHA-256 指纹");
            signers.add(normalized);
        }
        String mode = attestationMode == null ? "strict" : attestationMode.strip().toLowerCase(Locale.ROOT);
        if (!mode.equals("strict") && !mode.equals("compat")) {
            throw new IllegalArgumentException("pandora.crm.attestation-mode 仅支持 strict 或 compat");
        }
        this.compatMode = mode.equals("compat");
    }

    synchronized String challenge(String authorization) {
        if (!compatMode && signers.isEmpty()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "服务端尚未配置 Android 安装包授权");
        long now = System.currentTimeMillis();
        challenges.values().removeIf(challenge -> challenge.expires <= now);
        String tokenHash = tokenHash(authorization);
        if (!challenges.containsKey(tokenHash) && challenges.size() >= LIMIT) throw busy();
        Challenge challenge = new Challenge(randomValue(), now + Duration.ofMinutes(2).toMillis());
        challenges.put(tokenHash, challenge);
        return challenge.value;
    }

    String enroll(String token, Enrollment input) {
        String tokenHash = tokenHash(token);
        Challenge challenge;
        synchronized (this) {
            challenge = challenges.remove(tokenHash);
        }
        int minCerts = compatMode ? 1 : 2;
        if (input == null || challenge == null || challenge.expires <= System.currentTimeMillis()
                || !challenge.value.equals(input.challenge) || input.certificates == null
                || input.certificates.size() < minCerts || input.certificates.size() > 8) throw rejected();
        PublicKey key;
        try {
            if (compatMode) {
                key = resolveCompatKey(input.certificates, challenge.value);
            } else {
                key = attestedKey(input.certificates, challenge.value);
            }
            if (!verify(key, "PANDORA-ENROLL\n" + challenge.value, input.signature)) throw rejected();
        } catch (Exception invalid) {
            throw rejected();
        }
        synchronized (this) {
            long now = System.currentTimeMillis();
            sessions.values().removeIf(session -> session.expires <= now || session.tokenHash.equals(tokenHash));
            if (sessions.size() >= LIMIT) throw busy();
            String session = randomValue();
            sessions.put(session, new DeviceSession(tokenHash, key, now + Duration.ofMinutes(30).toMillis(), new HashMap<>()));
            return session;
        }
    }

    private PublicKey resolveCompatKey(List<String> encoded, String challenge) throws Exception {
        if (encoded.size() >= 2 && !signers.isEmpty()) {
            try {
                return attestedKey(encoded, challenge);
            } catch (Exception ignored) {
                // Fall back to EC leaf key verification when device lacks Google hardware attestation root chain.
            }
        }
        String first = encoded.getFirst();
        if (first == null || first.length() > 8192) throw rejected();
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        X509Certificate leaf = (X509Certificate) factory.generateCertificate(
                new ByteArrayInputStream(Base64.getDecoder().decode(first)));
        if (!"EC".equals(leaf.getPublicKey().getAlgorithm())) throw rejected();
        return leaf.getPublicKey();
    }

    synchronized DeviceSession requestKey(String authorization, String sessionId) {
        if (sessionId == null || authorization == null) return null;
        DeviceSession session = sessions.get(sessionId);
        if (session == null || session.expires <= System.currentTimeMillis() || !session.tokenHash.equals(tokenHash(authorization))) return null;
        return session;
    }

    boolean freshNonce(String nonce) {
        return nonce != null && nonce.matches("[0-9]{13}\\.[a-f0-9]{32}") &&
                Math.abs(System.currentTimeMillis() - Long.parseLong(nonce.substring(0, 13))) <= NONCE_LIFETIME;
    }

    synchronized boolean consume(String id, DeviceSession session, String nonce) {
        if (sessions.get(id) != session || !freshNonce(nonce)) return false;
        long now = System.currentTimeMillis();
        session.nonces.values().removeIf(expires -> expires < now);
        if (session.nonces.size() >= LIMIT) return false;
        return session.nonces.putIfAbsent(nonce, Long.parseLong(nonce.substring(0, 13)) + NONCE_LIFETIME) == null;
    }

    synchronized void revoke(String authorization) {
        String tokenHash = tokenHash(authorization);
        challenges.remove(tokenHash);
        sessions.values().removeIf(session -> session.tokenHash.equals(tokenHash));
    }

    private PublicKey attestedKey(List<String> encoded, String challenge) throws Exception {
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        List<X509Certificate> chain = new ArrayList<>();
        for (String certificate : encoded) {
            if (certificate == null || certificate.length() > 8192) throw rejected();
            chain.add((X509Certificate) factory.generateCertificate(new ByteArrayInputStream(Base64.getDecoder().decode(certificate))));
        }
        X509Certificate last = chain.getLast();
        if (roots.stream().anyMatch(root -> root.getTrustedCert().equals(last))) chain.removeLast();
        PKIXParameters parameters = new PKIXParameters(roots);
        parameters.setRevocationEnabled(false);
        CertPathValidator.getInstance("PKIX").validate(factory.generateCertPath(chain), parameters);
        X509Certificate leaf = chain.getFirst();
        for (X509Certificate issuer : chain.subList(1, chain.size())) {
            if (issuer.getExtensionValue(ATTESTATION) != null) throw rejected();
        }
        var key = ASN1Sequence.getInstance(ASN1OctetString.getInstance(leaf.getExtensionValue(ATTESTATION)).getOctets());
        if (key.size() != 8 || !hardware(key.getObjectAt(1)) || !hardware(key.getObjectAt(3))
                || !MessageDigest.isEqual(Base64.getUrlDecoder().decode(challenge),
                        ASN1OctetString.getInstance(key.getObjectAt(4)).getOctets())
                || !"EC".equals(leaf.getPublicKey().getAlgorithm())) throw rejected();

        var software = ASN1Sequence.getInstance(key.getObjectAt(6));
        var enforced = ASN1Sequence.getInstance(key.getObjectAt(7));
        var boot = ASN1Sequence.getInstance(tagged(enforced, 704));
        if (!ASN1Boolean.getInstance(boot.getObjectAt(1)).isTrue()
                || ASN1Enumerated.getInstance(boot.getObjectAt(2)).intValueExact() != 0
                || ASN1Integer.getInstance(tagged(enforced, 702)).intValueExact() != 0) throw rejected();

        var applicationId = tagged(software, 709);
        if (applicationId == null) applicationId = tagged(enforced, 709);
        var identity = ASN1Sequence.getInstance(ASN1OctetString.getInstance(applicationId).getOctets());
        var packages = ASN1Set.getInstance(identity.getObjectAt(0));
        if (packages.size() != 1 || !"com.pandora.demo".equals(new String(
                ASN1OctetString.getInstance(ASN1Sequence.getInstance(packages.getObjectAt(0)).getObjectAt(0)).getOctets(),
                StandardCharsets.UTF_8))) throw rejected();
        var digests = ASN1Set.getInstance(identity.getObjectAt(1));
        if (digests.size() == 0) throw rejected();
        for (ASN1Encodable signer : digests) {
            if (!signers.contains(HexFormat.of().formatHex(ASN1OctetString.getInstance(signer).getOctets()))) throw rejected();
        }
        return leaf.getPublicKey();
    }

    private static boolean hardware(ASN1Encodable value) {
        int level = ASN1Enumerated.getInstance(value).intValueExact();
        return level == 1 || level == 2;
    }

    private static ASN1Object tagged(ASN1Sequence sequence, int number) {
        for (ASN1Encodable item : sequence) {
            ASN1TaggedObject entry = ASN1TaggedObject.getInstance(item);
            if (entry.getTagNo() == number) return entry.getExplicitBaseObject();
        }
        return null;
    }

    static boolean verify(PublicKey key, String value, String encoded) {
        if (encoded == null || encoded.length() > 150) return false;
        try {
            Signature signature = Signature.getInstance("SHA256withECDSA");
            signature.initVerify(key);
            signature.update(value.getBytes(StandardCharsets.UTF_8));
            return signature.verify(Base64.getDecoder().decode(encoded));
        } catch (GeneralSecurityException | IllegalArgumentException invalid) {
            return false;
        }
    }

    private String randomValue() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String tokenHash(String authorization) {
        return CrmAppRequestFilter.digest(authorization.getBytes(StandardCharsets.UTF_8));
    }

    private static ResponseStatusException rejected() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN, "无法验证此设备或安装包，请使用受支持的 Android 设备和授权安装包");
    }

    private static ResponseStatusException busy() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "App 授权服务繁忙，请稍后重试");
    }
}
