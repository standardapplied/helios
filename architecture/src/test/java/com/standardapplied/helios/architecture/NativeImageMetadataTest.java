/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */
package com.standardapplied.helios.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.io.IOException;
import java.lang.module.ModuleFinder;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarFile;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Verifies per-module GraalVM native-image reachability metadata: every registered type exists with
 * accurate record/sealed flags, every provider wire DTO and session/core serialized type is
 * registered in its own module, every {@code ServiceLoader} provider is registered for reflective
 * construction, and {@code helios-session} declares the Panama FFM foreign downcalls used by {@code
 * LinuxSyscalls}.
 */
class NativeImageMetadataTest {

  private static final String HELIOS = "com.standardapplied.helios";
  private static final String METADATA_PREFIX = "META-INF/native-image/com.standardapplied/";
  private static final ObjectMapper MAPPER = JsonMapper.builder().build();

  private static final JavaClasses LIBRARY =
      new ClassFileImporter()
          .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
          .importPackages(HELIOS);

  private static final Map<String, String> MODULE_SENTINELS =
      Map.of(
          "helios-core", HELIOS + ".core.model.Message",
          "helios-session", HELIOS + ".session.ResultMessage",
          "helios-anthropic", HELIOS + ".anthropic.AnthropicProvider",
          "helios-gemini", HELIOS + ".gemini.GeminiProvider",
          "helios-openai", HELIOS + ".openai.OpenAIProvider",
          "helios-onnx", HELIOS + ".onnx.OnnxEmbeddingProvider",
          "helios-persistence", HELIOS + ".persistence.PgSessionStore");

  @Test
  void everyReflectConfigEntryIsValidAndMatchesClassKind() throws Exception {
    for (var entry : MODULE_SENTINELS.entrySet()) {
      var entries = readReflectConfig(entry.getKey(), entry.getValue());
      assertFalse(entries.isEmpty(), () -> entry.getKey() + " reflect-config.json is empty");
      for (var item : entries.entrySet()) {
        var type = Class.forName(item.getKey());
        var recordFlag = item.getValue().path("allRecordComponents").asBoolean(false);
        assertEquals(
            type.isRecord(),
            recordFlag,
            () ->
                item.getKey()
                    + " in "
                    + entry.getKey()
                    + " has allRecordComponents="
                    + recordFlag
                    + " but isRecord="
                    + type.isRecord());
      }
    }
  }

  @Test
  void providerApiDtosAreAllRegisteredInTheirOwnModule() throws Exception {
    assertApiPackageRegistered(
        "helios-anthropic", HELIOS + ".anthropic.api", Set.of("AnthropicJson"));
    assertApiPackageRegistered("helios-gemini", HELIOS + ".gemini.api", Set.of("GeminiJson"));
    assertApiPackageRegistered("helios-openai", HELIOS + ".openai.api", Set.of("OpenAIJson"));

    var geminiEntries =
        readReflectConfig("helios-gemini", MODULE_SENTINELS.get("helios-gemini")).keySet();
    assertTrue(
        geminiEntries.containsAll(
            Set.of(
                HELIOS + ".gemini.GeminiFileResource",
                HELIOS + ".gemini.GeminiFileResource$Status",
                HELIOS + ".gemini.ResumableUpload$UploadResponse")));
  }

  @Test
  void coreAndSessionSerializedTypesAndSealedSubtypesAreRegistered() throws Exception {
    var coreEntries = readReflectConfig("helios-core", MODULE_SENTINELS.get("helios-core"));
    var requiredCore = new HashSet<String>();
    requiredCore.addAll(
        Set.of(
            HELIOS + ".core.model.Message",
            HELIOS + ".core.model.ToolCall",
            HELIOS + ".core.model.InlineFile",
            HELIOS + ".core.model.FileReference",
            HELIOS + ".core.model.Role",
            HELIOS + ".core.model.FinishReason",
            HELIOS + ".core.model.Citation",
            HELIOS + ".core.model.Response$Usage",
            HELIOS + ".core.common.CostEstimate",
            HELIOS + ".core.common.Provenanced",
            HELIOS + ".core.common.FieldProvenance",
            HELIOS + ".core.common.Source",
            HELIOS + ".core.common.Confidence",
            HELIOS + ".core.tool.ToolResult",
            HELIOS + ".core.tool.ToolOutcome"));
    addPermittedSubclasses(requiredCore, HELIOS + ".core.tool.ToolOutcome");
    assertMissingNone("helios-core", coreEntries.keySet(), requiredCore);

    var sessionEntries =
        readReflectConfig("helios-session", MODULE_SENTINELS.get("helios-session"));
    assertTrue(
        sessionEntries
            .get(HELIOS + ".session.ResultMessage")
            .path("allPermittedSubclasses")
            .asBoolean(false),
        "ResultMessage must declare allPermittedSubclasses=true for SessionEntry$RunEnded");

    var requiredSession = new HashSet<String>();
    requiredSession.addAll(
        Set.of(
            HELIOS + ".session.ResultMessage",
            HELIOS + ".session.QueryEvent",
            HELIOS + ".session.SerializedError",
            HELIOS + ".session.UserMessage",
            HELIOS + ".session.hooks.HookOutcome",
            HELIOS + ".session.hooks.HookPhase",
            HELIOS + ".session.store.MessageOrigin",
            HELIOS + ".session.store.SessionEntry",
            HELIOS + ".session.store.SessionEntryJson$Batch",
            HELIOS + ".session.ask.AskUserQuestionOption",
            HELIOS + ".session.ask.AskUserQuestionRequest",
            HELIOS + ".session.ask.AskUserQuestionResponse"));
    addPermittedSubclasses(requiredSession, HELIOS + ".session.ResultMessage");
    addPermittedSubclasses(requiredSession, HELIOS + ".session.QueryEvent");
    addPermittedSubclasses(requiredSession, HELIOS + ".session.store.SessionEntry");
    addPermittedSubclasses(requiredSession, HELIOS + ".session.hooks.HookOutcome");
    assertMissingNone("helios-session", sessionEntries.keySet(), requiredSession);
  }

  @Test
  void everyServiceLoaderProviderRegistersPublicConstructors() throws Exception {
    for (var entry : MODULE_SENTINELS.entrySet()) {
      var codeSource = codeSourceOf(entry.getValue());
      var providers =
          ModuleFinder.of(codeSource).findAll().stream()
              .flatMap(ref -> ref.descriptor().provides().stream())
              .flatMap(provides -> provides.providers().stream())
              .toList();
      if (providers.isEmpty()) {
        continue;
      }
      var config = readReflectConfig(entry.getKey(), entry.getValue());
      for (var provider : providers) {
        var node = config.get(provider);
        assertNotNull(
            node, () -> provider + " must be listed in " + entry.getKey() + " reflect-config.json");
        assertTrue(
            node.path("allPublicConstructors").asBoolean(false)
                || node.path("allDeclaredConstructors").asBoolean(false),
            () -> provider + " must enable reflective constructor access");
      }
    }
  }

  @Test
  void sessionReachabilityMetadataDeclaresLinuxSyscallForeignDowncalls() throws Exception {
    var codeSource = codeSourceOf(MODULE_SENTINELS.get("helios-session"));
    var resource = METADATA_PREFIX + "helios-session/reachability-metadata.json";
    var raw = readResource(codeSource, resource);
    assertNotNull(raw, () -> "missing " + resource + " in " + codeSource);

    var downcalls = MAPPER.readTree(raw).path("foreign").path("downcalls");
    assertTrue(downcalls.isArray(), "foreign.downcalls must be an array");
    assertEquals(4, downcalls.size(), "expected 4 LinuxSyscalls downcall signatures");

    var signatures = new HashSet<String>();
    for (var downcall : downcalls) {
      assertEquals("jint", downcall.path("returnType").asString());
      assertTrue(downcall.path("options").path("captureCallState").asBoolean(false));
      var params = new StringBuilder();
      for (var param : downcall.path("parameterTypes")) {
        if (!params.isEmpty()) {
          params.append(',');
        }
        params.append(param.asString());
      }
      var signature = params.toString();
      signatures.add(signature);
      if (signature.equals("jint,void*,jint,jint")) {
        assertEquals(3, downcall.path("options").path("firstVariadicArg").asInt(-1));
      }
    }
    assertEquals(
        Set.of("jint,void*,jint,jint", "jint,void*,jint", "jint,void*,jint,void*", "jint"),
        signatures);
  }

  private static void assertApiPackageRegistered(
      String artifactId, String apiPackage, Set<String> excludedSimpleNames) throws Exception {
    var registered = readReflectConfig(artifactId, MODULE_SENTINELS.get(artifactId)).keySet();
    var required =
        LIBRARY.stream()
            .filter(type -> type.getPackageName().equals(apiPackage))
            .filter(type -> !excludedSimpleNames.contains(type.getSimpleName()))
            .filter(type -> !type.getSimpleName().endsWith("Builder"))
            .filter(type -> !type.isAnonymousClass())
            .map(JavaClass::getName)
            .collect(Collectors.toSet());
    assertFalse(required.isEmpty(), () -> "expected DTO types in " + apiPackage);
    assertMissingNone(artifactId, registered, required);
  }

  private static void addPermittedSubclasses(Set<String> target, String sealedName)
      throws ClassNotFoundException {
    var permitted = Class.forName(sealedName).getPermittedSubclasses();
    if (permitted == null) {
      return;
    }
    for (var subtype : permitted) {
      if (subtype.isInterface() && subtype.isSealed()) {
        addPermittedSubclasses(target, subtype.getName());
      } else {
        target.add(subtype.getName());
      }
    }
  }

  private static void assertMissingNone(
      String artifactId, Set<String> registered, Set<String> required) {
    var missing = required.stream().filter(name -> !registered.contains(name)).sorted().toList();
    assertTrue(
        missing.isEmpty(), () -> artifactId + " reflect-config.json is missing types: " + missing);
  }

  private static Map<String, JsonNode> readReflectConfig(String artifactId, String sentinel)
      throws Exception {
    var resource = METADATA_PREFIX + artifactId + "/reflect-config.json";
    var raw = readResource(codeSourceOf(sentinel), resource);
    assertNotNull(raw, () -> "missing " + resource);
    var root = MAPPER.readTree(raw);
    assertTrue(root.isArray(), () -> resource + " must be a JSON array");
    var entries = new HashMap<String, JsonNode>();
    for (var element : root) {
      var name = element.path("name").asString();
      assertFalse(name.isBlank(), () -> "blank name in " + resource);
      assertFalse(entries.containsKey(name), () -> "duplicate entry " + name + " in " + resource);
      entries.put(name, element);
    }
    return entries;
  }

  private static Path codeSourceOf(String className)
      throws ClassNotFoundException, URISyntaxException {
    var type = Class.forName(className);
    return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
  }

  private static String readResource(Path codeSource, String resource) throws IOException {
    if (Files.isDirectory(codeSource)) {
      var file = codeSource.resolve(resource);
      return Files.isRegularFile(file) ? Files.readString(file) : null;
    }
    try (var jar = new JarFile(codeSource.toFile())) {
      var entry = jar.getJarEntry(resource);
      if (entry == null) {
        return null;
      }
      try (var stream = jar.getInputStream(entry)) {
        return new String(stream.readAllBytes());
      }
    }
  }
}
