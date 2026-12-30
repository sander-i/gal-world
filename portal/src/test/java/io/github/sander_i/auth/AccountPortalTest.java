// SPDX-License-Identifier: MIT
package io.github.sander_i.auth;

import io.github.sander_i.domain.Game;
import io.github.sander_i.repo.GameRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 真实 MVC 拦截器和 H2，只有独立登录进程与验签使用替身。 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:accountPortal;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
class AccountPortalTest {
    @TempDir static Path root;
    @DynamicPropertySource static void paths(DynamicPropertyRegistry registry) {
        registry.add("moeshelf.root", () -> root.toString());
    }

    @MockBean AuthModuleService module;
    @MockBean AuthSessionVerifier verifier;
    @Autowired MockMvc mvc;
    @Autowired GameRepository games;

    @Test void mediaPreferencesArePrivateForLongIdsFromExistingGameEnvs() throws Exception {
        when(module.enabled()).thenReturn(true);
        when(module.running()).thenReturn(true);
        when(module.signingSecret()).thenReturn("test");
        Game game = new Game();
        game.setId("g".repeat(64));
        game.setName("Imported");
        games.save(game);
        String path = "/api/games/" + game.getId();
        for (String id : List.of("A", "B")) {
            var user = new AuthSessionVerifier.User("usr_" + id.repeat(16), id, "USER");
            when(verifier.verify(id, "test")).thenReturn(new AuthSessionVerifier.Session(id, user));
            when(module.active(id)).thenReturn(true);
            mvc.perform(post(path + "/media-mode").header("Cookie", "moeshelf_auth=" + id)
                            .header("X-MoeShelf-CSRF", "1").contentType("application/json")
                            .content(id.equals("A") ? "{\"mode\":\"cover\"}" : "{\"mode\":\"cg\"}"))
                    .andExpect(status().isOk());
        }
        mvc.perform(get(path).header("Cookie", "moeshelf_auth=A"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.mediaMode").value("cover"));
        mvc.perform(get(path).header("Cookie", "moeshelf_auth=B"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.mediaMode").value("cg"));
    }

    @Test void settingsAndArchivePathsFollowTheVerifiedSessionOnEveryRequest() throws Exception {
        when(module.enabled()).thenReturn(true);
        when(module.running()).thenReturn(true);
        when(module.status()).thenReturn("ENABLED");
        when(module.signingSecret()).thenReturn("test");
        for (String id : List.of("A", "B")) {
            var user = new AuthSessionVerifier.User("usr_" + id, id, "USER");
            when(verifier.verify(id, "test")).thenReturn(new AuthSessionVerifier.Session(id, user));
            when(module.active(id)).thenReturn(true);
        }
        String a = "moeshelf_auth=A", b = "moeshelf_auth=B";
        mvc.perform(post("/api/settings").header("Cookie", a).header("X-MoeShelf-CSRF", "1")
                        .contentType("application/json").content("{\"switchMode\":\"tab\",\"idleStopMinutes\":\"20\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.switchMode").value("tab"));
        mvc.perform(get("/api/settings").header("Cookie", b)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.switchMode").value("page"))
                .andExpect(jsonPath("$.idleStopMinutes").value("0"))
                .andExpect(jsonPath("$['usr_A:switchMode']").doesNotExist());
        mvc.perform(get("/api/settings").header("Cookie", a))
                .andExpect(jsonPath("$.idleStopMinutes").value("20"));

        Game game = new Game();
        game.setId("demo");
        game.setName("Demo");
        games.save(game);
        var dir = Files.createDirectories(root.resolve("data/saves/demo/usr_A/backups"));
        Files.writeString(dir.resolve("personal.tar.gz"), "private");
        String saves = "/api/games/demo/saves";
        mvc.perform(get(saves + "/personal.tar.gz/file").header("Cookie", a))
                .andExpect(status().isOk()).andExpect(content().string("private"));
        mvc.perform(get(saves + "/personal.tar.gz/file").header("Cookie", b)).andExpect(status().isBadRequest());
        mvc.perform(get(saves).header("Cookie", b)).andExpect(jsonPath("$.backups").isEmpty());
        mvc.perform(put(saves + "/dirs").header("Cookie", b).header("X-MoeShelf-CSRF", "1")
                        .contentType("application/json").content("{\"dirs\":[\"other\"]}"))
                .andExpect(status().isForbidden());
        Files.writeString(dir.getParent().getParent().resolve("owner"), "usr_A");
        mvc.perform(post("/api/games/demo/view/lease").header("Cookie", b).header("X-MoeShelf-CSRF", "1")
                        .contentType("application/json").content("{\"clientId\":\"device\"}"))
                .andExpect(status().isConflict());
    }
}
