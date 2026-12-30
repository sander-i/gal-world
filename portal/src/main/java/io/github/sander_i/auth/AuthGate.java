// SPDX-License-Identifier: MIT
package io.github.sander_i.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.sander_i.deploy.DeploySecurity;
import io.github.sander_i.i18n.I18n;
import io.github.sander_i.service.SaveService;
import jakarta.servlet.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

import java.io.IOException;
import java.net.URI;
import java.util.Map;
import java.util.Set;

@Component
public class AuthGate implements HandlerInterceptor {
    static final String ACCESS = "moeshelf_auth", REMEMBER = "moeshelf_remember";
    static final String LEGACY_ACCESS = "galworld_auth", LEGACY_REMEMBER = "galworld_remember";
    static final String CSRF_HEADER = "X-MoeShelf-CSRF", LEGACY_CSRF_HEADER = "X-GalWorld-CSRF";
    private static final Set<String> PUBLIC = Set.of("/api/health", "/api/auth/status", "/api/auth/login",
            "/api/auth/logout", "/api/auth/refresh", "/api/auth/bootstrap");
    private final AuthModuleService module;
    private final AuthSessionVerifier verifier;
    private final ObjectMapper json;
    private final SaveService saves;

    public AuthGate(AuthModuleService module, AuthSessionVerifier verifier, ObjectMapper json) {
        this(module, verifier, json, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AuthGate(AuthModuleService module, AuthSessionVerifier verifier, ObjectMapper json, SaveService saves) {
        this.module = module;
        this.verifier = verifier;
        this.json = json;
        this.saves = saves;
    }

    static String cookie(String header, String name) {
        if (header == null) return null;
        for (String part : header.split(";")) {
            String value = part.trim();
            if (value.startsWith(name + "=")) return value.substring(name.length() + 1);
        }
        return null;
    }

    AuthSessionVerifier.Session session(String cookies) {
        if (!module.running()) return null;
        String token = cookie(cookies, ACCESS);
        if (token == null) token = cookie(cookies, LEGACY_ACCESS);
        var signed = verifier.verify(token, module.signingSecret());
        return signed != null && module.active(signed.sid()) ? signed : null;
    }

    public int streamStatus(String cookies) {
        return streamStatus(cookies, null);
    }

    public int streamStatus(String cookies, String gameId) {
        String user = null;
        if (module.enabled()) {
            if (!module.running()) return 503;
            var verified = session(cookies);
            if (verified == null) return 401;
            user = verified.user().id();
        }
        return saves == null || saves.owns(gameId, user) ? 200 : 403;
    }

    private boolean checkGame(HttpServletRequest req, HttpServletResponse res, String path, CurrentUser user)
            throws IOException {
        if (saves == null || !path.startsWith("/api/games/{id}/")) return true;
        var vars = (Map<?, ?>) req.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        if (vars == null || !(vars.get("id") instanceof String id)) return true;
        if (path.endsWith("/saves/dirs") || path.endsWith("/saves/files")) {
            if (user != null && !user.admin()) return deny(res, 403, I18n.t("需要管理员权限"));
        }
        if (path.contains("/view/lease") || path.endsWith("/playtime/heartbeat")
                || path.endsWith("/playtime/leave") || path.endsWith("/window")
                || path.endsWith("/session/diagnostics")) {
            if (!saves.owns(id, user == null ? null : user.id())) {
                return deny(res, 409, I18n.t("其他账号正在游玩，请等待游戏关闭"));
            }
        }
        return true;
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) throws IOException {
        Object pattern = req.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        String path = pattern == null ? req.getRequestURI() : pattern.toString();
        if (module.enabled() || path.startsWith("/api/auth/") || path.startsWith("/api/admin/auth")) res.setHeader("Cache-Control","no-store");
        if (!module.enabled()) {
            if (req.getHeader("X-MoeShelf-User") != null && !PUBLIC.contains(path)
                    && !path.startsWith("/api/admin/") && !path.startsWith("/api/deploy/")) {
                return deny(res, 409, I18n.t("账号已切换，请刷新页面"));
            }
            return checkGame(req, res, path, null);
        }
        boolean users = path.startsWith("/api/admin/auth/users");
        if (path.startsWith("/api/deploy/") || (path.startsWith("/api/admin/") && !users)
                || (users && req.getHeader(DeploySecurity.HEADER) != null)) return true;
        boolean write = !"GET".equals(req.getMethod()) && !"HEAD".equals(req.getMethod());
        if (write && (!sameOrigin(req, "Origin") || !sameOrigin(req, "Referer"))) {
            return deny(res, 403, I18n.t("请求来源不匹配"));
        }
        if (PUBLIC.contains(path)) return true;
        if (!module.running()) return deny(res, 503, I18n.t("登录模块不可用"));
        var verified = session(req.getHeader("Cookie"));
        if (verified == null) return deny(res, 401, I18n.t("请重新登录"));
        // 另一标签页可能已切换账号。旧页面不得用新 Cookie 写入原账号的表单。
        String expected = req.getHeader("X-MoeShelf-User");
        if (expected != null && !expected.equals(verified.user().id())) {
            return deny(res, 409, I18n.t("账号已切换，请刷新页面"));
        }
        if (write && !"1".equals(req.getHeader(CSRF_HEADER)) && !"1".equals(req.getHeader(LEGACY_CSRF_HEADER))) {
            return deny(res, 403, I18n.t("缺少 CSRF 请求头"));
        }
        var user = CurrentUser.bind(req, verified.user());
        if (!user.admin() && adminOnly(req, path)) {
            return deny(res, 403, I18n.t("需要管理员权限"));
        }
        return checkGame(req, res, path, user);
    }

    /**
     * 维护类接口：仅管理员角色可用。无登录模式（user == null）不经过这里，
     * 沿用写接口令牌 / 部署令牌保护。
     */
    private boolean adminOnly(HttpServletRequest req, String path) {
        String method = req.getMethod();
        boolean write = !"GET".equals(method) && !"HEAD".equals(method);
        if (path.startsWith("/api/games/import")) return true;
        if (path.equals("/api/update/apply") || path.equals("/api/update/status")) return true;
        if (path.startsWith("/api/companies") || path.startsWith("/api/localization-groups")
                || path.startsWith("/api/tags")) return write;
        if (path.equals("/api/games/scan")) return true;
        if (path.equals("/api/games/{id}")) return "DELETE".equals(method);
        if (path.equals("/api/games/{id}/edit") || path.equals("/api/games/{id}/exes")) return true;
        if (path.equals("/api/games/{id}/meta")) return write;
        if ((path.equals("/api/games/{id}/media") || path.startsWith("/api/games/{id}/media/")
                || path.equals("/api/games/{id}/icon")
                || path.equals("/api/games/{id}/relations/order")) && write) return true;
        return false;
    }

    private boolean sameOrigin(HttpServletRequest request, String header) {
        String value = request.getHeader(header);
        if (value == null) return true;
        try {
            var origin = URI.create(value);
            int port = origin.getPort() >= 0 ? origin.getPort() : ("https".equalsIgnoreCase(origin.getScheme()) ? 443 : 80);
            return origin.getUserInfo() == null && request.getScheme().equalsIgnoreCase(origin.getScheme())
                    && request.getServerName().equalsIgnoreCase(origin.getHost()) && port == request.getServerPort();
        } catch (IllegalArgumentException e) { return false; }
    }

    private boolean deny(HttpServletResponse res, int status, String message) throws IOException {
        res.setStatus(status);
        if (status == 503) res.setHeader("X-MoeShelf-Auth","unavailable");
        res.setContentType("application/json;charset=UTF-8");
        res.setHeader("Cache-Control", "no-store");
        json.writeValue(res.getOutputStream(), Map.of("message", message));
        return false;
    }
}
