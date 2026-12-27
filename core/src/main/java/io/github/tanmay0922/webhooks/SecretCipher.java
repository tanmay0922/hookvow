package io.github.tanmay0922.webhooks;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Encrypts signing secrets with AES-256-GCM. The key stays in the app's configuration, so a leaked
 * database backup alone cannot be used to forge webhooks.
 */
public final class SecretCipher {
    private static final byte VERSION = 1;
    private static final int IV_BYTES = 12;
    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    public SecretCipher(byte[] key) {
        if (key.length != 32) {
            throw new IllegalArgumentException("The encryption key must be exactly 32 bytes, got " + key.length);
        }
        this.key = new SecretKeySpec(key, "AES");
    }

    /** The endpoint id is bound in, so a ciphertext copied to another endpoint's row will not decrypt. */
    byte[] encrypt(String secret, UUID endpointId) {
        byte[] iv = new byte[IV_BYTES];
        random.nextBytes(iv);
        try {
            byte[] sealed = cipher(Cipher.ENCRYPT_MODE, iv, endpointId).doFinal(secret.getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.allocate(1 + IV_BYTES + sealed.length).put(VERSION).put(iv).put(sealed).array();
        } catch (GeneralSecurityException e) {
            throw new WebhookException("Could not encrypt the signing secret", e);
        }
    }

    String decrypt(byte[] stored, UUID endpointId) {
        try {
            ByteBuffer in = ByteBuffer.wrap(stored);
            byte version = in.get();
            if (version != VERSION) {
                throw new WebhookException("Unknown secret format version " + version);
            }
            byte[] iv = new byte[IV_BYTES];
            in.get(iv);
            byte[] sealed = new byte[in.remaining()];
            in.get(sealed);
            return new String(cipher(Cipher.DECRYPT_MODE, iv, endpointId).doFinal(sealed), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | java.nio.BufferUnderflowException e) {
            throw new WebhookException("Could not decrypt the signing secret. Has the encryption key changed?", e);
        }
    }

    private Cipher cipher(int mode, byte[] iv, UUID endpointId) throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(mode, key, new GCMParameterSpec(128, iv));
        c.updateAAD(endpointId.toString().getBytes(StandardCharsets.UTF_8));
        return c;
    }
}
