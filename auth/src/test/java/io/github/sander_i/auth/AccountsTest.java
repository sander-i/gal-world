// SPDX-License-Identifier: MIT
package io.github.sander_i.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Base64;
import static io.github.sander_i.auth.Accounts.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={"spring.datasource.url=jdbc:h2:mem:auth;DB_CLOSE_DELAY=-1",
        "moeshelf.auth.token=0123456789012345678901234567890123456789012",
        "moeshelf.auth.signing=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"})
@AutoConfigureMockMvc
class AccountsTest {
    @Autowired Accounts accounts;
    @Autowired JdbcTemplate db;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    final Input root = input("Owner");
    Input input(String name) { return new Input(name, "password123", "USER", true, true, "localhost"); }

    @BeforeEach void setup() {
        db.update("DELETE FROM accounts");
        accounts.create(null, root, true);
    }

    @Test void moduleTokenAndPublicFields() throws Exception {
        mvc.perform(get("/internal/health")).andExpect(status().isForbidden());
        mvc.perform(get("/internal/users").header("X-MoeShelf-Module-Token","0123456789012345678901234567890123456789012")
                    .header("X-MoeShelf-Actor", "deploy"))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].role").value("ADMIN"))
                .andExpect(jsonPath("$[0].initialAdmin").value(true))
                .andExpect(jsonPath("$[0].passwordHash").doesNotExist());
        assertTrue(db.queryForObject("SELECT password_hash FROM accounts", String.class).startsWith("$2a$10$"));
    }

    @Test void bootstrapAndAdmin() throws Exception {
        assertEquals("INITIALIZED", assertThrows(Failure.class, () -> accounts.create(null, root, true)).code);
        assertEquals("DUPLICATE", assertThrows(Failure.class, () -> accounts.create("deploy", input("owner"), false)).code);
        var admin = accounts.users("deploy").get(0);
        assertThrows(Failure.class, () -> accounts.change("deploy", admin.id(), null));
        var second = accounts.create("deploy", input("player"), false);
        assertTrue(second.id().matches("usr_[0-9A-HJKMNP-TV-Z]{16}"));
        var login = accounts.login(input("PLAYER"));
        var sid = json.readTree(Base64.getUrlDecoder().decode(login.accessToken().split("[.]")[0])).get("sid").asText();
        assertThrows(Failure.class, () -> accounts.create(sid, input("new"), false));
        assertThrows(Failure.class, () -> accounts.change(sid, second.id(), input("other")));
        accounts.change("deploy", second.id(), new Input(null, null, null, false, false, null));
        assertTrue(accounts.active().isEmpty());
        assertThrows(Failure.class, () -> accounts.login(input("player")));
        assertThrows(Failure.class, () -> accounts.refresh(login.rememberToken()));
    }

    @Test void initialAdminIsProtectedEvenWithAnotherAdmin() {
        var owner = accounts.users("deploy").get(0);
        var other = accounts.create("deploy", new Input("Other", "password123", "ADMIN", true, false, null), false);
        assertFalse(other.initialAdmin());
        var disable = new Input(null, null, null, false, false, null);
        assertEquals("INITIAL_ADMIN", assertThrows(Failure.class,
                () -> accounts.change("deploy", owner.id(), disable)).code);
        assertEquals("INITIAL_ADMIN", assertThrows(Failure.class,
                () -> accounts.change("deploy", owner.id(), null)).code);
        assertTrue(accounts.login(root).user().enabled());
        assertFalse(accounts.change("deploy", other.id(), disable).enabled());
        accounts.change("deploy", other.id(), null);
    }

    @Test void legacyDatabaseMarksTheFirstAdminOnceEvenWhenCreationTimesTie() {
        var owner = accounts.users("deploy").get(0);
        var other = accounts.create("deploy", new Input("Another", "password123", "ADMIN", true, false, null), false);
        db.update("UPDATE accounts SET created_at=1");
        db.execute("ALTER TABLE accounts DROP COLUMN initial_admin");
        var schema = new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("schema.sql"));
        schema.execute(db.getDataSource());
        db.update("UPDATE accounts SET created_at=0 WHERE id=?", other.id());
        schema.execute(db.getDataSource());
        assertEquals(java.util.List.of(owner.id()), accounts.users("deploy").stream()
                .filter(User::initialAdmin).map(User::id).toList());
    }

    @Test void rotationAndReplayRevocationAreDurable() {
        Login login = accounts.login(root);
        Login fresh = accounts.refresh(login.rememberToken());
        assertNotEquals(login.rememberToken(), fresh.rememberToken());
        assertTrue(db.queryForList("SELECT digest FROM remember_tokens", String.class).stream().allMatch(h -> h.length()==64));
        assertThrows(Failure.class, () -> accounts.refresh(login.rememberToken()));
        assertTrue(accounts.active().isEmpty());
        assertThrows(Failure.class, () -> accounts.refresh(fresh.rememberToken()));
    }

    @Test void logoutAndReset() {
        Login login = accounts.login(root);
        accounts.logout(null, login.rememberToken());
        assertThrows(Failure.class, () -> accounts.refresh(login.rememberToken()));
        Login second = accounts.login(root);
        accounts.change("deploy", second.user().id(), new Input(null, "changed123", null, null, false, null));
        assertTrue(accounts.active().isEmpty());
        assertThrows(Failure.class, () -> accounts.login(root));
    }

    @Test void passwordAndUsernameBounds() {
        for (String name : java.util.List.of("ab", "bad.name", "a".repeat(33))) {
            assertEquals("USERNAME",assertThrows(Failure.class, () -> accounts.create("deploy",input(name),false)).code);
        }
        for (String password : java.util.List.of("1234567", "密".repeat(25))) {
            var invalid = new Input("player",password,"USER",true,false,"localhost");
            assertEquals("PASSWORD",assertThrows(Failure.class, () -> accounts.create("deploy",invalid,false)).code);
        }
    }

    @Test void disableAndRevokeAllCannotRestoreRememberedAccess() {
        var input = new Input("player","password123","USER",true,false,"localhost");
        accounts.create("deploy", input, false);
        assertNull(accounts.login(input).rememberToken());
        var login = accounts.login(root);
        accounts.revokeAll();
        assertTrue(accounts.active().isEmpty());
        assertThrows(Failure.class, () -> accounts.refresh(login.rememberToken()));
    }

    @Test void uniformFailureAndThrottle() {
        for (int i=0; i<6; i++) {
            var failure = assertThrows(Failure.class, () -> accounts.login(input("missing")));
            assertEquals("LOGIN", failure.code);
            assertEquals(i<5 ? 401 : 429, failure.status);
        }
    }
}
