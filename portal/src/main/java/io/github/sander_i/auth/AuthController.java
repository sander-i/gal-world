// SPDX-License-Identifier: MIT
package io.github.sander_i.auth;

import io.github.sander_i.deploy.DeploySecurity;
import io.github.sander_i.i18n.I18n;
import jakarta.servlet.http.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseCookie;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.Map;
import static io.github.sander_i.auth.AuthGate.*;

@RestController
@RequestMapping("/api/auth")
class AuthController {
    private static final Logger log = LoggerFactory.getLogger(AuthController.class);
    private static final long MONTH = 30L * 86400;
    private final AuthGate gate;
    private final AuthModuleService module;
    private final DeploySecurity security;

    AuthController(AuthGate gate, AuthModuleService module, DeploySecurity security) {
        this.gate = gate;
        this.module = module;
        this.security = security;
    }

    @GetMapping("/status")
    Map<String, Object> status(HttpServletRequest request) {
        var data = module.info(false);
        var session = gate.session(request.getHeader("Cookie"));
        data.put("user", session == null ? null : session.user());
        return data;
    }

    @GetMapping("/me")
    AuthSessionVerifier.User me(HttpServletRequest request) {
        var session = gate.session(request.getHeader("Cookie"));
        if (session == null) throw new AuthProblem(401, I18n.t("请重新登录"));
        return session.user();
    }

    record Credentials(String username, String password, boolean remember) {}
    @PostMapping("/bootstrap")
    Object bootstrap(@RequestBody Credentials input, HttpServletRequest request) {
        security.check(request);
        log.info("auth action=bootstrap remote={}", request.getRemoteAddr());
        return module.request("POST", "bootstrap", input, null);
    }

    @PostMapping("/login")
    Object login(@RequestBody Credentials input, HttpServletRequest req, HttpServletResponse res) {
        var body = new HashMap<String, Object>();
        body.put("username", input.username);
        body.put("password", input.password);
        body.put("remember", input.remember);
        body.put("ip", req.getRemoteAddr());
        body.put("userAgent", req.getHeader("User-Agent"));
        try {
            var result = issue("login", body, req, res);
            log.info("auth action=login ok=true remote={}", req.getRemoteAddr());
            return result;
        } catch (AuthProblem problem) {
            log.info("auth action=login ok=false remote={}", req.getRemoteAddr());
            throw problem;
        }
    }

    @PostMapping("/refresh")
    Object refresh(HttpServletRequest req, HttpServletResponse res) {
        String remember = cookie(req.getHeader("Cookie"), REMEMBER);
        if (remember == null) remember = cookie(req.getHeader("Cookie"), LEGACY_REMEMBER);
        if (remember == null) throw new AuthProblem(401, I18n.t("请重新登录"));
        try {
            return issue("refresh", Map.of("rememberToken", remember), req, res);
        } catch (AuthProblem problem) {
            if (problem.status == 401) clear(req, res);
            throw problem;
        }
    }

    private Object issue(String path, Object body, HttpServletRequest req, HttpServletResponse res) {
        var result = module.request("POST", path, body, null);
        String remember = result.path("rememberToken").asText("");
        set(req, res, ACCESS, result.required("accessToken").asText(), remember.isEmpty() ? -1 : MONTH);
        set(req, res, REMEMBER, remember, remember.isEmpty() ? 0 : MONTH);
        return Map.of("user", result.required("user"));
    }

    @PostMapping("/logout")
    void logout(HttpServletRequest req, HttpServletResponse res) {
        clear(req, res);
        if (!module.enabled()) return;
        var cookies = req.getHeader("Cookie");
        var session = gate.session(cookies);
        var body = new HashMap<String, String>();
        if (session != null) body.put("sid", session.sid());
        String dropped = cookie(cookies, REMEMBER);
        if (dropped == null) dropped = cookie(cookies, LEGACY_REMEMBER);
        body.put("rememberToken", dropped);
        module.request("POST", "logout", body, null);
        log.info("auth action=logout remote={}", req.getRemoteAddr());
    }

    private void clear(HttpServletRequest req, HttpServletResponse res) {
        set(req, res, ACCESS, "", 0);
        set(req, res, REMEMBER, "", 0);
        set(req, res, LEGACY_ACCESS, "", 0);
        set(req, res, LEGACY_REMEMBER, "", 0);
    }

    private void set(HttpServletRequest req, HttpServletResponse res, String name, String value, long seconds) {
        String path = ACCESS.equals(name) || LEGACY_ACCESS.equals(name) ? "/" : "/api/auth";
        res.addHeader("Set-Cookie", ResponseCookie.from(name, value).path(path)
                .httpOnly(true).secure(req.isSecure()).sameSite("Lax").maxAge(seconds).build().toString());
    }
}
