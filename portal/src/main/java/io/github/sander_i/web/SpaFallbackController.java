/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 sander
 */

package io.github.sander_i.web;

import io.github.sander_i.service.SettingsService;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

import java.util.Set;

/**
 * SPA 路由回退：前端是单页应用，直接访问 /game/xxx 或 /play/xxx 时
 * 服务器上没有对应文件，交回 index.html 由前端路由处理。
 * /api/** 不在此列。
 *
 * index.html 必须禁缓存：它引用带内容哈希的 JS/CSS，哈希变了文件名就变，
 * 但浏览器若缓存了 index.html 本身，就会一直指向上一次的旧 JS。
 * 用户在游戏页里按 Ctrl+F5 会被游戏吞掉（Selkies 绑了这些快捷键），
 * 没法手动硬刷新——只能靠这里保证入口页永远最新。
 *
 * 路径清单必须与 frontend/src/router.js 的路由一致：漏一条，直接访问或
 * 刷新那一页就会落到 Spring 的 404 白页。刻意不写 {@code /**}——
 * 那会把 /assets/*、/favicon.svg 这些静态资源也一起接管，导致样式与脚本 404。
 */
@Controller
public class SpaFallbackController {

    /** 站点默认主题 Cookie：index.html 的内联脚本要在挂载前读到它，必须非 HttpOnly */
    static final String THEME_COOKIE = "moeshelf_default_theme";

    /** 与 SettingsService 的主题白名单一致；这里是写 Cookie 前的最后一道校验 */
    private static final Set<String> THEMES =
            Set.of("obsidian", "midnight", "sakura", "paper",
                    "celadon", "seasalt", "lilac", "peach");

    private final SettingsService settings;

    public SpaFallbackController(SettingsService settings) {
        this.settings = settings;
    }

    @GetMapping({
            "/",
            "/games", "/games/**",
            "/game/**",
            "/play/**",
            "/running",
            "/login",
            "/desktop-only",
            "/settings",
            "/admin",
            "/companies",
            "/localization-groups",
            "/tags",
    })
    public String index(HttpServletResponse res) {
        res.setHeader("Cache-Control", "no-store, must-revalidate");
        res.setHeader("Pragma", "no-cache");
        res.setDateHeader("Expires", 0);
        res.addHeader("Set-Cookie", themeCookie());
        return "forward:/index.html";
    }

    /**
     * 站点默认主题 Cookie。
     *
     * 值必须先在白名单里核对再拼进响应头：头注入的入口通常就是「把库里的字符串
     * 原样塞进 Set-Cookie」。settings.defaultTheme() 已经做过回退，这里再校验一次，
     * 保证即使将来有人绕过 SettingsService 直接写库，也不会下发带换行的头。
     *
     * 非 HttpOnly 是刻意的：index.html 的防闪脚本在模块脚本之前同步执行，
     * 只能靠 document.cookie 读取；它只是主题 id，不含任何凭据。
     */
    private String themeCookie() {
        String theme = settings.defaultTheme();
        if (!THEMES.contains(theme)) {
            theme = "paper";
        }
        return THEME_COOKIE + "=" + theme + "; Path=/; SameSite=Lax";
    }
}
