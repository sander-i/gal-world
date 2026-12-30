/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 sander
 */

package io.github.sander_i.platform;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 运行形态判定：容器标记自动识别，环境变量可强制覆盖，非 Linux 始终宿主机。
 */
class RuntimeModeTest {

    private static RuntimeMode detect(Map<String, String> env, boolean linux,
                                      boolean dockerEnv, boolean containerEnv,
                                      String cgroup, boolean k8s) {
        return RuntimeMode.detect(env, linux, dockerEnv, containerEnv, cgroup, k8s);
    }

    @Test
    void nonLinuxAlwaysHostUnlessForced() {
        assertEquals(RuntimeMode.HOST, detect(Map.of(), false, false, false, "", false));
        assertEquals(RuntimeMode.HOST,
                detect(Map.of(RuntimeMode.ENV, "host"), false, true, true, "docker", true));
        assertEquals(RuntimeMode.CONTAINER,
                detect(Map.of(RuntimeMode.ENV, "container"), false, false, false, "", false),
                "显式覆盖优先，便于在任意环境演练容器部署");
    }

    @Test
    void detectsCommonContainerMarkers() {
        assertEquals(RuntimeMode.CONTAINER, detect(Map.of(), true, true, false, "", false));
        assertEquals(RuntimeMode.CONTAINER, detect(Map.of(), true, false, true, "", false));
        assertEquals(RuntimeMode.CONTAINER, detect(Map.of(), true, false, false, "", true));
        assertEquals(RuntimeMode.CONTAINER,
                detect(Map.of(), true, false, false, "12:pids:/docker/abc", false));
        assertEquals(RuntimeMode.CONTAINER,
                detect(Map.of(), true, false, false, "0::/system.slice/kubepods-burstable", false));
        assertEquals(RuntimeMode.CONTAINER,
                detect(Map.of(), true, false, false, "0::/machine.slice/libpod-123", false));
    }

    @Test
    void plainLinuxHostStaysHost() {
        assertEquals(RuntimeMode.HOST, detect(Map.of(), true, false, false,
                "0::/user.slice/user-1000.slice/session-1.scope", false));
        assertEquals(RuntimeMode.HOST, detect(Map.of(), true, false, false, null, false));
    }

    @Test
    void envOverrideWinsOverAutoDetection() {
        assertEquals(RuntimeMode.HOST,
                detect(Map.of(RuntimeMode.ENV, "host"), true, true, true, "docker", true));
        assertEquals(RuntimeMode.CONTAINER,
                detect(Map.of(RuntimeMode.ENV, " Docker "), true, false, false, "", false));
        assertEquals(RuntimeMode.CONTAINER,
                detect(Map.of(RuntimeMode.ENV, "kubernetes"), true, false, false, "", false));
        assertEquals(RuntimeMode.HOST,
                detect(Map.of(RuntimeMode.ENV, "native"), true, false, true, "", false));
    }

    @Test
    void unknownOverrideFallsBackToAutoDetection() {
        assertNull(RuntimeMode.override(null));
        assertNull(RuntimeMode.override("   "));
        assertNull(RuntimeMode.override("bogus"));
        assertEquals(RuntimeMode.HOST, detect(Map.of(RuntimeMode.ENV, "bogus"),
                true, false, false, "", false));
        assertEquals(RuntimeMode.CONTAINER, detect(Map.of(RuntimeMode.ENV, "bogus"),
                true, true, false, "", false));
    }
}
