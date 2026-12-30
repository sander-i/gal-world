// SPDX-License-Identifier: MIT
package io.github.sander_i.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import static java.nio.charset.StandardCharsets.UTF_8;

@Component
final class SessionTokens {
    private static final String ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private final SecretKeySpec key;
    private final ObjectMapper json;
    final String keyId;

    SessionTokens(ObjectMapper json, @Value("${moeshelf.auth.signing}") String secret) {
        this.json = json;
        byte[] bytes = Base64.getUrlDecoder().decode(secret);
        if (bytes.length != 32) throw new IllegalArgumentException("SIGNING_KEY");
        key = new SecretKeySpec(bytes, "HmacSHA256");
        keyId = digest(secret);
    }

    static String userId() {
        var id = new StringBuilder("usr_");
        for (int i = 0; i < 16; i++) id.append(ALPHABET.charAt(RANDOM.nextInt(32)));
        return id.toString();
    }

    static String random() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return ENCODER.encodeToString(bytes);
    }

    static String digest(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(UTF_8)));
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    String sign(String sid, Accounts.User user, long issued, long expires) {
        try {
            byte[] payload = json.writeValueAsBytes(Map.of("sid", sid, "sub", user.id(), "role", user.role(),
                    "username", user.username(), "iat", issued, "exp", expires));
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return ENCODER.encodeToString(payload) + "." + ENCODER.encodeToString(mac.doFinal(payload));
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
}
