// SPDX-License-Identifier: MIT
package io.github.sander_i.auth;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.server.ConfigurableServletWebServerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.InetAddress;
import java.security.MessageDigest;
import static java.nio.charset.StandardCharsets.UTF_8;

@SpringBootApplication
public class AuthApplication {
    public static void main(String[] args) {
        var portal = ProcessHandle.current().parent();
        var context = SpringApplication.run(AuthApplication.class, args);
        // A crashed Portal cannot leave a detached listener or a locked H2 database.
        portal.ifPresent(parent -> parent.onExit().thenRun(context::close));
    }

    @Bean
    WebServerFactoryCustomizer<ConfigurableServletWebServerFactory> loopback() throws IOException {
        var address = InetAddress.getByName("127.0.0.1");
        return factory -> factory.setAddress(address);
    }

    @Bean
    OncePerRequestFilter moduleAccess(@Value("${moeshelf.auth.token}") String token) {
        if (token.length() < 43) throw new IllegalArgumentException("MODULE_TOKEN");
        byte[] expected = token.getBytes(UTF_8);
        return new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                            FilterChain chain) throws ServletException, IOException {
                String value = request.getHeader("X-MoeShelf-Module-Token");
                if (value == null || !MessageDigest.isEqual(expected, value.getBytes(UTF_8))) {
                    response.setStatus(403);
                    return;
                }
                response.setHeader("Cache-Control", "no-store");
                chain.doFilter(request, response);
            }
        };
    }
}
