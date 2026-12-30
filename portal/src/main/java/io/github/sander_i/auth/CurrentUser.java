// SPDX-License-Identifier: MIT
package io.github.sander_i.auth;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

/** 仅由 AuthGate 在验签及撤销检查后写入。无登录模式和后台任务没有请求账号。 */
public record CurrentUser(String id, boolean admin) {
    private static final String ATTRIBUTE = CurrentUser.class.getName();

    static CurrentUser bind(HttpServletRequest request, AuthSessionVerifier.User user) {
        CurrentUser current = new CurrentUser(user.id(), "ADMIN".equals(user.role()));
        request.setAttribute(ATTRIBUTE, current);
        return current;
    }

    public static CurrentUser get() {
        var request = RequestContextHolder.getRequestAttributes();
        return request == null ? null : (CurrentUser) request.getAttribute(ATTRIBUTE, RequestAttributes.SCOPE_REQUEST);
    }

    public static boolean isRequest() {
        return RequestContextHolder.getRequestAttributes() != null;
    }

    public static String accountId() {
        CurrentUser user = get();
        return user == null ? null : user.id;
    }
}
