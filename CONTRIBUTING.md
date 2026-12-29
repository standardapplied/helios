# Contributing to Helios

Thank you for your interest in contributing to Helios. Helios aims to stay small, explicit, and
production-grade: plain Java 25+, minimal dependencies, and strict deterministic quality gates.

## Before you open a large PR

For new modules, public API changes, or architectural shifts, open an issue first so we can agree
on scope and design before you invest time in implementation. Small bug fixes, documentation
improvements, and focused tests can go straight to a pull request.

## Development setup

- **Java 25+** (Temurin recommended)
- **Maven** via the bundled wrapper (`./mvnw`)
- **Docker / Podman** (optional, required only for `helios-persistence` Testcontainers tests)

### Common commands

```bash
./mvnw -B clean verify   # full build: tests, coverage, PMD/CPD, ArchUnit, Javadoc, compiled doc snippets
./mvnw spotless:apply    # format code (Google Java Format, 2-space indent)
```

## Engineering standards

The full list of coding conventions, PMD rules, ArchUnit boundaries, and testing rules lives in
[AGENTS.md](AGENTS.md). Key expectations:

- **Coverage:** Every library module is gated at >=95% instruction and >=90% branch coverage via
  JaCoCo.
- **Deterministic tests:** No `Thread.sleep`, wall-clock timing assertions, or timed waits in tests
  (enforced by PMD).
- **Formatting and static analysis:** Spotless (Google Java Format), PMD, CPD, ArchUnit, Javadoc,
  and CycloneDX SBOM checks must pass cleanly.
- **Documentation snippets:** Every Java code block in [README.md](README.md) and `docs/` is
  compiled and verified against the build, and relative markdown links are checked automatically.
- **Keep `helios-core` dependency-free:** `helios-core` has zero external runtime dependencies.

## Pull requests

1. Keep PRs focused on a single concern.
2. Add or update tests covering the changed behavior (including edge cases and failure modes).
3. Update `CHANGELOG.md` under `## Unreleased` and relevant files under `docs/` when changing
   user-visible behavior.
4. Run `./mvnw -B clean verify` before pushing.

## License and conduct

By contributing, you agree that your contributions will be licensed under the [MIT License](LICENSE)
and that you will abide by the [Code of Conduct](CODE_OF_CONDUCT.md).
