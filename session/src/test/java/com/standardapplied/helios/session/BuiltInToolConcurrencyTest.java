/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */

package com.standardapplied.helios.session;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.standardapplied.helios.core.common.Principal;
import com.standardapplied.helios.core.model.CancellationToken;
import com.standardapplied.helios.core.tool.SessionContext;
import com.standardapplied.helios.session.ask.AskUserQuestionTool;
import com.standardapplied.helios.session.execution.ExecuteTool;
import com.standardapplied.helios.session.execution.ExecutionProvider;
import com.standardapplied.helios.session.execution.ExecutionRequest;
import com.standardapplied.helios.session.execution.ExecutionResult;
import com.standardapplied.helios.session.execution.Runtime;
import com.standardapplied.helios.session.files.GlobTool;
import com.standardapplied.helios.session.files.GrepTool;
import com.standardapplied.helios.session.files.LsTool;
import com.standardapplied.helios.session.files.ReadTool;
import com.standardapplied.helios.session.files.WorkspaceRoot;
import com.standardapplied.helios.session.memory.FileSystemMemoryBackend;
import com.standardapplied.helios.session.memory.MemoryReadTool;
import com.standardapplied.helios.session.memory.MemoryWriteTool;
import com.standardapplied.helios.testing.ScriptedModel;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Verifies every built-in tool's {@code concurrencySafe} declaration. */
final class BuiltInToolConcurrencyTest {

  @Test
  void builtInToolsDeclareExpectedConcurrencySafety(@TempDir Path temp) throws IOException {
    var workspace = WorkspaceRoot.of(temp);
    var memory = FileSystemMemoryBackend.of(workspace);
    var subagentOptions =
        SessionOptions.newBuilder().withModel(ScriptedModel.newBuilder().build()).build();
    var agentBinding =
        new AgentTool(
                List.of(new Subagent("w", "worker", subagentOptions)),
                SessionLimits.defaults(),
                Optional.empty(),
                Principal.local())
            .binding();
    var skillBinding =
        new SkillTool(
                List.of(
                    Skill.newBuilder()
                        .withName("s")
                        .withDescription("d")
                        .withInstructions("i")
                        .build()))
            .binding();
    var execBinding =
        ExecuteTool.binding(
            new ExecutionProvider() {
              @Override
              public Set<Runtime> supportedRuntimes() {
                return Set.of(Runtime.BASH);
              }

              @Override
              public ExecutionResult execute(
                  SessionContext session,
                  ExecutionRequest request,
                  CancellationToken cancellation) {
                throw new UnsupportedOperationException("unused");
              }
            });

    assertTrue(ReadTool.binding(workspace).concurrencySafe());
    assertTrue(GrepTool.binding(workspace).concurrencySafe());
    assertTrue(GlobTool.binding(workspace).concurrencySafe());
    assertTrue(LsTool.binding(workspace).concurrencySafe());
    assertTrue(MemoryReadTool.binding(memory).concurrencySafe());
    assertTrue(agentBinding.concurrencySafe());

    assertFalse(MemoryWriteTool.binding(memory).concurrencySafe());
    assertFalse(skillBinding.concurrencySafe());
    assertFalse(execBinding.concurrencySafe());
    assertFalse(AskUserQuestionTool.binding(request -> null).concurrencySafe());
  }
}
