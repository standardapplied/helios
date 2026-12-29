/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */

package com.standardapplied.helios.session;

import com.standardapplied.helios.core.tool.SessionContext;
import com.standardapplied.helios.session.ask.AskUserQuestionTool;
import com.standardapplied.helios.session.ask.QuestionGateway;
import com.standardapplied.helios.session.execution.ExecuteTool;
import com.standardapplied.helios.session.loop.AgentLoop;
import com.standardapplied.helios.session.loop.DefaultPermissionEvaluator;
import com.standardapplied.helios.session.loop.HookRegistry;
import com.standardapplied.helios.session.loop.LoopCollaborators;
import com.standardapplied.helios.session.loop.SessionEnding;
import com.standardapplied.helios.session.loop.SessionHookContext;
import com.standardapplied.helios.session.loop.StopClassifier;
import com.standardapplied.helios.session.loop.StoredHistory;
import com.standardapplied.helios.session.loop.ToolApprover;
import com.standardapplied.helios.session.loop.ToolDispatch;
import com.standardapplied.helios.session.loop.ToolRegistry;
import com.standardapplied.helios.session.loop.TurnRunner;
import com.standardapplied.helios.session.memory.MemoryReadTool;
import com.standardapplied.helios.session.memory.MemoryWriteTool;
import com.standardapplied.helios.session.tools.ToolBinding;
import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;

/**
 * Builds one session's agent loop from its options: the tool registry, the options' tools followed
 * by the built-in tools the options switch on (the memory tools for a memory backend, {@code
 * Execute} for an execution provider, {@code AskUserQuestion} when asked for, {@code Agent} for
 * subagents, {@code Skill} for skills), refusing a hand {@code Execute} binding without a provider,
 * whose start and end would never run; the tool dispatch, whose {@code Agent} calls run under their
 * subagent's limits, the hooks, the permission stage, the loop collaborators and the turn runner.
 * The permission stage is the {@link DefaultPermissionEvaluator} of the session's {@link
 * com.standardapplied.helios.session.permissions.Permission}, asking the user through the session's
 * questions, or, in the child session of an {@code Agent} call, denying what its policy asks about,
 * with the rules that decide a key withholding what walking tools return. A session with skills
 * compacts through the options' compactor wrapped to put back the skills the model loaded ({@link
 * SkillTool#keeping}). The loop's events reach the session's {@link RunSpans} before its publisher.
 * It acquires nothing, so a failure here leaves only what the caller acquired to release.
 */
final class SessionWiring {

  private final AgentLoop loop;
  private final RunSpans spans;

  SessionWiring(
      SessionOptions options,
      SessionContext sessionContext,
      PendingQuestions pendingQuestions,
      SteeringQueue steeringQueue,
      SessionEventPublisher events,
      SessionEnding ending,
      StoredHistory storedHistory,
      Optional<AgentTool.Parent> parent) {
    this.spans = new RunSpans(options, parent.map(AgentTool.Parent::linkage).orElse(Map.of()));
    var agents =
        new AgentTool(options.subagents(), options.limits(), options.cloak(), options.principal());
    var skills = new SkillTool(options.skills());
    var tools = registry(options, pendingQuestions, agents, skills);
    var model = options.cloak().map(cloak -> cloak.wrap(options.model())).orElse(options.model());
    var evaluator =
        new DefaultPermissionEvaluator(
            options.permission(),
            tools,
            parent.isPresent() ? AgentTool.DENY_ASKS : ToolApprover.askingUser(pendingQuestions),
            sessionContext.secrets());
    var collaborators =
        new LoopCollaborators(
            new HookRegistry(options.hooks(), sessionContext.secrets()),
            new ToolDispatch(sessionContext, tools, ending, agents::childLimits),
            evaluator::authorize,
            options.permission(),
            steeringQueue,
            event -> {
              spans.accept(event);
              events.emit(event);
            },
            state -> SessionHookContext.of(state, options.principal(), model),
            options.clock(),
            spans);
    var turnRunner =
        new TurnRunner(
            collaborators,
            model,
            options.costCalculator(),
            options.outputSchema().orElse(null),
            options.toolInputDeltas(),
            options.tokenCounter(),
            options.turnMeter(),
            options.toolOutputSpillover());
    this.loop =
        new AgentLoop(
            collaborators,
            turnRunner,
            new StopClassifier(options.secretRegistry()),
            options.tokenCounter(),
            options.skills().isEmpty()
                ? options.contextCompactor()
                : skills.keeping(options.contextCompactor()),
            storedHistory);
  }

  AgentLoop loop() {
    return loop;
  }

  /** The spans of the session's runs. */
  RunSpans spans() {
    return spans;
  }

  private static ToolRegistry registry(
      SessionOptions options, QuestionGateway gateway, AgentTool agents, SkillTool skills) {
    if (options.executionProvider().isEmpty()
        && options.tools().stream().anyMatch(tool -> ExecuteTool.NAME.equals(tool.name()))) {
      throw new IllegalArgumentException(
          "Execute requires withExecutionProvider(provider); remove the hand Execute binding");
    }
    var tools = new ArrayList<ToolBinding>(options.tools());
    options
        .memoryBackend()
        .ifPresent(
            backend -> {
              tools.add(MemoryReadTool.binding(backend));
              tools.add(MemoryWriteTool.binding(backend));
            });
    options.executionProvider().ifPresent(provider -> tools.add(ExecuteTool.binding(provider)));
    if (options.askUserQuestion()) {
      tools.add(AskUserQuestionTool.binding(gateway));
    }
    if (!options.subagents().isEmpty()) {
      tools.add(agents.binding());
    }
    if (!options.skills().isEmpty()) {
      tools.add(skills.binding());
    }
    return new ToolRegistry(tools);
  }
}
