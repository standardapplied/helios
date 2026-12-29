# Security

The security primitives Helios provides and the boundaries it does not: one secret registry per
session that redacts what tools return, a cloak that keeps personal data out of what a model is
sent, OS-level isolation guidance for `Execute` tools, confinement of every filesystem path the
framework opens, and an HTTP surface that authenticates every request. Each section says what is
enforced and what is left to the deployer. Back to the [README](../README.md#production-readiness).

- [Secret redaction](#secret-redaction)
- [Cloaking sensitive values](#cloaking-sensitive-values)
- [Least-privilege deployment](#least-privilege-deployment)
- [Workspace confinement](#workspace-confinement)
- [Other boundaries](#other-boundaries)

## Secret redaction

`core.common.SecretRegistry` holds secret values by name; its `redactor()` replaces each with
`<redacted:NAME>`. A session has one (`SessionOptions.withSecretRegistry`, default empty). **A
secret a tool returns never reaches the model or anything the session emits:** the session redacts
every tool result once, before its event, hooks and history, and the error text it reports. Output
cut at a size cap, or by a kill at a timeout or a cancel, loses any trailing start of a secret.
Redaction matches the exact value: a tool that prints a secret encoded (base64, as in a Basic
`Authorization` header, or URL-encoded) or in another case is not redacted. User messages, the system prompt and the
model's output are not redacted; the `withSecretRegistry` Javadoc lists what else is not.
Accepted values: `SecretRegistry` Javadoc.

<!-- snippet: ToolSnippets#secretRegistry -->
```java
var registry = new SecretRegistry();
registry.register("STRIPE_KEY", System.getenv("STRIPE_KEY"));
registry.register("GH_TOKEN", System.getenv("GH_TOKEN"));

var options = SessionOptions.newBuilder().withModel(model).withSecretRegistry(registry).build();
```

A [`CommandGrant`](tools-and-permissions.md#commandgrant-a-cli-without-its-secrets) registers its
environment values in the same registry, so one registry on the session and on its grants keeps a
token out of what the agent reads back.

## Cloaking sensitive values

`core.cloak.Cloak` keeps personal data, health and financial identifiers out of what a model
provider receives, without losing them from the conversation. A session built `withCloak(cloak)`
sends its model a request in which the cloak replaces every value its detectors find with a placeholder such as `[EMAIL_1]` before a
request is sent, and puts the value back wherever the answer uses the placeholder: in streamed
text, in thinking and in tool-call arguments. **The model sees placeholders; tools, events, results
and the stored history hold the real values.**

<!-- snippet: ToolSnippets#cloak -->
```java
var cloak =
    Cloak.newBuilder()
        .withDetector(
            PatternDetector.newBuilder()
                .withStandardPattern(StandardPattern.EMAIL)
                .withStandardPattern(StandardPattern.SSN)
                .withStandardPattern(StandardPattern.PAYMENT_CARD)
                .withPattern("MEDICAL_RECORD_NUMBER", Pattern.compile("MRN-\\d{8}"))
                .build())
        .withDetector(new SecretDetector(registry))
        .withObserver(counts -> LOGGER.info(() -> "cloaked " + counts))
        .build();

var options = SessionOptions.newBuilder().withModel(model).withCloak(cloak).build();
```

- **Detectors.** A `Detector` returns where the sensitive values stand in a text. Every text goes
  to each detector in the order added, and overlapping findings become one placeholder, so a
  deterministic pass and a model pass chain by adding both.
  - `PatternDetector` finds what a strict shape, a checksum or a cue phrase identifies.
    `PatternDetector.standard()` covers every `StandardPattern` except `DATE` (`EMAIL`, `PHONE`,
    `SSN`, `PAYMENT_CARD` by Luhn, `IBAN` by mod-97, `ROUTING_NUMBER` by the ABA checksum,
    `IP_ADDRESS` for IPv4, `URL`, and the US employer number `TAX_ID`) and every
    `StandardIdentifier`: a value that looks like any other token and is recognised by the phrase
    before it, such as `MRN`, `Member ID`, `Case No.`, `License`, `Account`, `Serial` or
    `password` (`MEDICAL_RECORD_NUMBER`, `HEALTH_PLAN_ID`, `CASE_NUMBER`, `LICENSE_NUMBER`,
    `ACCOUNT_NUMBER`, `TAX_ID`, `DEVICE_ID`, `SECRET`). Only the value is cloaked, not the cue.
    `DATE` is opt-in, `withStandardPattern(StandardPattern.DATE)`, because a model often has to
    reason about dates (deadlines, ages, notice periods) and a cloaked date cannot be reasoned
    about. `withStandardIdentifier` adds one identifier to a builder, `withIdentifierAfter` your
    own cue phrases (`withIdentifierAfter("BOOKING", "booking ref", "pnr")` finds `AB12CD` in
    `Booking ref: AB12CD`), `withPattern` your own identifiers with an optional check, and
    `withValue` a value you already know, such as the name of a party to a contract, found
    whatever its case and white space.
  - `SecretDetector` finds the values of a `SecretRegistry`, which closes the gap above: with it a
    registered secret is cloaked in user messages and the system prompt too.
  - A model-backed detector finds what a shape cannot, such as names and free-text addresses, for
    labels you choose. `helios-onnx` provides GLiNER 2.5 through `DetectorProvider` (see
    [PII detection with GLiNER](embeddings-and-pii.md#pii-detection-with-gliner)); chain it
    after `PatternDetector` inside a `CachingDetector`. Its recall depends on the labels and the
    text, so it narrows the gap rather than closing it.
  - `NamePartsDetector` wraps a detector that finds names and adds their short forms: after
    `Brightwater Medical Group, Inc.` or `Alan Whitfield` is found, every stand-alone `Brightwater`,
    `Alan` and `Whitfield` in the same text is cloaked too. You name the labels that mark a name,
    `new NamePartsDetector(gliner, Set.of("PERSON", "ORGANIZATION"))`. It is opt-in because it
    over-cloaks: a place or an ordinary word inside a name (`Delaware Valley Health`, `April Rose`)
    is hidden wherever it stands capitalized. Words of fewer than three letters, generic words of
    English names (`Medical`, `Group`, `University`) and a capitalized name word written without a
    capital (`will` after `Will Grant`) are left.
- **What is cloaked.** The text of every message, the system prompt included, and every string
  value in the arguments of the tool calls in history. Tool definitions, an output schema, map
  keys, numbers and provider metadata are sent as they are.
- **Stable placeholders, no stored state.** One value has one placeholder throughout a request,
  numbered per label by first appearance. The wrapper keeps nothing between calls, so one wrapped
  model serves any number of sessions, and a history that only grows renders to the same text each
  turn, which prompt caching and signed reasoning need. An answer restores only placeholders its
  own request issued; text that already looks like a placeholder is cloaked as `[LITERAL_n]`.
- **Found once, cloaked from there on.** A value any detector finds is also cloaked wherever else
  it stands in that message and in every later one (four characters or more, and not inside a
  longer word), so a name a model detector catches in a contract's preamble does not slip through
  in clause 14. Earlier messages are not changed, which keeps the history's prefix stable.
- **Fails closed.** A detector that throws fails the call with a `CloakException` before anything
  is sent. So does a message with an inline file or a file reference, which a cloak cannot scan,
  unless the cloak is built with `AttachmentPolicy.SEND_UNCLOAKED`.
- **Audit.** `withObserver` receives, for each request before it is sent, the number of distinct
  values cloaked per label, and no value.

What a cloak does not do:

- **It is not anonymisation.** A value no detector finds is sent as it is. Patterns find structured
  identifiers, not names or free-text addresses.
- **A compactor's model is its own.** `withCloak` covers the session's turns, the model its hooks
  are handed and every subagent that sets no cloak of its own. A `SummarizingCompactor` calls the
  summary model it was built with: build it over `cloak.wrap(summaryModel)`. Outside a session,
  `cloak.wrap(model)` is the same cloak on any `Model`.
- **Structured output is checked cloaked.** The provider validates the answer before it is
  restored, so a schema `format` or `enum` on a cloaked field can reject it; a rejected attempt
  stays in history as the model wrote it. The restored answer is then parsed again, so the typed
  value and a submit validator see real values.
- **Traces and stores hold real values**, as the session does: set a redactor on `PgConfig` and
  protect the session store as the data requires.

## Least-privilege deployment

`LocalProcessExecutionProvider` launches child processes through `BoundedProcess` (argv-only,
cleared environment, capped output, descendant kill on timeout), so child commands share whatever
OS confinement the Helios process itself runs under. For untrusted workloads or model-written code,
either run the Helios executor inside a locked-down container/microVM or plug a remote/container
`ExecutionProvider` (Docker, Podman, Incus, or a cloud microVM). Example rootless Podman boundary:

```bash
podman run --rm \
  --network none \
  --read-only --tmpfs /tmp \
  --cap-drop ALL --security-opt no-new-privileges \
  --pids-limit 256 --memory 1g \
  -v /opt/helios/app:/opt/helios/app:ro \
  -v /srv/tenant-42/workspace:/workspace:ro \
  docker.io/library/eclipse-temurin:25-jre \
  java --enable-native-access=ALL-UNNAMED -cp '/opt/helios/app/*' your.Executor
```

- `--network none` removes every interface but loopback inside the container; the host's listeners
  and the wider network are unreachable. Replace it with an egress-filtered network only for
  workloads that need one.
- `--read-only --tmpfs /tmp` gives subprocesses a private tmpfs scratch directory and nothing else
  writable. Mount the workspace read-only and let host-owned tools (`Read`, `Grep` and `Glob` on a
  `WorkspaceRoot`) mediate access.
- `--cap-drop ALL --security-opt no-new-privileges` blocks privilege escalation inside the
  container; `--pids-limit` and `--memory` bound fork bombs and memory abuse.

## Workspace confinement

`WorkspaceRoot` is the confinement contract for `Read`, `Grep`, `Glob`, `LS` and filesystem memory,
at the workspace or any [curated-corpus](tools-and-permissions.md#a-curated-corpus) root. A
lexical check refuses `..` and absolute paths without dereferencing anything. `root()` is canonical.
`resolveSafe` canonicalises the deepest *existing* prefix, rejecting outside, dangling and looping
links even for a not-yet-existing leaf. Explicitly configured root aliases and requests through
legitimate in-workspace aliases remain supported; returned paths use their canonical spelling.

Strict I/O does not trust that earlier path check. It descends from the filesystem root using
directory descriptors and single-component no-follow `openat` calls, including every ancestor of
the workspace root. An `O_PATH` descriptor pins the leaf for metadata inspection without opening a
FIFO or device for I/O. Only a regular file is reopened through the kernel's `/proc/self/fd`
namespace, while its descriptor remains owned by the stream. Size-limited reads validate that pinned
target and enforce the byte budget during reading, including concurrent growth. `Grep` sniffs and
searches the same bounded content. MIME detection does not invoke platform detectors that might
reopen an unconfined pathname.

Directory creation (`mkdirat`), deletion (`unlinkat`) and directory enumeration also use pinned
directory descriptors. Walkers never follow directory symlinks, and content tools skip non-regular
entries. `LS` can display symlink metadata without following it. A missing workspace root is not
recreated. New files and directories are owner-only (0600/0700, further restricted by the process
umask); existing permissions are preserved. Default output creates or truncates, `CREATE_NEW`
remains exclusive, and `DELETE_ON_CLOSE` is explicitly unsupported in strict mode.

`FileSystemMemoryBackend` is strictly narrower: a `/memories/...` path must canonicalise to exactly
its lexical location under `<root>/.agent/memory`, so any symlink in that path, even one pointing at
another file inside the workspace, is refused for `view`, `create`, `strReplace`, `insert`, `delete`
and `list`. That directory is reserved in every workspace: `Read`, `Grep`, `Glob` and `LS` refuse a
path in it and walkers skip it, so it is reachable only through `MemoryRead` and `MemoryWrite`
(`Execute` is not covered; the sandbox is the boundary there). Memory always uses strict I/O, even
if supplied a trusted-mode workspace. Memory content is strict UTF-8; invalid text is rejected
before creating directories or opening a write target.

Strict mode requires Linux x86-64 or AArch64, the default filesystem and a mounted `/proc/self/fd`.
It uses JDK 25's Foreign Function & Memory API to call libc; no downloaded native library, compiler
or private JDK API is needed. Enable native access for the session module:

```text
java --enable-native-access=com.standardapplied.helios.session --module-path ... --module your.application/your.Main
```

For a classpath application, use `java --enable-native-access=ALL-UNNAMED -cp ... your.Main`.
Maven tests configure these grants automatically. The host grant is not propagated to `JvmSandbox`
child JVMs. Construction fails closed when native access, the filesystem or the platform is
unsupported, including macOS and Windows; there is no automatic weaker fallback.

`new WorkspaceRoot(root, false)` is the explicit, portable **trusted-workspace** opt-out, never a
preset default. It permits symlinks outside the root and does not provide race-resistant ancestor
confinement: a concurrent writer that swaps in a symlink after a path was authorised, or after a
walked entry was checked against the permission policy, can redirect the operation. Use it only
when nothing else writes to the workspace while the agent runs, or when every process that can
write it may also read every target a symlink in it may reach. It does not relax filesystem
memory's requirements.

Descriptor confinement prevents symlink substitution from redirecting an operation. It is not a
filesystem snapshot: an opened inode remains the operation's target after a rename, and another
writer can still edit its contents. Hard links, bind mounts, a hostile kernel or a process that can
modify the host's mount namespace require OS-level isolation. Permission keys assume a
case-sensitive filesystem: on a case-insensitive one (an ext4 casefold directory, vfat, SMB) a path
spelled in another case names the same file under a different key, so path rules there are out of
scope like hard links. These file tools are not a sandbox for arbitrary code execution.

## Other boundaries

- **`CommandGrant`** gives each call a temporary working directory unless `withCwd` sets one, and
  refuses an argument holding a registered secret; see
  [CommandGrant](tools-and-permissions.md#commandgrant-a-cli-without-its-secrets).
- **`OnnxModelDownloader`** refuses absolute paths and traversal in the file names Hugging Face
  supplies, against the local model cache.
- **`PgConfig`** rejects a schema name that does not match Postgres' unquoted-identifier shape,
  so a configuration-driven schema name cannot inject SQL through the table qualifier.
- **The HTTP surface** binds loopback by default and authenticates every request; see
  [Authentication and limits](http.md#authentication-and-limits).
- **Trace tables** store payloads verbatim unless you set a redactor; see
  [What the trace tables hold](observability-and-persistence.md#what-the-trace-tables-hold).
