/* Copyright (c) 2026 Standard Applied Intelligence Labs | SPDX-License-Identifier: MIT */

package com.standardapplied.helios.session;

import com.standardapplied.helios.core.common.Strings;
import com.standardapplied.helios.core.schema.OutputSchema;
import com.standardapplied.helios.core.schema.RawOutputCapturePolicy;
import com.standardapplied.helios.core.schema.StructuredContentParser;
import com.standardapplied.helios.core.schema.StructuredOutputParseException;
import com.standardapplied.helios.session.loop.SessionJson;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * Validates a caller's requested {@link OutputSchema} against the session's configured schema and
 * parses a {@link ResultMessage.Success} into a typed {@link StructuredResult}.
 */
final class StructuredResults {

  private final OutputSchema<?> sessionSchema;
  private final RawOutputCapturePolicy capturePolicy;

  StructuredResults(SessionOptions options) {
    this.sessionSchema = options.outputSchema().orElse(null);
    this.capturePolicy = options.model().rawOutputCapturePolicy();
  }

  <T> StructuredResult<T> run(
      UserMessage message, OutputSchema<T> schema, Function<UserMessage, ResultMessage> runner) {
    Objects.requireNonNull(message, "message must not be null");
    Objects.requireNonNull(schema, "schema must not be null");
    if (sessionSchema != null
        && (!sessionSchema.type().equals(schema.type())
            || !sessionSchema.schema().equals(schema.schema()))) {
      throw new IllegalArgumentException(
          "schema "
              + schema.type().getName()
              + " differs from the session's output schema "
              + sessionSchema.type().getName());
    }
    var terminal = runner.apply(message);
    if (!(terminal instanceof ResultMessage.Success success)) {
      return new StructuredResult.Ended<>(terminal);
    }
    return parse(success, schema);
  }

  private <T> StructuredResult<T> parse(ResultMessage.Success success, OutputSchema<T> schema) {
    if (Strings.isBlank(success.result())) {
      return new StructuredResult.Unparsed<>(
          success,
          new StructuredOutputParseException(
              List.of(
                  "run ended with Success but produced no result to parse as "
                      + schema.type().getSimpleName()),
              success.result(),
              capturePolicy));
    }
    try {
      return new StructuredResult.Parsed<>(
          success,
          StructuredContentParser.parse(
              success.result(), schema, SessionJson.BINDING, capturePolicy));
    } catch (StructuredOutputParseException failure) {
      return new StructuredResult.Unparsed<>(success, failure);
    }
  }
}
