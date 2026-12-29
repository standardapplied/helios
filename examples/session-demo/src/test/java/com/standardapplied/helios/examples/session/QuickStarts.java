/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */
package com.standardapplied.helios.examples.session;

import com.standardapplied.helios.anthropic.AnthropicModelId;
import com.standardapplied.helios.anthropic.AnthropicProvider;
import com.standardapplied.helios.core.common.CostCalculator;
import com.standardapplied.helios.core.common.CostEstimate;
import com.standardapplied.helios.core.common.Principal;
import com.standardapplied.helios.core.model.Message;
import com.standardapplied.helios.core.model.Model;
import com.standardapplied.helios.core.model.ModelConfig;
import com.standardapplied.helios.core.schema.OutputSchema;
import com.standardapplied.helios.session.AgentSession;
import com.standardapplied.helios.session.ContextCompactor;
import com.standardapplied.helios.session.QueryEvent;
import com.standardapplied.helios.session.ResultMessage;
import com.standardapplied.helios.session.SessionLimits;
import com.standardapplied.helios.session.SessionOptions;
import com.standardapplied.helios.session.SessionPresets;
import com.standardapplied.helios.session.Skill;
import com.standardapplied.helios.session.StructuredResult;
import com.standardapplied.helios.session.Subagent;
import com.standardapplied.helios.session.SummarizingCompactor;
import com.standardapplied.helios.session.ToolOutputSpillover;
import com.standardapplied.helios.session.TurnMeter;
import com.standardapplied.helios.session.UserMessage;
import com.standardapplied.helios.session.hooks.HookOutcome;
import com.standardapplied.helios.session.hooks.PreToolUseHook;
import com.standardapplied.helios.session.permissions.Permission;
import com.standardapplied.helios.session.permissions.PermissionMode;
import com.standardapplied.helios.session.permissions.PermissionRule;
import com.standardapplied.helios.session.store.FileSessionStore;
import com.standardapplied.helios.session.store.SessionStore;
import com.standardapplied.helios.skills.Skills;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * The session blocks of the README and {@code docs/}, one method per block, so the build compiles
 * every one of them. A block's free variables are its method's parameters. {@link
 * QuickStartsDocsTest} holds each block to its method's body; none of these methods runs.
 */
final class QuickStarts {

  /** Where {@link #archivingCompaction} keeps the history on both sides of a compaction. */
  interface CompactionArchive {

    void save(List<Message> history);

    void saveCompacted(List<Message> history);
  }

  private QuickStarts() {}

  static void workspaceSession(Model model) {
    try (var session =
        AgentSession.open(SessionPresets.workspace(model, Path.of("/path/to/repo")).build())) {
      var terminal =
          session.runBlocking(UserMessage.text("Summarise the public API of the session module."));
      System.out.println(((ResultMessage.Success) terminal).result());
    }
  }

  static void chat(Model model, Path repo) {
    try (var session = AgentSession.open(SessionPresets.workspace(model, repo).build())) {
      var answer = session.send("Which classes form the session's public API?").join();
      var followUp = session.send("Which of them does a chat application need?").join();
      System.out.println(answer + "\n" + followUp);
    }
  }

  static void typedAnswer(AgentSession session) {
    record Verdict(String label, double confidence) {}

    var result =
        session.runStructured(UserMessage.text("Rate the draft."), OutputSchema.of(Verdict.class));
    System.out.println(result.terminal().runId() + " cost " + result.terminal().cost());
    switch (result) {
      case StructuredResult.Parsed<Verdict> parsed -> System.out.println(parsed.value().label());
      case StructuredResult.Unparsed<Verdict> unparsed ->
          System.err.println("answer did not parse: " + unparsed.failure().errors());
      case StructuredResult.Ended<Verdict> ended ->
          System.err.println("run ended " + ended.terminal().getClass().getSimpleName());
    }
  }

  static void storedChat(SessionOptions options) {
    var store = FileSessionStore.of(Path.of("conversations"));
    var owner = new Principal("acme", "member-42");
    try (var session =
        AgentSession.open(
            options.toBuilder()
                .withPrincipal(owner)
                .withSessionId("member-42")
                .withStore(store)
                .build())) {
      session.send("Where did we leave off?").join();
    }
  }

  static void restart(SessionOptions options, SessionStore store) {
    var owner = new Principal("acme", "member-42");
    var ended = store.load(owner, "member-42").lastRunEnded();
    try (var session =
        AgentSession.open(
            options.toBuilder()
                .withPrincipal(owner)
                .withSessionId("member-42")
                .withStore(store)
                .build())) {
      if (ended.isEmpty()) {
        session.send("Your last answer was cut off; pick up where you left off.").join();
      }
    }
  }

  static void subagents(Model model, Path repo) {
    var researcher =
        new Subagent(
            "researcher",
            "reads the repository and answers one question about it",
            SessionPresets.readOnly(model, repo).build());
    var options =
        SessionPresets.minimal(model)
            .withSubagent(researcher)
            .withPermission(
                Permission.newBuilder(PermissionMode.DEFAULT)
                    .withAllow(PermissionRule.of("Agent", "researcher"))
                    .build())
            .build();
    try (var session = AgentSession.open(options)) {
      System.out.println(session.send("Which classes form the session's public API?").join());
    }
  }

  static void skills(Model model, Path repo) {
    var releaseNotes =
        Skill.newBuilder()
            .withName("release-notes")
            .withDescription("Writes release notes from the commits since the last tag.")
            .withInstructions(
                "List the commits since the last tag, group them by module and write one line for"
                    + " each change a user of the library would notice.")
            .build();
    var options = SessionPresets.workspace(model, repo).withSkill(releaseNotes).build();
    try (var session = AgentSession.open(options)) {
      System.out.println(session.send("Write the notes for the next release.").join());
    }
  }

  static void discoveredSkills(Model model, Path repo) {
    var options = SessionPresets.workspace(model, repo).withSkills(Skills.discover(repo)).build();
    try (var session = AgentSession.open(options)) {
      System.out.println(session.send("Write the notes for the next release.").join());
    }
  }

  static void liveEvents(AgentSession session) throws InterruptedException {
    var events = session.events();
    var printer =
        Thread.ofVirtual()
            .start(
                () -> {
                  try (events) {
                    for (var event : events) {
                      switch (event) {
                        case QueryEvent.AssistantText t -> System.out.print(t.text());
                        case QueryEvent.ToolUse u ->
                            System.out.println("\n[tool: " + u.call().name() + "]");
                        case QueryEvent.ToolResult r ->
                            System.out.println("[result: " + r.result().output() + "]");
                        case QueryEvent.MessageBlocked b ->
                            System.err.println("[blocked: " + b.reason() + "]");
                        case QueryEvent.RunEnded e -> System.out.println("\n— run done —");
                        default -> {}
                      }
                    }
                  }
                });
    var terminal = session.send("Refactor the loop module's package-info comments.").join();
    session.close();
    printer.join();
  }

  static void sharedModel(String modelId, ModelConfig config, List<String> requests, Path repo) {
    try (var model = new AnthropicProvider().create(modelId, config)) {
      for (var request : requests) {
        try (var session = AgentSession.open(SessionPresets.workspace(model, repo).build())) {
          session.runBlocking(UserMessage.text(request));
        }
      }
    } // HttpClient and connection pool released here
  }

  static void minimalSession() {
    var model =
        new AnthropicProvider()
            .create(
                AnthropicModelId.CLAUDE_SONNET_5_5.id(),
                ModelConfig.of(System.getenv("ANTHROPIC_API_KEY")));

    try (var session = AgentSession.open(SessionPresets.minimal(model).build())) {
      var terminal = session.runBlocking(UserMessage.text("What is the capital of France?"));
      switch (terminal) {
        case ResultMessage.Success s -> System.out.println(s.result());
        case ResultMessage other -> System.err.println("non-Success: " + other);
      }
    }
  }

  static void budgetCap(Model model, Path root) {
    var pricing = Map.of("claude-sonnet-5-5", CostCalculator.Pricing.ofUsdPerMillion(2.0, 10.0));
    var limits =
        SessionLimits.newBuilder()
            .withMaxBudgetMicroUsd(5 * CostEstimate.MICRO_USD_PER_USD) // $5
            .build();

    try (var session =
        AgentSession.open(
            SessionPresets.workspace(model, root)
                .withCostCalculator(CostCalculator.staticTable(pricing))
                .withLimits(limits)
                .build())) {
      var terminal = session.runBlocking(UserMessage.text("..."));
      if (terminal instanceof ResultMessage.ErrorMaxBudgetUsd b) {
        System.out.println("Budget exceeded at " + (b.microUsdSpent() / 1_000_000.0) + " USD");
      }
    }
  }

  static void permissions(Model model, Path root) {
    var policy =
        Permission.newBuilder(PermissionMode.DEFAULT)
            .withAllow(PermissionRule.of("Read", "./src/**"))
            .withAsk(PermissionRule.of("MemoryWrite", "/memories/**"))
            .withDeny(PermissionRule.of("Read", "**/secrets.*"))
            .build();

    try (var session =
        AgentSession.open(SessionPresets.workspace(model, root).withPermission(policy).build())) {
      session.runBlocking(UserMessage.text("Summarise the public API under src."));
    }
  }

  static void hooks(Model model, Path root) {
    PreToolUseHook denyShell =
        (call, ctx) -> {
          if (call.name().equals("Execute")) {
            return HookOutcome.block("Execute disabled in this deployment");
          }
          return HookOutcome.cont();
        };

    var session =
        AgentSession.open(SessionPresets.workspace(model, root).withHook(denyShell).build());
  }

  static void archivingCompaction(
      Model model, Path repo, SummarizingCompactor defaultCompactor, CompactionArchive archive) {
    ContextCompactor archiving =
        (history, context) -> {
          archive.save(history);
          var result = defaultCompactor.compact(history, context);
          archive.saveCompacted(result.history());
          return result;
        };
    var options = SessionPresets.workspace(model, repo).withContextCompactor(archiving).build();
  }

  static void compaction(Model model, Path repo, Model cheapHaikuModel) {
    // 1) Default — SummarizingCompactor bound to the session's model
    var session = AgentSession.open(SessionPresets.workspace(model, repo).build());

    // 2) BYO compactor — a cheaper summary model or prompt, or any ContextCompactor of your own
    var custom =
        SummarizingCompactor.newBuilder(cheapHaikuModel)
            .withSummaryPrompt("Summarise focusing on file edits and unresolved questions.")
            .withSummaryTimeout(Duration.ofSeconds(30)) // bound the summary call
            .build();
    var session2 =
        AgentSession.open(
            SessionPresets.workspace(model, repo).withContextCompactor(custom).build());

    // 3) Opt out wholesale — long sessions overflow naturally with an ErrorDuringExecution
    var session3 =
        AgentSession.open(
            SessionPresets.workspace(model, repo)
                .withContextCompactor(ContextCompactor.disabled())
                .build());
  }

  static void meterAndSpillover(Model model, Path repo, Path spillDir) {
    var options =
        SessionPresets.workspace(model, repo)
            .withLimits(
                SessionLimits.newBuilder()
                    .withToolTimeoutDefault(Duration.ofMinutes(2))
                    .withMaxToolTimeout(Duration.ofMinutes(10))
                    .build())
            .withMeter(TurnMeter.standard())
            .withToolOutputSpillover(ToolOutputSpillover.toDirectory(spillDir))
            .build();
  }
}
