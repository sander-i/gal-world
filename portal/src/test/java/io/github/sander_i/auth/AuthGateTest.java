// SPDX-License-Identifier: MIT
package io.github.sander_i.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.sander_i.config.PathConfig;
import io.github.sander_i.deploy.DeploySecurity;
import io.github.sander_i.repo.GameRepository;
import io.github.sander_i.security.WriteSecurity;
import io.github.sander_i.web.StreamProxyController;
import io.github.sander_i.web.StreamWsBridge;
import jakarta.websocket.server.HandshakeRequest;
import org.junit.jupiter.api.*;
import org.springframework.mock.web.*;
import org.springframework.test.util.ReflectionTestUtils;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AuthGateTest {
    AuthModuleService module = mock(AuthModuleService.class);
    ObjectMapper json = new ObjectMapper();
    AuthSessionVerifier verifier = new AuthSessionVerifier(json);
    AuthGate gate = new AuthGate(module,verifier,json);
    String key = AuthModuleState.secret();
    String token;
    @BeforeEach void setup() throws Exception {
        when(module.enabled()).thenReturn(true);
        when(module.running()).thenReturn(true);
        when(module.active("session")).thenReturn(true);
        when(module.signingSecret()).thenReturn(key);
        token = sign(7200);
    }

    String sign(long lifetime) throws Exception {
        return sign(lifetime, "USER");
    }

    String sign(long lifetime, String role) throws Exception {
        long now = Instant.now().getEpochSecond();
        byte[] bytes = json.writeValueAsBytes(Map.of("iat",now,"exp",now+lifetime,"sid","session",
                "sub","usr_1","username","player","role",role));
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(Base64.getUrlDecoder().decode(key),"HmacSHA256"));
        var enc = Base64.getUrlEncoder().withoutPadding();
        return enc.encodeToString(bytes) + "." + enc.encodeToString(mac.doFinal(bytes));
    }

    int status(MockHttpServletRequest req) throws Exception {
        var res = new MockHttpServletResponse();
        gate.preHandle(req,res,null);
        return res.getStatus();
    }

    @Test void verification() throws Exception {
        assertNotNull(verifier.verify(token,key));
        assertNull(verifier.verify(sign(-1),key));
        assertNull(verifier.verify("A"+token.substring(1),key));
        assertNull(verifier.verify(token,AuthModuleState.secret()));
        assertNull(verifier.verify("malformed",key));
    }

    @Test void exemptionsAndFailure() throws Exception {
        assertEquals(401,status(new MockHttpServletRequest("GET","/api/games")));
        when(module.running()).thenReturn(false);
        assertEquals(503,status(new MockHttpServletRequest("GET","/api/games")));
        for (String path : List.of("health","auth/status","auth/bootstrap","auth/login","auth/refresh",
                "auth/logout","deploy/status","admin/auth-module/disable","admin/settings")) {
            assertEquals(200,status(new MockHttpServletRequest("GET","/api/"+path)));
        }
        when(module.enabled()).thenReturn(false);
        assertEquals(200,status(new MockHttpServletRequest("POST","/api/games")));
    }

    @Test void csrfAndRevocation() throws Exception {
        var req = new MockHttpServletRequest("POST","/api/games");
        req.addHeader("Cookie","other=x; moeshelf_auth="+token);
        assertEquals(403,status(req));
        req.addHeader("X-MoeShelf-CSRF","1");
        req.addHeader("Origin","http://localhost");
        assertEquals(200,status(req));
        req.addHeader("Referer","http://localhost:8088/");
        assertEquals(403,status(req));
        req.removeHeader("Referer");
        when(module.active("session")).thenReturn(false);
        assertEquals(401,status(req));
    }

    @Test void accountFromVerifiedSessionControlsStreamAndLease() throws Exception {
        var saves = mock(io.github.sander_i.service.SaveService.class);
        gate = new AuthGate(module, verifier, json, saves);
        String cookies = "moeshelf_auth=" + token;
        var req = new MockHttpServletRequest("POST", "/api/games/demo/view/lease");
        req.setAttribute(org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE,
                "/api/games/{id}/view/lease");
        req.setAttribute(org.springframework.web.servlet.HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE,
                Map.of("id", "demo"));
        req.addHeader("Cookie", cookies);
        req.addHeader("X-MoeShelf-CSRF", "1");
        var context = new org.springframework.web.context.request.ServletRequestAttributes(req);
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(context);
        try {
            assertEquals(403, gate.streamStatus(cookies, "demo"));
            assertEquals(409, status(req));
            when(saves.owns("demo", "usr_1")).thenReturn(true);
            assertEquals(200, gate.streamStatus(cookies, "demo"));
            assertEquals(200, status(req));
            assertEquals("usr_1", CurrentUser.accountId());
            req.addHeader("X-MoeShelf-User", "usr_2");
            assertEquals(409, status(req));
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        }
    }

    @Test void maintenanceEndpointsRequireAdmin() throws Exception {
        MockHttpServletRequest meta = new MockHttpServletRequest("POST", "/api/games/demo/meta");
        meta.setAttribute(org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE,
                "/api/games/{id}/meta");
        meta.addHeader("Cookie", "moeshelf_auth=" + token);
        meta.addHeader("X-MoeShelf-CSRF", "1");
        assertEquals(403, status(meta));

        MockHttpServletRequest del = new MockHttpServletRequest("DELETE", "/api/games/demo");
        del.setAttribute(org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE,
                "/api/games/{id}");
        del.addHeader("Cookie", "moeshelf_auth=" + token);
        del.addHeader("X-MoeShelf-CSRF", "1");
        assertEquals(403, status(del));

        MockHttpServletRequest importReq = new MockHttpServletRequest("GET", "/api/games/import/candidates");
        importReq.setAttribute(org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE,
                "/api/games/import/candidates");
        importReq.addHeader("Cookie", "moeshelf_auth=" + token);
        assertEquals(403, status(importReq));

        MockHttpServletRequest companyWrite = new MockHttpServletRequest("PUT", "/api/companies/order");
        companyWrite.setAttribute(org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE,
                "/api/companies/order");
        companyWrite.addHeader("Cookie", "moeshelf_auth=" + token);
        companyWrite.addHeader("X-MoeShelf-CSRF", "1");
        assertEquals(403, status(companyWrite));

        MockHttpServletRequest updateApply = new MockHttpServletRequest("POST", "/api/update/apply");
        updateApply.setAttribute(org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE,
                "/api/update/apply");
        updateApply.addHeader("Cookie", "moeshelf_auth=" + token);
        updateApply.addHeader("X-MoeShelf-CSRF", "1");
        assertEquals(403, status(updateApply));

        // 普通读取仍放行
        MockHttpServletRequest list = new MockHttpServletRequest("GET", "/api/games");
        list.setAttribute(org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE,
                "/api/games");
        list.addHeader("Cookie", "moeshelf_auth=" + token);
        assertEquals(200, status(list));

        // 个人媒体偏好放行；媒体上传/删除需管理员
        MockHttpServletRequest mediaMode = new MockHttpServletRequest("POST", "/api/games/demo/media-mode");
        mediaMode.setAttribute(org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE,
                "/api/games/{id}/media-mode");
        mediaMode.addHeader("Cookie", "moeshelf_auth=" + token);
        mediaMode.addHeader("X-MoeShelf-CSRF", "1");
        assertEquals(200, status(mediaMode));

        MockHttpServletRequest mediaUpload = new MockHttpServletRequest("POST", "/api/games/demo/media/cover");
        mediaUpload.setAttribute(org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE,
                "/api/games/{id}/media/{kind}");
        mediaUpload.addHeader("Cookie", "moeshelf_auth=" + token);
        mediaUpload.addHeader("X-MoeShelf-CSRF", "1");
        assertEquals(403, status(mediaUpload));

        // 管理员角色放行
        String adminToken = sign(7200, "ADMIN");
        MockHttpServletRequest adminMeta = new MockHttpServletRequest("POST", "/api/games/demo/meta");
        adminMeta.setAttribute(org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE,
                "/api/games/{id}/meta");
        adminMeta.addHeader("Cookie", "moeshelf_auth=" + adminToken);
        adminMeta.addHeader("X-MoeShelf-CSRF", "1");
        assertEquals(200, status(adminMeta));
    }

    @Test void writeTokenSwitch() {
        var security = new WriteSecurity("private");
        ReflectionTestUtils.setField(security,"auth",module);
        security.check(new MockHttpServletRequest());
        when(module.enabled()).thenReturn(false);
        assertThrows(SecurityException.class, () -> security.check(new MockHttpServletRequest()));
    }

    @Test void streamAndHandshakeWithLeaseDisabled() throws Exception {
        var proxy = new StreamProxyController(mock(GameRepository.class),new PathConfig("."));
        ReflectionTestUtils.setField(proxy,"auth",gate);
        assertEquals(401,proxy.proxy("game",new MockHttpServletRequest()).getStatusCode().value());
        var bridge = new StreamWsBridge();
        bridge.setAuth(gate);
        bridge.setLeaseEnforce(false);
        try {
            var cfg = new StreamWsBridge.LeaseConfigurator();
            var req = mock(HandshakeRequest.class);
            assertThrows(SecurityException.class, () -> cfg.modifyHandshake(null,req,null));
            when(req.getHeaders()).thenReturn(Map.of("Cookie",List.of("moeshelf_auth="+token)));
            cfg.modifyHandshake(null,req,null);
            when(module.running()).thenReturn(false);
            assertThrows(SecurityException.class, () -> cfg.modifyHandshake(null,req,null));
            assertEquals(503,proxy.proxy("game",new MockHttpServletRequest()).getStatusCode().value());
        } finally { bridge.setAuth(null); bridge.setLeaseEnforce(true); }
    }

    @Test void authIntentCannotBeChangedThroughSettingsPatches() {
        var settings = mock(io.github.sander_i.service.SettingsService.class);
        var patch = Map.of("authModuleEnabled","true");
        var plain = new io.github.sander_i.web.SettingsController(settings);
        assertEquals(400, plain.update(patch).getStatusCode().value());
        var admin = new io.github.sander_i.web.AdminSettingsController(settings,
                new DeploySecurity(new PathConfig("."),"test-token","127.0.0.1/32"));
        var req = new MockHttpServletRequest();
        req.addHeader(DeploySecurity.HEADER, "test-token");
        assertEquals(400, admin.update(patch,req).getStatusCode().value());
        verify(settings,never()).update(any());
    }

    @Test void sessionCookieDoesNotPersistWithoutRemember() throws Exception {
        var auth = new AuthController(gate,module,mock(DeploySecurity.class));
        var res = new MockHttpServletResponse();
        when(module.request(eq("POST"),eq("login"),any(),isNull())).thenReturn(json.readTree("""
                {"accessToken":"token","user":{"username":"player"}}
                """));
        auth.login(new AuthController.Credentials("player","password",false),new MockHttpServletRequest(),res);
        var cookies = res.getHeaders("Set-Cookie");
        assertFalse(cookies.get(0).contains("Max-Age"));
        assertFalse(cookies.get(0).contains("Secure"));
        assertTrue(cookies.get(1).contains("Max-Age=0"));
    }

    @Test void cookiesAndAdmin() throws Exception {
        var deploy = new DeploySecurity(new PathConfig("."),"example","127.0.0.1/32");
        var auth = new AuthController(gate,module,deploy);
        var req = new MockHttpServletRequest("POST","/api/auth/login");
        req.setSecure(true);
        var res = new MockHttpServletResponse();
        when(module.request(eq("POST"),eq("login"),any(),isNull())).thenReturn(json.readTree("""
                {"accessToken":"secret-value","rememberToken":"remember-value","user":{"username":"player"}}
                """));
        var result = auth.login(new AuthController.Credentials("player","example123",true),req,res);
        assertFalse(json.writeValueAsString(result).contains("secret-value"));
        var cookies = res.getHeaders("Set-Cookie");
        assertEquals(2,cookies.size());
        for (String cookie : cookies) {
            assertTrue(cookie.contains("HttpOnly") && cookie.contains("SameSite=Lax") && cookie.contains("Secure"));
            assertTrue(cookie.contains("Max-Age=2592000"));
        }
        assertTrue(cookies.get(1).contains("Path=/api/auth"));
        req.addHeader("Cookie","moeshelf_auth="+token);
        var users = new AuthUserAdminController(module,gate,deploy);
        assertEquals(403, assertThrows(AuthProblem.class, () -> users.users(null,req)).status);
        assertThrows(SecurityException.class, () -> auth.bootstrap(null,req));
        req.addHeader(DeploySecurity.HEADER,"example");
        users.users(null,req);
        verify(module).request("POST","users",null,"deploy");
        var logout = new MockHttpServletResponse();
        auth.logout(req,logout);
        assertTrue(logout.getHeaders("Set-Cookie").stream().allMatch(v -> v.contains("Max-Age=0")));
    }
}
