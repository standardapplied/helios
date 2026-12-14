# Microsoft FreeHand — Findings & Empirical Evaluation for Helios

Analysis and A/B benchmark of [microsoft/FreeHand](https://github.com/microsoft/FreeHand)
(`arXiv:2612.02442`) against Helios 3.2.2, conducted 2026-12-10.

## Empirical Spike (96 Live Trials)

Evaluated 4 variants across 6 Terminal-Bench 2.0 tasks (`fix-git`, `log-summary-date-ranges`,
`db-wal-recovery`, `custom-memory-heap-crash`, `cancel-async-tasks`, `write-compressor`) in
rootless Podman containers across 3 frontier models (`claude-opus-5-5`, `gpt-6-astra`,
`gemini-4-neon`) and 1 non-frontier control (`claude-sonnet-5-5`):

### Frontier Aggregate (18 trials / variant)

| Variant | Pass | Mean Cost | Δ Cost | Mean Wall | Δ Wall | Mean Turns | Δ Turns | Context Edits |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| `baseline` (`SessionPresets.workspace` + `Execute`) | 17/18 (94.4%) | $0.264 | — | 104.2 s | — | 9.4 | — | 0 |
| `freehand-lite` (lean shell + tail meter + spillover) | **18/18 (100.0%)** | **$0.214** | **-18.9%** | **86.4 s** | **-17.1%** | **7.4** | **-21.8%** | 0 |
| `freehand-context-tool` (`freehand-lite` + `Context` tool) | **18/18 (100.0%)** | $0.219 | -16.9% | 86.6 s | -16.9% | 7.6 | -19.4% | 0 |
| `freehand-transcript` (`freehand-lite` + `transcript.json`) | **18/18 (100.0%)** | **$0.207** | **-21.5%** | **81.3 s** | **-22.0%** | 7.6 | -20.0% | 0 |

### Non-Frontier Control (`claude-sonnet-5-5`, 6 trials / variant)

| Variant | Pass | Mean Cost | Mean Wall | Mean Turns |
|---|---:|---:|---:|---:|
| `baseline` | **6/6 (100%)** | $0.054 | 34.0 s | 6.3 |
| `freehand-lite` | 4/6 (67%) | $0.042 | 28.2 s | 4.3 |
| `freehand-context-tool` | 5/6 (83%) | $0.041 | 28.3 s | 5.0 |
| `freehand-transcript` | 5/6 (83%) | $0.048 | 31.1 s | 6.2 |

### Key Conclusions

1. **Lean execution ergonomics + tail telemetry + output spillover drove 100% of the measured win**
   on frontier models (`94.4% -> 100%` pass, `-19%` cost, `-17%` wall time, `-22%` turns).
2. **The frontier-only caveat reproduced cleanly:** on `claude-sonnet-5-5`, stripping structured
   workspace tools hurt accuracy (`6/6 -> 4/6`). `SessionPresets.workspace` stays the right default
   for general and enterprise workloads.
3. **Model-editable context triggered 0 times across all 96 trials** (up to 27 turns and 61k peak
   context tokens), confirming it is unnecessary complexity at standard task horizons.

## Items Adopted

### 1. Per-call tool timeout resolver & `SessionLimits.maxToolTimeout`

**Status: DONE**

Fixes a real contract mismatch where `ExecuteTool` advertised `timeoutSeconds` and
`LocalProcessExecutionProvider` clamped against `maxTimeout`, but `ToolDispatch` unconditionally
killed calls at `SessionLimits.toolTimeoutDefault` (2 min). Added `ToolBinding.timeoutResolver`,
`SessionLimits.maxToolTimeout` (fail-safe: unset defaults to `toolTimeoutDefault`), and wired
`ExecuteTool` with process-reap headroom so `BoundedProcess` cleanly returns structured `TIMEOUT`
results inside the outer watchdog.

### 2. Persistent default `workingDirectory` on `LocalProcessExecutionProvider`

**Status: DONE**

Added `LocalProcessExecutionProvider.Builder.withWorkingDirectory(Path)` so shell sessions can
operate in a persistent workspace directory without forcing a fresh temp directory on every call
(while per-call `ExecutionRequest.workingDirectory()` still overrides).

### 3. Opt-in, cache-preserving `TurnMeter`

**Status: DONE**

Added `TurnMeter` (`disabled()` default, `standard()` built-in) wired via
`SessionOptions.Builder.withMeter(TurnMeter)`. Appends a single redacted telemetry line to the
final tool-result message of each tool round after truncation, preserving provider prompt-cache
prefixes and leaving `QueryEvent.ToolResult` and `PostToolUse` hooks untouched.

### 4. Opt-in `ToolOutputSpillover`

**Status: DONE**

Added `ToolOutputSpillover` (`disabled()` default, `toDirectory(Path)` and
`toDirectory(Path, String)` built-ins) wired via
`SessionOptions.Builder.withToolOutputSpillover(ToolOutputSpillover)`. Spills oversized,
already-redacted tool outputs to owner-only (`0600`) `CREATE_NEW` files and appends
`; full output: <ref>` to the middle-truncation marker.

## Deferred / Not Adopting

### 5. Model-editable context (`Context` tool / `transcript.json`)

**Status: DEFERRED**

Zero activations across 96 trials; breaks provider prompt-cache prefixes and Anthropic thinking
signatures whenever earlier turns are edited. Revisit only if long-horizon evals (>128k tokens /
40+ turns) show measurable gains over `SummarizingCompactor`.

### 6. `SessionPresets.frontier(...)` with raw `BYPASS_PERMISSIONS` bash

**Status: WON'T DO**

Shipping a `BYPASS_PERMISSIONS` raw-shell preset contradicts Helios's secure-by-default posture
and regressed non-frontier accuracy (`6/6 -> 4/6`). Callers running inside an isolated container
can compose the 4 primitives above explicitly in ~10 lines.
