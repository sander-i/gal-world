// SPDX-License-Identifier: MIT
package io.github.sander_i.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;

@Component
public class AuthSessionVerifier {
    record User(String id, String username, String role) {}
    record Session(String sid, User user) {}
    private final ObjectMapper json;
    AuthSessionVerifier(ObjectMapper json) { this.json = json; }

    Session verify(String token, String secret) {
        if (token == null || token.length() > 2048 || secret == null || secret.isEmpty()) return null;
        try {
            var parts = token.split("[.]", -1);
            if (parts.length != 2) return null;
            var decoder = Base64.getUrlDecoder();
            byte[] payload = decoder.decode(parts[0]);
            var canonical = Base64.getUrlEncoder().withoutPadding();
            byte[] tag = decoder.decode(parts[1]);
            if (!canonical.encodeToString(payload).equals(parts[0]) || !canonical.encodeToString(tag).equals(parts[1])) return null;
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(decoder.decode(secret), "HmacSHA256"));
            if (!MessageDigest.isEqual(mac.doFinal(payload), tag)) return null;
            var node = json.readTree(payload);
            long now = Instant.now().getEpochSecond();
            long issued = node.path("iat").asLong(-1), expires = node.path("exp").asLong();
            if (expires <= now || issued < 0 || issued > now || expires - issued > 7200) return null;
            String role = node.path("role").asText();
            if (!role.equals("USER") && !role.equals("ADMIN")) return null;
            String sid = node.path("sid").asText();
            String id = node.path("sub").asText();
            String name = node.path("username").asText();
            if (sid.isBlank() || !id.matches("usr_[A-Z0-9]{1,16}") || name.isBlank()) return null;
            return new Session(sid, new User(id, name, role));
        } catch (Exception ignored) { return null; }
    }
}
