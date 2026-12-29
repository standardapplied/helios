# Security Policy

## Supported Versions

Security fixes are released on the latest `3.2.x` line on
[Maven Central](https://central.sonatype.com/namespace/com.standardapplied).

| Version | Supported |
| --- | --- |
| `3.2.x` | Yes |
| `< 3.2` | No |

## Reporting a Vulnerability

**Please do not report security vulnerabilities in public GitHub issues or pull requests.**

Report suspected vulnerabilities privately through
[GitHub Security Advisories](https://github.com/standardapplied/helios/security/advisories/new)
(or reach Standard Applied Intelligence Labs via [standardapplied.com/contact](https://standardapplied.com/contact)).

Please include:

- The affected module(s) and Helios version
- Steps to reproduce or a minimal proof of concept
- Expected security boundary vs. observed behavior
- Any suggested mitigation or patch, if known

We aim to acknowledge reports within 2 business days and coordinate a fix and disclosure timeline
with the reporter.

## Security Model and Scope

Before reporting a boundary bypass, please review [docs/security.md](docs/security.md), which
documents Helios's explicit threat model and deployment prerequisites—including:

- Workspace confinement (`OpenatFs` descriptor-based confinement requires Linux with native access)
- `LocalProcessExecutionProvider` (shares the host OS boundary; untrusted code requires an OS
  container or microVM)
- `helios-runtime` HTTP server (fail-secure off loopback; authentication required for non-loopback
  binds)
- Secret redaction and reversible PII/PHI cloaking (`Cloak`)
