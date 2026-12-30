// SPDX-License-Identifier: MIT
package io.github.sander_i.auth;

import io.github.sander_i.i18n.I18n;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

class AuthProblem extends RuntimeException {
    final int status;
    AuthProblem(int status, String message) { super(message); this.status = status; }

    static AuthProblem unavailable() { return new AuthProblem(503, I18n.t("登录模块不可用")); }

    static AuthProblem internal(int status, String code) {
        return new AuthProblem(status, switch (code) {
            case "LOGIN" -> I18n.t("用户名或密码错误");
            case "SESSION" -> I18n.t("请重新登录");
            case "USERNAME" -> I18n.t("用户名限 3–32 位英文字母、数字、下划线或连字符");
            case "PASSWORD" -> I18n.t("密码至少 8 个字符，最多 72 个 UTF-8 字节");
            case "DUPLICATE" -> I18n.t("用户名已存在");
            case "INITIALIZED" -> I18n.t("管理员已初始化");
            case "BOOTSTRAP" -> I18n.t("请先初始化管理员");
            case "ADMIN" -> I18n.t("需要管理员权限");
            case "LAST_ADMIN" -> I18n.t("必须保留至少一位可用管理员");
            case "INITIAL_ADMIN" -> I18n.t("初始管理员不能禁用或删除");
            case "ROLE" -> I18n.t("无效的用户角色");
            case "MISSING" -> I18n.t("用户不存在");
            default -> I18n.t("登录模块请求失败");
        });
    }
}

@RestControllerAdvice(basePackageClasses=AuthProblem.class)
class AuthErrors {
    @ExceptionHandler(AuthProblem.class)
    ResponseEntity<?> error(AuthProblem e) {
        return ResponseEntity.status(e.status).body(Map.of("message", e.getMessage()));
    }

    @ExceptionHandler(SecurityException.class)
    ResponseEntity<?> denied(SecurityException e) {
        return ResponseEntity.status(403).body(Map.of("message", e.getMessage()));
    }
}
