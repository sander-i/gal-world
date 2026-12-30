// SPDX-License-Identifier: MIT
package io.github.sander_i.service;

import io.github.sander_i.auth.CurrentUser;
import io.github.sander_i.config.PathConfig;
import io.github.sander_i.domain.Game;
import io.github.sander_i.domain.Setting;
import io.github.sander_i.i18n.I18nService;
import io.github.sander_i.repo.GameRepository;
import io.github.sander_i.repo.SettingRepository;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static io.github.sander_i.service.SessionService.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AccountIsolationTest {
    @TempDir Path root;
    PathConfig paths;
    SaveService saves;
    GameRepository games = mock(GameRepository.class);
    SessionManager manager = mock(SessionManager.class);
    final AtomicReference<State> state = new AtomicReference<>(State.STOPPED);
    SessionService sessions;

    private static void as(String id) {
        var request = new MockHttpServletRequest();
        if (id != null) request.setAttribute(CurrentUser.class.getName(), new CurrentUser(id, false));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    @AfterEach void clear() { RequestContextHolder.resetRequestAttributes(); }

    @BeforeEach void setup() throws Exception {
        paths = new PathConfig(root.toString());
        saves = new SaveService(paths, games);
        Files.createDirectories(paths.gameDir("g1"));
        Files.createDirectories(paths.gameDir("g2"));
        when(manager.status(anyString(), anyInt())).thenAnswer(i -> status(state.get()));
        when(manager.start(anyString(), anyInt())).thenAnswer(i -> status(State.RUNNING));
        when(manager.stop(anyString(), anyInt())).thenAnswer(i -> status(State.STOPPED));
        sessions = new SessionService(manager, new ViewLeaseService(), saves);
    }

    private SessionStatus status(State next) {
        state.set(next);
        return new SessionStatus("g1", next, "", next == State.RUNNING ? "stream" : null, false);
    }

    private Path save(String value) throws Exception {
        return Files.writeString(Files.createDirectories(paths.gameDir("g1").resolve("savedata")).resolve("1.sav"), value);
    }

    @Test void originalIsCopiedOnceAndLiveSavesNeverBecomeAnotherAccountsSeed() throws Exception {
        Path file = save("import");
        saves.backup("g1", "original", "", SaveService.KIND_ORIGINAL);
        save("legacy");
        as("usr_A");
        assertTrue(saves.list("g1").isEmpty());
        sessions.start("g1", 9001);
        assertEquals("import", Files.readString(file));
        assertEquals(1, saves.list("g1").size());
        save("alice");
        String archive = saves.backup("g1", "alice").getFileName().toString();
        sessions.start("g1", 9001);
        verify(manager, times(1)).start("g1", 9001);
        assertEquals("alice", Files.readString(file));

        as("usr_B");
        assertEquals(State.BUSY, sessions.status("g1", 9001).state());
        assertNull(sessions.status("g1", 9001).streamUrl());
        assertThrows(Conflict.class, () -> sessions.start("g1", 9001));
        assertThrows(Conflict.class, () -> sessions.stop("g1", 9001));
        assertThrows(IllegalStateException.class, () -> saves.backup("g1", "other"));
        assertThrows(IllegalArgumentException.class, () -> saves.delete("g1", archive));
        assertThrows(IllegalArgumentException.class, () -> saves.updateMeta("g1", archive, "other", ""));
        assertThrows(IllegalArgumentException.class, () -> saves.restore("g1", archive));
        assertFalse(Files.exists(saves.archiveOf("g1", archive)));
        assertTrue(saves.saveDirs("g1").isEmpty());
        assertTrue(saves.list("g1").isEmpty());

        as("usr_A");
        sessions.stop("g1", 9001);
        assertEquals("legacy", Files.readString(file));
        assertEquals("savedata", saves.saveDirs("g1").get(0).getFileName().toString());
        save("changed legacy");
        String parked = saves.backup("g1", "parked").getFileName().toString();
        saves.restore("g1", saves.originalArchive("g1").name(), false);
        assertTrue(saves.list("g1").stream().anyMatch(a -> a.kind().equals(SaveService.KIND_PRE_RESTORE)));
        assertEquals("changed legacy", Files.readString(file));
        saves.restore("g1", parked);
        assertEquals(parked, saves.currentArchive("g1"));

        as("usr_B");
        sessions.start("g1", 9001);
        assertEquals("import", Files.readString(file));
        assertEquals("", saves.currentArchive("g1"));
        save("bob");
        sessions.stop("g1", 9001);
        as("usr_A");
        sessions.start("g1", 9001);
        assertEquals("alice", Files.readString(file));
        assertEquals(1, saves.list("g1").stream().filter(a -> a.kind().equals(SaveService.KIND_ORIGINAL)).count());
        sessions.stop("g1", 9001);
        as("usr_B");
        sessions.start("g1", 9001);
        assertEquals("bob", Files.readString(file));
    }

    @Test void emptyProfileAfterCrashAndRestartLeavesNoStaleFiles() throws Exception {
        Path file = save("legacy");
        as("usr_A");
        sessions.start("g1", 9001);
        assertFalse(Files.exists(file));
        assertNotNull(saves.originalArchive("g1"));
        save("alice");
        var restarted = new SessionService(manager, null, new SaveService(paths, games));
        as("usr_B");
        assertThrows(Conflict.class, () -> restarted.start("g1", 9001));
        state.set(State.UNKNOWN);
        assertEquals(State.UNKNOWN, restarted.start("g1", 9001).state());
        assertEquals("alice", Files.readString(file));
        state.set(State.FAILED);
        restarted.start("g1", 9001);
        assertFalse(Files.exists(file));
        save("bob");
        restarted.stop("g1", 9001);
        as("usr_A");
        restarted.start("g1", 9001);
        assertEquals("alice", Files.readString(file));
        restarted.stop("g1", 9001);
        saves.restore("g1", saves.originalArchive("g1").name());
        restarted.start("g1", 9001);
        assertFalse(Files.exists(file));
        restarted.stop("g1", 9001);
        assertEquals("legacy", Files.readString(file));
    }

    @Test void initialProfileUsesOnlyTheSelectedFilesFromAnOlderImport() throws Exception {
        Path file = save("original");
        Path sibling = Files.writeString(file.resolveSibling("config.ini"), "original config");
        saves.backup("g1", "import", "", SaveService.KIND_ORIGINAL);
        save("legacy progress");
        Files.writeString(sibling, "new config");
        Game game = new Game();
        game.setSaveDirs("savedata/1.sav,custom/progress.ksd");
        when(games.findById("g1")).thenReturn(Optional.of(game));
        as("usr_A");
        sessions.start("g1", 9001);
        assertEquals("original", Files.readString(file));
        assertEquals("new config", Files.readString(sibling));
        assertEquals(Set.of("savedata/1.sav"), SaveFiles.contents(
                saves.archiveOf("g1", saves.originalArchive("g1").name()), saves.saveDirNames("g1")));
        sessions.stop("g1", 9001);
        assertEquals("legacy progress", Files.readString(file));
    }

    @Test void brokenImportCanBeRepairedAndFirstLaunchRetried() throws Exception {
        Path file = save("import");
        Path original = saves.backup("g1", "import", "", SaveService.KIND_ORIGINAL);
        byte[] valid = Files.readAllBytes(original);
        Files.write(original, Arrays.copyOf(valid, valid.length - 4));
        save("local");
        as("usr_A");
        assertThrows(SaveFailure.class, () -> sessions.start("g1", 9001));
        verify(manager, never()).start(anyString(), anyInt());
        assertNull(saves.owner("g1"));
        assertEquals("local", Files.readString(file));
        assertTrue(saves.list("g1").isEmpty());
        assertTrue(Files.notExists(new SaveWorkspace(paths, "g1").progress("usr_A")));

        Files.write(original, valid);
        sessions.start("g1", 9001);
        assertEquals("import", Files.readString(file));
        assertEquals(1, saves.list("g1").size());
        sessions.stop("g1", 9001);
        assertEquals("local", Files.readString(file));
    }

    @Test void returningToDefaultPathsDoesNotSeedObsoleteCustomFiles() throws Exception {
        Game game = new Game();
        game.setSaveDirs("custom/old.sav,savedata");
        when(games.findById("g1")).thenReturn(Optional.of(game));
        Path old = Files.writeString(Files.createDirectories(paths.gameDir("g1").resolve("custom"))
                .resolve("old.sav"), "old");
        Path file = save("import");
        saves.backup("g1", "import", "", SaveService.KIND_ORIGINAL);
        game.setSaveDirs(null);
        Files.writeString(old, "unchanged");
        save("local");
        as("usr_A");
        sessions.start("g1", 9001);
        assertEquals("import", Files.readString(file));
        assertEquals("unchanged", Files.readString(old));
        assertEquals(Set.of("savedata"), SaveFiles.contents(
                saves.archiveOf("g1", saves.originalArchive("g1").name()), saves.saveDirNames("g1")));
        sessions.stop("g1", 9001);
        assertEquals("local", Files.readString(file));
    }

    @Test void separateGamesNestedSingleFileAndCorruptProgress() throws Exception {
        Game game = new Game();
        game.setSaveDirs("data/one.ksd,sub/Saves");
        when(games.findById("g1")).thenReturn(Optional.of(game));
        Path dir = Files.createDirectories(paths.gameDir("g1").resolve("data"));
        Path sibling = Files.writeString(dir.resolve("readme"), "keep");
        Path single = dir.resolve("one.ksd");
        Path nested = paths.gameDir("g1").resolve("sub/Saves");
        as("usr_A");
        saves.activate("g1", "usr_A");
        Files.writeString(single, "single");
        Files.writeString(Files.createDirectories(nested).resolve("slot"), "nested");
        saves.activate("g2", "usr_A");
        assertNotEquals(saves.backupRoot("g1"), saves.backupRoot("g2"));
        saves.activate("g1", "usr_B");
        assertFalse(Files.exists(single));
        assertFalse(Files.exists(nested));
        saves.activate("g1", "usr_A");
        assertEquals("single", Files.readString(single));
        assertEquals("nested", Files.readString(nested.resolve("slot")));
        assertEquals("keep", Files.readString(sibling));
        Files.writeString(new SaveWorkspace(paths, "g1").progress("usr_B"), "corrupt");
        as("usr_B");
        assertThrows(SaveFailure.class, () -> sessions.start("g1", 9001));
        verify(manager, never()).start(anyString(), anyInt());
        assertEquals("usr_A", saves.owner("g1"));
        assertEquals("single", Files.readString(single));
    }

    @Test void concurrentStartsOnlyLaunchOneProfile() throws Exception {
        var ready = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var results = pool.invokeAll(List.<Callable<String>>of(
                    () -> launch("usr_A", ready), () -> launch("usr_B", ready)));
            assertEquals(Set.of("busy", saves.owner("g1")), Set.of(results.get(0).get(), results.get(1).get()));
            verify(manager, times(1)).start("g1", 9001);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test void naturalExitCheckpointsTheOwnerEvenWithIdleStopOff() throws Exception {
        Game game = new Game();
        game.setId("g1");
        game.setPort(9001);
        when(games.findAll()).thenReturn(List.of(game));
        as("usr_A");
        sessions.start("g1", 9001);
        Path slot = save("after autosave");
        clear();
        var settings = mock(SettingsService.class);
        var idle = new IdleStopService(settings, games, mock(PlaytimeService.class), sessions);
        idle.sweep();
        verify(settings).idleStopMinutes("usr_A");
        assertEquals("usr_A", saves.owner("g1"));
        state.set(State.STOPPED);
        idle.sweep();
        assertNull(saves.owner("g1"));
        assertFalse(Files.exists(slot));
        as("usr_A");
        sessions.start("g1", 9001);
        assertEquals("after autosave", Files.readString(slot));
    }

    @Test void interruptedSwitchRecoversBeforeCapturingTheNextProfile() throws Exception {
        Path file = save("legacy");
        var work = new SaveWorkspace(paths, "g1");
        SaveFiles.capture(paths.gameDir("g1"), List.of("savedata"), work.progress(null));
        Files.writeString(paths.dataDir().resolve("saves/g1/owner"), "switching:local");
        save("partial");
        as("usr_B");
        sessions.start("g1", 9001);
        assertFalse(Files.exists(file));
        sessions.stop("g1", 9001);
        assertEquals("legacy", Files.readString(file));
    }

    private String launch(String user, CyclicBarrier ready) throws Exception {
        as(user);
        try {
            ready.await(5, TimeUnit.SECONDS);
            sessions.start("g1", 9001);
            return user;
        } catch (Conflict e) {
            return "busy";
        } finally {
            clear();
        }
    }

    @Test void personalPreferencesStayScopedInCachedReadsAndExports() {
        var repo = mock(SettingRepository.class);
        var rows = new HashMap<String, Setting>();
        when(repo.findAll()).thenAnswer(i -> List.copyOf(rows.values()));
        when(repo.save(any())).thenAnswer(i -> {
            Setting row = i.getArgument(0);
            rows.put(row.getKey(), row);
            return row;
        });
        var locales = mock(I18nService.class);
        when(locales.exists("ja")).thenReturn(true);
        var settings = new SettingsService(repo, event -> {}, locales);
        settings.update(Map.of("imageMaxMb", "16", "idleStopMinutes", "9"));
        as("usr_A");
        settings.update(Map.of("idleStopMinutes", "3", "coverRotationInterval", "25", "language", "ja"));
        settings.setMediaMode("g1", "cover");
        as("usr_B");
        assertNull(settings.mediaMode("g1", "cg"));
        assertEquals(0, settings.idleStopMinutes());
        assertEquals(6, settings.rotationDefaults().coverInterval());
        settings.update(Map.of("idleStopMinutes", "12"));
        assertEquals("16", settings.get("imageMaxMb"));
        assertTrue(settings.all().keySet().stream().noneMatch(k -> k.contains("usr_")));
        assertNull(settings.get("usr_A:idleStopMinutes"));
        assertThrows(IllegalArgumentException.class, () -> settings.update(Map.of("usr_A:idleStopMinutes", "4")));
        as("usr_A");
        assertEquals(25, settings.rotationDefaults().coverInterval());
        assertEquals("cover", settings.mediaMode("g1", null));
        assertEquals("ja", settings.get("language"));
        verify(locales, never()).refreshDefaultLocale();
        clear();
        assertEquals(3, settings.idleStopMinutes("usr_A"));
        assertEquals(12, settings.idleStopMinutes("usr_B"));
        assertEquals(9, settings.idleStopMinutes());
    }
}
