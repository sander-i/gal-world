// SPDX-License-Identifier: MIT
package io.github.sander_i.auth;

import io.github.sander_i.deploy.DeploySecurity;
import io.github.sander_i.i18n.I18n;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

@RestController
@RequestMapping("/api/admin/auth-module")
class AuthModuleAdminController {
    private final AuthModuleService service;
    private final DeploySecurity security;
    private record Confirmation(String token, String ip, boolean purge, Instant expires) {}
    private final AtomicReference<Confirmation> pending = new AtomicReference<>();

    AuthModuleAdminController(AuthModuleService service, DeploySecurity security) {
        this.service = service;
        this.security = security;
    }

    @GetMapping
    Map<String, Object> status(HttpServletRequest request) {
        security.check(request);
        return service.info(true);
    }

    record Options(boolean purge, String confirmToken, String source, String packagePath, boolean overwrite) {}
    @PostMapping("/{action:install|enable|disable|uninstall|refresh}")
    ResponseEntity<?> action(@PathVariable String action, @RequestBody(required=false) Options options,
                             HttpServletRequest request) {
        security.check(request);
        boolean purge = options != null && options.purge();
        String ip = request.getRemoteAddr();
        if ("uninstall".equals(action)) {
            var challenge = pending.getAndSet(null);
            if (challenge == null || options == null || !challenge.ip.equals(ip) || challenge.purge != purge
                    || !challenge.token.equals(options.confirmToken) || Instant.now().isAfter(challenge.expires)) {
                String token = AuthModuleState.secret();
                pending.set(new Confirmation(token, ip, purge, Instant.now().plusSeconds(90)));
                return ResponseEntity.status(409).body(Map.of("message", I18n.t("请再次确认卸载"),
                        "confirmToken", token));
            }
        }
        service.operate(action, purge, ip, options == null ? null : options.source(),
                options == null ? null : options.packagePath(), options != null && options.overwrite());
        return ResponseEntity.ok(service.info(true));
    }
}
