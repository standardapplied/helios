/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */
package com.standardapplied.helios.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.standardapplied.helios.core.cloak.DetectorProvider;
import com.standardapplied.helios.core.embedding.EmbeddingProvider;
import com.standardapplied.helios.core.model.ModelProvider;
import java.io.IOException;
import java.lang.module.ModuleDescriptor;
import java.lang.module.ModuleFinder;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.jar.JarFile;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Verifies that every Helios SPI provider declared via JPMS {@code provides} also ships the
 * matching {@code META-INF/services/<service>} resource so classpath consumers discover providers
 * through {@link ServiceLoader}.
 */
class ServiceLoaderClasspathTest {

  private static final List<String> MODULE_SENTINELS =
      List.of(
          "com.standardapplied.helios.core.model.Model",
          "com.standardapplied.helios.session.AgentSession",
          "com.standardapplied.helios.runtime.AgentHttpService",
          "com.standardapplied.helios.anthropic.AnthropicProvider",
          "com.standardapplied.helios.gemini.GeminiProvider",
          "com.standardapplied.helios.openai.OpenAIProvider",
          "com.standardapplied.helios.onnx.OnnxEmbeddingProvider",
          "com.standardapplied.helios.persistence.PgSessionStore",
          "com.standardapplied.helios.repl.ReplSession",
          "com.standardapplied.helios.testing.ScriptedModel",
          "com.standardapplied.helios.skills.Skills");

  @Test
  void modelProvidersAreDiscoverableOnTheClasspath() {
    var names =
        ModelProvider.providers().stream().map(ModelProvider::name).collect(Collectors.toSet());
    assertEquals(Set.of("anthropic", "gemini", "openai"), names);

    var loaded =
        ServiceLoader.load(ModelProvider.class).stream()
            .map(provider -> provider.type().getName())
            .collect(Collectors.toSet());
    assertEquals(
        Set.of(
            "com.standardapplied.helios.anthropic.AnthropicProvider",
            "com.standardapplied.helios.gemini.GeminiProvider",
            "com.standardapplied.helios.openai.OpenAIProvider"),
        loaded);
  }

  @Test
  void onnxProvidersAreDiscoverableOnTheClasspath() {
    assertFalse(DetectorProvider.providers().isEmpty());
    assertFalse(EmbeddingProvider.providers().isEmpty());
  }

  @Test
  void everyModuleProvidesClauseHasMatchingMetaInfServicesFile() throws Exception {
    for (var sentinel : MODULE_SENTINELS) {
      var codeSource = codeSourceOf(sentinel);
      for (var provides : moduleDescriptorOf(codeSource).provides()) {
        assertServiceFileMatches(codeSource, provides);
      }
    }
  }

  private static void assertServiceFileMatches(Path codeSource, ModuleDescriptor.Provides provides)
      throws IOException {
    var resource = "META-INF/services/" + provides.service();
    var lines = readResourceLines(codeSource, resource);
    assertFalse(
        lines.isEmpty(),
        () -> codeSource + " declares provides " + provides.service() + " without " + resource);
    for (var provider : provides.providers()) {
      assertTrue(
          lines.contains(provider),
          () -> resource + " in " + codeSource + " is missing provider " + provider);
    }
  }

  private static Path codeSourceOf(String className)
      throws ClassNotFoundException, URISyntaxException {
    var type = Class.forName(className);
    return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
  }

  private static ModuleDescriptor moduleDescriptorOf(Path codeSource) {
    return ModuleFinder.of(codeSource).findAll().stream()
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("no module descriptor at " + codeSource))
        .descriptor();
  }

  private static List<String> readResourceLines(Path codeSource, String resource)
      throws IOException {
    String content;
    if (Files.isDirectory(codeSource)) {
      var file = codeSource.resolve(resource);
      if (!Files.isRegularFile(file)) {
        return List.of();
      }
      content = Files.readString(file);
    } else {
      try (var jar = new JarFile(codeSource.toFile())) {
        var entry = jar.getJarEntry(resource);
        if (entry == null) {
          return List.of();
        }
        try (var stream = jar.getInputStream(entry)) {
          content = new String(stream.readAllBytes());
        }
      }
    }
    return content
        .lines()
        .map(line -> line.contains("#") ? line.substring(0, line.indexOf('#')) : line)
        .map(String::trim)
        .filter(line -> !line.isEmpty())
        .toList();
  }
}
