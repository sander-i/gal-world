// SPDX-License-Identifier: MIT
package io.github.sander_i.auth;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.sander_i.deploy.DeploySecurity;
import io.github.sander_i.i18n.I18n;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/admin/auth/users")
class AuthUserAdminController {
    private static final Logger log = LoggerFactory.getLogger(AuthUserAdminController.class);
    private final AuthModuleService module;
    private final AuthGate gate;
    private final DeploySecurity security;

    AuthUserAdminController(AuthModuleService module, AuthGate gate, DeploySecurity security) {
        this.module = module;
        this.gate = gate;
        this.security = security;
    }

    @RequestMapping(method={RequestMethod.GET, RequestMethod.POST})
    JsonNode users(@RequestBody(required=false) JsonNode input, HttpServletRequest req) {
        return dispatch(req, "users", input);
    }

    @RequestMapping(value="/{id:usr_[A-Z0-9]+}", method={RequestMethod.PATCH, RequestMethod.DELETE})
    JsonNode change(@PathVariable String id, @RequestBody(required=false) JsonNode input, HttpServletRequest req) {
        return dispatch(req, "users/" + id, input);
    }

    private JsonNode dispatch(HttpServletRequest req, String path, JsonNode body) {
        String actor;
        if (req.getHeader(DeploySecurity.HEADER) != null) {
            security.check(req);
            actor = "deploy";
        } else {
            var session = gate.session(req.getHeader("Cookie"));
            if (session == null || !"ADMIN".equals(session.user().role()))
                throw new AuthProblem(403, I18n.t("需要管理员权限"));
            actor = session.sid();
        }
        String method = req.getMethod();
        if ("HEAD".equals(method)) method = "GET";
        if (!"GET".equals(method)) {
            log.info("auth action={} target={} passwordReset={} remote={}", method, path,
                    "PATCH".equals(method) && body != null && body.has("password"), req.getRemoteAddr());
        }
        return module.request(method, path, body, actor);
    }
}
