package com.pandora.server.crm;

import org.bouncycastle.asn1.ASN1EncodableVector;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.DERBitString;
import org.bouncycastle.asn1.DERSequence;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.asn1.x509.Time;
import org.bouncycastle.asn1.x509.V3TBSCertificateGenerator;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CrmAppSessionsTest {

    private static KeyPair ecKeyPair() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("EC");
        gen.initialize(new ECGenParameterSpec("secp256r1"));
        return gen.generateKeyPair();
    }

    private static String selfSignedCertBase64(KeyPair kp) throws Exception {
        long now = System.currentTimeMillis();
        AlgorithmIdentifier sigAlg = new AlgorithmIdentifier(new ASN1ObjectIdentifier("1.2.840.10045.4.3.2")); // ecdsa-with-SHA256
        V3TBSCertificateGenerator tbsGen = new V3TBSCertificateGenerator();
        tbsGen.setSerialNumber(new ASN1Integer(BigInteger.valueOf(now)));
        tbsGen.setSignature(sigAlg);
        X500Name name = new X500Name("CN=PandoraCompatDevice");
        tbsGen.setIssuer(name);
        tbsGen.setSubject(name);
        tbsGen.setStartDate(new Time(new Date(now - 60_000)));
        tbsGen.setEndDate(new Time(new Date(now + 3_600_000)));
        tbsGen.setSubjectPublicKeyInfo(SubjectPublicKeyInfo.getInstance(kp.getPublic().getEncoded()));
        var tbs = tbsGen.generateTBSCertificate();
        byte[] tbsBytes = tbs.getEncoded("DER");
        Signature sig = Signature.getInstance("SHA256withECDSA");
        sig.initSign(kp.getPrivate());
        sig.update(tbsBytes);
        ASN1EncodableVector cert = new ASN1EncodableVector();
        cert.add(tbs);
        cert.add(sigAlg);
        cert.add(new DERBitString(sig.sign()));
        return Base64.getEncoder().encodeToString(new DERSequence(cert).getEncoded("DER"));
    }

    private static String sign(KeyPair kp, String payload) throws Exception {
        Signature sig = Signature.getInstance("SHA256withECDSA");
        sig.initSign(kp.getPrivate());
        sig.update(payload.getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(sig.sign());
    }

    @Test
    void strictModeRequiresSignersAndRejectsSelfSignedCert() throws Exception {
        CrmAppSessions emptyStrict = new CrmAppSessions("", "strict");
        assertThrows(ResponseStatusException.class, () -> emptyStrict.challenge("Bearer tok-1"));

        String dummySigner = "a".repeat(64);
        CrmAppSessions strict = new CrmAppSessions(dummySigner, "strict");
        String challenge = strict.challenge("Bearer tok-1");
        KeyPair kp = ecKeyPair();
        String cert = selfSignedCertBase64(kp);
        String sig = sign(kp, "PANDORA-ENROLL\n" + challenge);
        assertThrows(ResponseStatusException.class, () -> strict.enroll("Bearer tok-1",
                new CrmAppSessions.Enrollment(challenge, List.of(cert, cert), sig)));
    }

    @Test
    void compatModeAcceptsValidEcKeySignatureAndRejectsForgedSignature() throws Exception {
        CrmAppSessions compat = new CrmAppSessions("", "compat");
        String challenge = compat.challenge("Bearer tok-2");
        KeyPair kp = ecKeyPair();
        String cert = selfSignedCertBase64(kp);
        String sig = sign(kp, "PANDORA-ENROLL\n" + challenge);

        String session = compat.enroll("Bearer tok-2", new CrmAppSessions.Enrollment(challenge, List.of(cert), sig));
        assertNotNull(session);
        assertNotNull(compat.requestKey("Bearer tok-2", session));

        // Forged signature or corrupted cert must still be rejected in compat mode
        String challenge2 = compat.challenge("Bearer tok-3");
        assertThrows(ResponseStatusException.class, () -> compat.enroll("Bearer tok-3",
                new CrmAppSessions.Enrollment(challenge2, List.of(cert), "ZmFrZQ==")));
        String challenge3 = compat.challenge("Bearer tok-4");
        assertThrows(ResponseStatusException.class, () -> compat.enroll("Bearer tok-4",
                new CrmAppSessions.Enrollment(challenge3, List.of("not-a-cert"), sig)));
    }
}
