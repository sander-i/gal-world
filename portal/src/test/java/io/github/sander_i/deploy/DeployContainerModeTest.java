/*
 * SPDX-License-Identifier: MIT
 * Copyright (c) 2026 sander
 */

package io.github.sander_i.deploy;

import io.github.sander_i.platform.OsKind;
import io.github.sander_i.platform.RuntimeMode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 容器部署形态的步骤表约束：容器内没有 sudo、systemd 与 modprobe，
 * 因此容器步骤必须全部以普通权限在容器内直接执行，且宿主机步骤不能混进来。
 */
class DeployContainerModeTest {

    private final DeploySteps steps = new DeploySteps();
    private final DeployCommands commands = new DeployCommands();

    @Test
    void runtimeModeSelectsOneStepSetOnly() {
        List<DeployStep> host = steps.forRuntime(OsKind.LINUX, RuntimeMode.HOST);
        List<DeployStep> container = steps.forRuntime(OsKind.LINUX, RuntimeMode.CONTAINER);

        assertTrue(container.stream().allMatch(s -> s.id().startsWith("ct.")));
        assertTrue(host.stream().noneMatch(s -> s.id().startsWith("ct.")));
        assertFalse(container.isEmpty());
        assertTrue(container.stream().anyMatch(s -> s.id().equals("ct.uninstall")));
        assertTrue(host.stream().anyMatch(s -> s.id().equals("lin.uninstall")));

        // Windows 不受运行形态影响
        assertEquals(steps.forOs(OsKind.WINDOWS),
                steps.forRuntime(OsKind.WINDOWS, RuntimeMode.CONTAINER));
        assertEquals(steps.forOs(OsKind.WINDOWS),
                steps.forRuntime(OsKind.WINDOWS, RuntimeMode.HOST));
    }

    @Test
    void containerStepsRunWithoutElevation() {
        for (DeployStep step : steps.forRuntime(OsKind.LINUX, RuntimeMode.CONTAINER)) {
            assertEquals(DeployStep.RunAs.USER, step.runAs(),
                    step.id() + " 容器内没有 sudo，不能声明为需要提权");
            String token = step.command().get(0);
            assertFalse(commands.resolve(OsKind.LINUX, token).isEmpty(),
                    step.id() + " 命令 token 解析为空");
        }
    }

    @Test
    void containerCommandsDoNotCallSudoSystemdOrModprobe() {
        for (DeployStep step : steps.forRuntime(OsKind.LINUX, RuntimeMode.CONTAINER)) {
            for (String raw : commands.resolve(OsKind.LINUX, step.command().get(0))) {
                String line = raw.trim();
                assertFalse(line.startsWith("sudo ") || line.contains("&& sudo ")
                                || line.contains("; sudo "),
                        step.id() + " 容器命令不得调用 sudo: " + line);
                assertFalse(line.contains("systemctl"),
                        step.id() + " 容器命令不得调用 systemctl: " + line);
                assertFalse(line.startsWith("modprobe ") || line.contains("&& modprobe "),
                        step.id() + " 容器命令不得调用 modprobe: " + line);
            }
        }
    }

    @Test
    void containerInstallAndUninstallAreIndependentOfHostSteps() {
        DeployStep uninstall = steps.find("ct.uninstall");
        assertNotNull(uninstall);
        assertTrue(DeploySteps.isUninstall(uninstall));
        List<String> lines = commands.resolve(OsKind.LINUX, uninstall.command().get(0));
        String joined = String.join("\n", lines);
        assertTrue(joined.contains("'[r]un-game.sh'"), "卸载必须先停会话");
        assertTrue(joined.contains("data/artifacts"), "卸载应清理元素缓存");
        assertFalse(joined.contains("moeshelf-portal"), "卸载不得动门户本体");
        assertFalse(joined.contains("games"), "卸载不得动游戏目录");

        // 容器一键部署流程要能按 requires 拓扑排序，依赖必须落在容器步骤集合内
        List<DeployStep> container = steps.forRuntime(OsKind.LINUX, RuntimeMode.CONTAINER);
        List<String> ids = container.stream().map(DeployStep::id).toList();
        for (DeployStep step : container) {
            for (String dep : step.requires()) {
                assertTrue(ids.contains(dep),
                        step.id() + " 依赖了不在容器步骤表里的 " + dep);
            }
        }
    }
}
