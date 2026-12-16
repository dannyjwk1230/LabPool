package edu.labpool;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.interfaces.RSAPublicKey;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
class SshKeys {
    private static final int NONCE_SIZE = 12;
    private final JdbcClient jdbc;
    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    SshKeys(JdbcClient jdbc, @Value("${labpool.provider}") String provider,
            @Value("${LABPOOL_KEY_SECRET:}") String encodedKey) {
        this.jdbc = jdbc;
        if (!provider.equals("mock") && !provider.equals("proxmox")) {
            throw new IllegalArgumentException("LABPOOL_PROVIDER must be mock or proxmox");
        }
        if (provider.equals("proxmox")) {
            byte[] value = Base64.getDecoder().decode(encodedKey);
            if (value.length != 32) throw new IllegalArgumentException("LABPOOL_KEY_SECRET must be 32 bytes in Base64");
            this.key = new SecretKeySpec(value, "AES");
        } else {
            this.key = null;
        }
    }

    String issue(long assignmentId) {
        if (key == null) return null;
        try {
            var generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(3072, random);
            var pair = generator.generateKeyPair();
            String pem = "-----BEGIN PRIVATE KEY-----\n"
                    + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(pair.getPrivate().getEncoded())
                    + "\n-----END PRIVATE KEY-----\n";
            byte[] nonce = new byte[NONCE_SIZE];
            random.nextBytes(nonce);
            byte[] encrypted = cipher(Cipher.ENCRYPT_MODE, assignmentId, nonce).doFinal(pem.getBytes(StandardCharsets.US_ASCII));
            byte[] payload = ByteBuffer.allocate(nonce.length + encrypted.length).put(nonce).put(encrypted).array();
            jdbc.sql("INSERT INTO assignment_keys (assignment_id, encrypted_pem) VALUES (?, ?)")
                    .param(1, assignmentId).param(2, payload, java.sql.Types.BINARY).update();
            var publicKey = (RSAPublicKey) pair.getPublic();
            var bytes = new ByteArrayOutputStream();
            try (var output = new DataOutputStream(bytes)) {
                writePart(output, "ssh-rsa".getBytes(StandardCharsets.US_ASCII));
                writePart(output, publicKey.getPublicExponent().toByteArray());
                writePart(output, publicKey.getModulus().toByteArray());
            }
            return "ssh-rsa " + Base64.getEncoder().encodeToString(bytes.toByteArray());
        } catch (GeneralSecurityException | IOException failure) {
            throw new IllegalStateException("Could not generate a student SSH key", failure);
        }
    }

    byte[] download(long assignmentId, String username) {
        if (key == null) throw new LabService.Rejected("다운로드할 개인키가 없습니다.");
        byte[] payload = jdbc.sql("""
                SELECT k.encrypted_pem FROM assignment_keys k JOIN assignments a USING (assignment_id)
                JOIN app_users u ON a.student_id = u.user_id JOIN labs l USING (lab_id)
                WHERE k.assignment_id = ? AND u.username = ? AND a.status = 'READY'
                    AND l.status = 'APPROVED' AND l.ends_at > now()
                """).params(assignmentId, username).query(byte[].class).optional()
                .orElseThrow(() -> new LabService.Rejected("다운로드할 개인키가 없습니다."));
        try {
            ByteBuffer buffer = ByteBuffer.wrap(payload);
            byte[] nonce = new byte[NONCE_SIZE];
            buffer.get(nonce);
            byte[] encrypted = new byte[buffer.remaining()];
            buffer.get(encrypted);
            return cipher(Cipher.DECRYPT_MODE, assignmentId, nonce).doFinal(encrypted);
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Could not decrypt a student SSH key", failure);
        }
    }

    private Cipher cipher(int mode, long assignmentId, byte[] nonce) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(128, nonce));
        cipher.updateAAD(ByteBuffer.allocate(Long.BYTES).putLong(assignmentId).array());
        return cipher;
    }

    private static void writePart(DataOutputStream output, byte[] data) throws IOException {
        output.writeInt(data.length);
        output.write(data);
    }
}
