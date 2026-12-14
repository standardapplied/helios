/*
 * Copyright (c) 2026 Standard Applied Intelligence Labs
 * SPDX-License-Identifier: MIT
 */
package com.standardapplied.helios.session.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.standardapplied.helios.core.model.CancellationToken;
import com.standardapplied.helios.core.model.ToolCall;
import com.standardapplied.helios.core.tool.SessionContext;
import com.standardapplied.helios.core.tool.ToolContext;
import com.standardapplied.helios.session.tools.ToolCategory;
import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

final class ExecuteToolTest {

  /** Recording provider that captures the last request and returns a configurable result. */
  private static class RecordingProvider implements ExecutionProvider {
    ExecutionRequest lastRequest;
    final ExecutionResult result;
    RuntimeException throwing;
    Error failWith;
    int calls;
    Set<Runtime> supportedRuntimes = EnumSet.allOf(Runtime.class);

    RecordingProvider(ExecutionResult result) {
      this.result = result;
    }

    @Override
    public Set<Runtime> supportedRuntimes() {
      return supportedRuntimes;
    }

    SessionContext lastSession;

    @Override
    public ExecutionResult execute(
        SessionContext session, ExecutionRequest request, CancellationToken cancellation) {
      this.calls++;
      this.lastSession = session;
      this.lastRequest = request;
      if (failWith != null) {
        throw failWith;
      }
      if (throwing != null) {
        throw throwing;
      }
      return result;
    }
  }

  private static ExecutionResult ok(String stdout) {
    return new ExecutionResult(0, stdout, "", Duration.ofMillis(10), false);
  }

  private static ToolContext ctx() {
    var session = SessionContext.forTesting("execute-tool-test");
    return new ToolContext(session, session.cancellation(), Duration.ofSeconds(5), key -> false);
  }

  // ── binding shape ────────────────────────────────────────────────────────

  @Test
  void bindingRejectsNullProvider() {
    var ex = assertThrows(NullPointerException.class, () -> ExecuteTool.binding(null));
    assertEquals("provider must not be null", ex.getMessage());
  }

  @Test
  void bindingHasExecutionCategoryAndExpectedName() {
    var provider = new RecordingProvider(ok(""));
    var binding = ExecuteTool.binding(provider);
    assertEquals(ExecuteTool.NAME, binding.tool().name());
    assertEquals(ToolCategory.EXECUTION, binding.category());
  }

  @Test
  void bindingDeclaresExpectedParameters() {
    var provider = new RecordingProvider(ok(""));
    var binding = ExecuteTool.binding(provider);
    var names = binding.tool().parameters().stream().map(p -> p.name()).toList();
    assertTrue(names.contains("runtime"));
    assertTrue(names.contains("script"));
    assertTrue(names.contains("args"));
    assertTrue(names.contains("workingDirectory"));
    assertTrue(names.contains("timeoutSeconds"));
    assertTrue(names.contains("environment"));
    assertTrue(names.contains("stdin"));
  }

  // ── permission key ───────────────────────────────────────────────────────

  @Test
  void permissionKeyEncodesRuntimeAndTheWholeScript() {
    var key = ExecuteTool.permissionKey(Map.of("runtime", "bash", "script", "ls; rm -rf ~/"));
    assertEquals(ExecuteTool.NAME, key.toolName());
    assertEquals("BASH/ls; rm -rf ~/", key.canonicalArgs());
  }

  @Test
  void permissionKeyKeepsEveryLineOfAMultiLineScript() {
    var key =
        ExecuteTool.permissionKey(Map.of("runtime", "BASH", "script", "cd /tmp\nrm -rf x\r\nls"));
    assertEquals("BASH/cd /tmp\nrm -rf x\r\nls", key.canonicalArgs());
  }

  @Test
  void permissionKeyStripsLeadingAndTrailingWhitespaceOnly() {
    var key = ExecuteTool.permissionKey(Map.of("runtime", "BASH", "script", " \n\t echo  hi \n "));
    assertEquals("BASH/echo  hi", key.canonicalArgs());
  }

  static Stream<Arguments> extras() {
    return Stream.of(
        Arguments.of("args", List.of("a")),
        Arguments.of("environment", Map.of("TOKEN", "value")),
        Arguments.of("stdin", "input"),
        Arguments.of("workingDirectory", "/tmp"),
        Arguments.of("environment", Map.of()),
        Arguments.of("stdin", ""));
  }

  @ParameterizedTest
  @MethodSource("extras")
  void permissionKeyNamesAnExtraTheCallSetsAndNeverItsValue(String name, Object value) {
    var key = ExecuteTool.permissionKey(Map.of("runtime", "bash", "script", "ls", name, value));

    assertEquals("BASH/ls\n+" + name, key.canonicalArgs());
  }

  @Test
  void permissionKeyNamesEveryExtraInItsFixedOrder() {
    var key =
        ExecuteTool.permissionKey(
            Map.of(
                "workingDirectory", "/tmp",
                "stdin", "input",
                "environment", Map.of("A", "b"),
                "args", List.of("a"),
                "runtime", "bash",
                "script", " ls \n"));

    assertEquals("BASH/ls\n+args\n+environment\n+stdin\n+workingDirectory", key.canonicalArgs());
  }

  @Test
  void permissionKeyDoesNotNameANullExtra() {
    var arguments = new HashMap<String, Object>(Map.of("runtime", "bash", "script", "ls"));
    arguments.put("args", null);
    arguments.put("environment", null);
    arguments.put("stdin", null);
    arguments.put("workingDirectory", null);

    assertEquals("BASH/ls", ExecuteTool.permissionKey(arguments).canonicalArgs());
  }

  @Test
  void permissionKeyDoesNotNameTheTimeout() {
    var key =
        ExecuteTool.permissionKey(Map.of("runtime", "bash", "script", "ls", "timeoutSeconds", 5));

    assertEquals("BASH/ls", key.canonicalArgs());
  }

  @Test
  void permissionKeyHandlesMissingRuntime() {
    var key = ExecuteTool.permissionKey(Map.of("script", "echo hi"));
    assertEquals("UNKNOWN/echo hi", key.canonicalArgs());
  }

  @Test
  void permissionKeyHandlesBlankRuntime() {
    var key = ExecuteTool.permissionKey(Map.of("runtime", " ", "script", "echo hi"));
    assertEquals("UNKNOWN/echo hi", key.canonicalArgs());
  }

  @Test
  void permissionKeyNamesARuntimeThatIsNoRuntimeConstantUnknown() {
    assertEquals(
        "UNKNOWN/ls",
        ExecuteTool.permissionKey(Map.of("runtime", "zsh", "script", "ls")).canonicalArgs());
    assertEquals(
        "UNKNOWN/ls",
        ExecuteTool.permissionKey(Map.of("runtime", 7, "script", "ls")).canonicalArgs());
  }

  @Test
  void permissionKeyHandlesBlankScript() {
    var key = ExecuteTool.permissionKey(Map.of("runtime", "BASH", "script", " \n "));
    assertEquals("BASH/", key.canonicalArgs());
  }

  @Test
  void permissionKeyHandlesMissingScript() {
    var key = ExecuteTool.permissionKey(Map.of("runtime", "BASH"));
    assertEquals("BASH/", key.canonicalArgs());
  }

  // ── arg validation ───────────────────────────────────────────────────────

  @Test
  void missingRuntimeReturnsFailure() {
    var provider = new RecordingProvider(ok(""));
    var binding = ExecuteTool.binding(provider);
    var result = binding.tool().execute(Map.of("script", "echo hi"), ctx());
    assertFalse(result.succeeded());
    assertTrue(result.output().contains("missing required 'runtime'"));
  }

  @Test
  void unknownRuntimeReturnsFailure() {
    var provider = new RecordingProvider(ok(""));
    var binding = ExecuteTool.binding(provider);
    var result = binding.tool().execute(Map.of("runtime", "DELPHI", "script", "x"), ctx());
    assertFalse(result.succeeded());
    assertTrue(result.output().contains("unknown runtime"));
  }

  @Test
  void unsupportedRuntimeShortCircuitsBeforeProviderDispatch() {
    var provider = new RecordingProvider(ok(""));
    provider.supportedRuntimes = Set.of(Runtime.BASH);
    var binding = ExecuteTool.binding(provider);
    var result = binding.tool().execute(Map.of("runtime", "PYTHON", "script", "print('x')"), ctx());
    assertFalse(result.succeeded());
    assertEquals(
        "Execute: runtime 'PYTHON' is not supported by this provider (supported: [BASH])",
        result.output());
    assertEquals(0, provider.calls);
  }

  @Test
  void supportedRuntimeProceedsThroughCapabilityCheck() {
    var provider = new RecordingProvider(ok("ok"));
    provider.supportedRuntimes = EnumSet.of(Runtime.BASH);
    var binding = ExecuteTool.binding(provider);
    var result = binding.tool().execute(Map.of("runtime", "BASH", "script", "x"), ctx());
    assertTrue(result.succeeded());
    assertEquals(Runtime.BASH, provider.lastRequest.runtime());
  }

  @Test
  void runtimeCaseInsensitiveUnderUnusualLocale() {
    // Turkish locale lowercases "I" to "ı" by default; without Locale.ROOT a Turkish-locale host
    // would refuse to match "python" -> Runtime.PYTHON. Pinning Locale.ROOT keeps the wire-form
    // match stable regardless of the JVM's default locale.
    var defaultLocale = java.util.Locale.getDefault();
    try {
      java.util.Locale.setDefault(java.util.Locale.of("tr"));
      var provider = new RecordingProvider(ok(""));
      provider.supportedRuntimes = EnumSet.allOf(Runtime.class);
      var binding = ExecuteTool.binding(provider);
      var result = binding.tool().execute(Map.of("runtime", "python", "script", "x"), ctx());
      assertTrue(result.succeeded(), "lowercase python should resolve under tr locale");
      assertEquals(Runtime.PYTHON, provider.lastRequest.runtime());
    } finally {
      java.util.Locale.setDefault(defaultLocale);
    }
  }

  @Test
  void missingScriptReturnsFailure() {
    var provider = new RecordingProvider(ok(""));
    var binding = ExecuteTool.binding(provider);
    var result = binding.tool().execute(Map.of("runtime", "BASH"), ctx());
    assertFalse(result.succeeded());
    assertTrue(result.output().contains("missing required 'script'"));
  }

  @Test
  void argsMustBeArrayOfStrings() {
    var provider = new RecordingProvider(ok(""));
    var binding = ExecuteTool.binding(provider);
    var result =
        binding
            .tool()
            .execute(Map.of("runtime", "BASH", "script", "echo", "args", List.of(1, 2, 3)), ctx());
    assertFalse(result.succeeded());
    assertTrue(result.output().contains("array of strings"));
  }

  @Test
  void argsCannotBeNonArray() {
    var provider = new RecordingProvider(ok(""));
    var binding = ExecuteTool.binding(provider);
    var result =
        binding
            .tool()
            .execute(Map.of("runtime", "BASH", "script", "echo", "args", "not-array"), ctx());
    assertFalse(result.succeeded());
    assertTrue(result.output().contains("array of strings"));
  }

  @Test
  void invalidTimeoutSecondsReturnsFailure() {
    var provider = new RecordingProvider(ok(""));
    var binding = ExecuteTool.binding(provider);
    var result =
        binding
            .tool()
            .execute(Map.of("runtime", "BASH", "script", "echo", "timeoutSeconds", 0), ctx());
    assertFalse(result.succeeded());
    assertTrue(result.output().contains("positive integer"));
  }

  @Test
  void environmentMustBeStringMap() {
    var provider = new RecordingProvider(ok(""));
    var binding = ExecuteTool.binding(provider);
    var result =
        binding
            .tool()
            .execute(
                Map.of("runtime", "BASH", "script", "echo", "environment", Map.of("FOO", 123)),
                ctx());
    assertFalse(result.succeeded());
    assertTrue(result.output().contains("string→string"));
  }

  @Test
  void environmentMustNotBeNonMap() {
    var provider = new RecordingProvider(ok(""));
    var binding = ExecuteTool.binding(provider);
    var result =
        binding
            .tool()
            .execute(
                Map.of("runtime", "BASH", "script", "echo", "environment", "not-a-map"), ctx());
    assertFalse(result.succeeded());
    assertTrue(result.output().contains("string→string"));
  }

  // ── successful dispatch ──────────────────────────────────────────────────

  @Test
  void successfulCallFormatsResultAndCarriesStructuredData() {
    var provider = new RecordingProvider(ok("hello\n"));
    var binding = ExecuteTool.binding(provider);
    var result =
        binding
            .tool()
            .execute(
                Map.of(
                    "runtime",
                    "BASH",
                    "script",
                    "echo hello",
                    "args",
                    List.of("a", "b"),
                    "workingDirectory",
                    "/tmp",
                    "timeoutSeconds",
                    7,
                    "environment",
                    Map.of("FOO", "bar"),
                    "stdin",
                    "in"),
                ctx());
    assertTrue(result.succeeded());
    assertTrue(result.output().contains("runtime BASH"));
    assertTrue(result.output().contains("exit 0"));
    assertTrue(result.output().contains("hello"));
    assertEquals(Runtime.BASH, provider.lastRequest.runtime());
    assertEquals("echo hello", provider.lastRequest.script());
    assertEquals(List.of("a", "b"), provider.lastRequest.args());
    assertEquals(Path.of("/tmp"), provider.lastRequest.workingDirectory());
    assertEquals(Duration.ofSeconds(7), provider.lastRequest.timeout());
    assertEquals(Map.of("FOO", "bar"), provider.lastRequest.environment());
    assertEquals("in", provider.lastRequest.stdin().orElseThrow());
  }

  @Test
  void timeoutFlagPropagatedToOutput() {
    var timedOut = new ExecutionResult(-1, "", "", Duration.ofMillis(50), true);
    var provider = new RecordingProvider(timedOut);
    var binding = ExecuteTool.binding(provider);
    var result =
        binding
            .tool()
            .execute(Map.of("runtime", "BASH", "script", "sleep 5", "timeoutSeconds", 1), ctx());
    assertTrue(result.succeeded(), "tool dispatch should succeed even when execution timed out");
    assertTrue(result.output().startsWith("[runtime BASH exit -1 TIMEOUT"), result.output());
  }

  @Test
  void formatIncludesStderrWhenPresent() {
    var withErr = new ExecutionResult(2, "out\n", "err\n", Duration.ofMillis(5), false);
    var provider = new RecordingProvider(withErr);
    var binding = ExecuteTool.binding(provider);
    var result = binding.tool().execute(Map.of("runtime", "BASH", "script", "x"), ctx());
    assertTrue(result.output().contains("[stderr]"));
    assertTrue(result.output().contains("err"));
  }

  // ── provider failure paths ───────────────────────────────────────────────

  @Test
  void aProviderThatThrowsReturnsToolFailureNamingItsMessage() {
    var provider = new RecordingProvider(ok(""));
    provider.throwing = new IllegalStateException("provider is closed");
    var binding = ExecuteTool.binding(provider);
    var result = binding.tool().execute(Map.of("runtime", "BASH", "script", "x"), ctx());
    assertFalse(result.succeeded());
    assertEquals("Execute: provider failed: provider is closed", result.output());
  }

  @Test
  void anErrorTheProviderThrowsIsRethrownAsItself() {
    var provider = new RecordingProvider(ok(""));
    provider.failWith = new AssertionError("host failure");
    var tool = ExecuteTool.binding(provider).tool();
    var args = Map.<String, Object>of("runtime", "BASH", "script", "x");

    var thrown = assertThrows(AssertionError.class, () -> tool.execute(args, ctx()));

    assertSame(provider.failWith, thrown);
  }

  @Test
  void emptyWorkingDirectoryIsTreatedAsUnset() {
    var provider = new RecordingProvider(ok("ok"));
    var binding = ExecuteTool.binding(provider);
    var result =
        binding
            .tool()
            .execute(Map.of("runtime", "BASH", "script", "x", "workingDirectory", ""), ctx());
    assertTrue(result.succeeded());
    // The request must NOT carry an explicit Path — empty string is treated as "no working dir".
    org.junit.jupiter.api.Assertions.assertNull(provider.lastRequest.workingDirectory());
  }

  @Test
  void aProviderThatThrowsCancellationExceptionSurfacesAsCancelled() {
    var provider = new RecordingProvider(ok(""));
    provider.throwing = new CancellationException("cancelled-mid-flight");
    var binding = ExecuteTool.binding(provider);
    var result = binding.tool().execute(Map.of("runtime", "BASH", "script", "x"), ctx());
    assertFalse(result.succeeded());
    assertEquals("Execute: cancelled", result.output());
  }

  @Test
  void aProviderExceptionWithoutAMessageSurfacesItsSimpleName() {
    var provider = new RecordingProvider(ok(""));
    provider.throwing = new UnsupportedOperationException((String) null);
    var binding = ExecuteTool.binding(provider);
    var result = binding.tool().execute(Map.of("runtime", "BASH", "script", "x"), ctx());
    assertFalse(result.succeeded());
    assertEquals("Execute: provider failed: UnsupportedOperationException", result.output());
  }

  @Test
  void formatAddsNewlineBetweenStdoutWithoutTrailingNewlineAndStderr() {
    var withErr = new ExecutionResult(2, "out-no-newline", "err\n", Duration.ofMillis(5), false);
    var provider = new RecordingProvider(withErr);
    var binding = ExecuteTool.binding(provider);
    var result = binding.tool().execute(Map.of("runtime", "BASH", "script", "x"), ctx());
    assertTrue(result.output().contains("out-no-newline"));
    assertTrue(result.output().contains("[stderr]"));
    // The formatter inserts a newline between non-newline-terminated stdout and the stderr block.
    var idx = result.output().indexOf("[stderr]");
    assertTrue(idx > 0);
    var charBefore = result.output().charAt(idx - 1);
    assertEquals('\n', charBefore);
  }

  @Test
  void cancellationBeforeDispatchReturnsFailure() {
    var provider = new RecordingProvider(ok(""));
    var binding = ExecuteTool.binding(provider);
    var token = new CancellationToken();
    token.cancel("test");
    var toolCtx =
        new ToolContext(
            SessionContext.forTesting("cancel-test"), token, Duration.ofSeconds(1), key -> false);
    var result = binding.tool().execute(Map.of("runtime", "BASH", "script", "x"), toolCtx);
    assertFalse(result.succeeded());
    assertTrue(result.output().contains("test"));
  }

  static Stream<Arguments> invalidArgumentsInValidationOrder() {
    return Stream.of(
        Arguments.of(Map.of("script", "x"), "Execute: missing required 'runtime' argument"),
        Arguments.of(
            Map.of("runtime", "cobol"),
            "Execute: unknown runtime 'cobol'. Expected one of: BASH, PYTHON, SQL, JSHELL, R,"
                + " NODE, CUSTOM"),
        Arguments.of(Map.of("runtime", "bash"), "Execute: missing required 'script' argument"),
        Arguments.of(
            Map.of("runtime", "bash", "script", "x", "args", "a"),
            "Execute: 'args' must be an array of strings"),
        Arguments.of(
            Map.of("runtime", "bash", "script", "x", "args", List.of(1)),
            "Execute: 'args' must be an array of strings"),
        Arguments.of(
            Map.of("runtime", "bash", "script", "x", "timeoutSeconds", "ten"),
            "Execute: 'timeoutSeconds' must be a positive integer"),
        Arguments.of(
            Map.of("runtime", "bash", "script", "x", "timeoutSeconds", 0, "environment", "e"),
            "Execute: 'timeoutSeconds' must be a positive integer"),
        Arguments.of(
            Map.of("runtime", "bash", "script", "x", "environment", "e"),
            "Execute: 'environment' must be an object of string→string"),
        Arguments.of(
            Map.of("runtime", "bash", "script", "x", "environment", Map.of("K", 1)),
            "Execute: 'environment' must be an object of string→string"),
        Arguments.of(
            Map.of("runtime", "bash", "script", "x", "environment", Map.of(1, "V")),
            "Execute: 'environment' must be an object of string→string"));
  }

  @ParameterizedTest
  @MethodSource("invalidArgumentsInValidationOrder")
  void invalidArgumentFailsWithExactMessageBeforeDispatch(
      Map<String, Object> args, String message) {
    var provider = new RecordingProvider(ok(""));
    var result = ExecuteTool.binding(provider).tool().execute(args, ctx());
    assertFalse(result.succeeded());
    assertEquals(message, result.output());
    assertEquals(null, provider.lastRequest);
  }

  @Test
  void unsupportedRuntimeIsRefusedBeforeTheScriptIsValidated() {
    var provider = new RecordingProvider(ok(""));
    provider.supportedRuntimes = Set.of(Runtime.PYTHON);
    var result = ExecuteTool.binding(provider).tool().execute(Map.of("runtime", "bash"), ctx());
    assertEquals(
        "Execute: runtime 'BASH' is not supported by this provider (supported: [PYTHON])",
        result.output());
    assertEquals(0, provider.calls);
  }

  @Test
  void validArgumentsBuildTheRequestTheProviderSees() {
    var provider = new RecordingProvider(ok("out"));
    var result =
        ExecuteTool.binding(provider)
            .tool()
            .execute(
                Map.of(
                    "runtime", "python",
                    "script", "print(1)",
                    "args", List.of("a", "b"),
                    "workingDirectory", "/tmp",
                    "timeoutSeconds", 7,
                    "environment", Map.of("K", "V"),
                    "stdin", "in"),
                ctx());
    assertTrue(result.succeeded(), result.output());
    var request = provider.lastRequest;
    assertEquals(Runtime.PYTHON, request.runtime());
    assertEquals("print(1)", request.script());
    assertEquals(List.of("a", "b"), request.args());
    assertEquals(Path.of("/tmp"), request.workingDirectory());
    assertEquals(Duration.ofSeconds(7), request.timeout());
    assertEquals(Map.of("K", "V"), request.environment());
    assertEquals("in", request.stdin().orElseThrow());
  }

  @Test
  void omittedOptionalArgumentsTakeTheirDefaults() {
    var provider = new RecordingProvider(ok(""));
    ExecuteTool.binding(provider)
        .tool()
        .execute(Map.of("runtime", "bash", "script", "true", "workingDirectory", ""), ctx());
    var request = provider.lastRequest;
    assertEquals(List.of(), request.args());
    assertEquals(null, request.workingDirectory());
    assertEquals(Duration.ofSeconds(5), request.timeout());
    assertEquals(Map.of(), request.environment());
    assertTrue(request.stdin().isEmpty());
  }

  @Test
  void bindingTimeoutResolverReadsPositiveTimeoutSecondsAndIgnoresInvalidValues() {
    var binding = ExecuteTool.binding(new RecordingProvider(ok("")));
    assertEquals(
        Optional.of(Duration.ofSeconds(300).plus(ExecuteTool.REAP_HEADROOM)),
        binding.resolveTimeout(
            new ToolCall("c1", ExecuteTool.NAME, Map.of("timeoutSeconds", 300))));
    assertEquals(
        Optional.empty(), binding.resolveTimeout(new ToolCall("c2", ExecuteTool.NAME, Map.of())));
    assertEquals(
        Optional.empty(),
        binding.resolveTimeout(new ToolCall("c3", ExecuteTool.NAME, Map.of("timeoutSeconds", 0))));
    assertEquals(
        Optional.empty(),
        binding.resolveTimeout(new ToolCall("c4", ExecuteTool.NAME, Map.of("timeoutSeconds", -5))));
    assertEquals(
        Optional.empty(),
        binding.resolveTimeout(
            new ToolCall("c5", ExecuteTool.NAME, Map.of("timeoutSeconds", "not-a-number"))));
  }
}
