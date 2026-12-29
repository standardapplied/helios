# Local embeddings and PII detection

`helios-onnx` runs local ONNX Runtime models for vector embeddings and GLiNER PII/PHI detection
with no external API calls. Back to the [README](../README.md).

- [Embeddings](#embeddings)
- [PII detection with GLiNER](#pii-detection-with-gliner)

## Embeddings

`helios-onnx` computes vector embeddings with ONNX Runtime. Models download from Hugging Face on
first use and are cached locally (`EmbeddingConfig.defaults()` caches under `~/.helios/models/`).

<!-- snippet: OnnxSnippets#embeddings -->
```java
try (var model =
    EmbeddingProvider.resolve(OnnxModelId.NOMIC_EMBED_V1_5.id(), EmbeddingConfig.defaults())) {
  float[] vector = model.embed("A man is eating food.").getOrThrow();
}
```

| `OnnxModelId` | Dimensions | Architecture | Max tokens |
|---|---|---|---|
| `NOMIC_EMBED_V1_5` | 768 | encoder | 8,192 |
| `EMBEDDING_GEMMA_300M` | 768 | decoder | 2,048 |
| `HARRIER_OSS_V1_270M` | 640 | multilingual decoder | 32,768 |
| `HARRIER_OSS_V1_0_6B` | 1,024 | multilingual decoder | 32,768 |

Each model ships with default query and document prefixes; pass a custom prefix per call when a
different task needs different instructions, or `null` for the model's default:

<!-- snippet: OnnxSnippets#embeddingPrefixes -->
```java
model.embedQuery(
    query, "Instruct: Given a brief professional summary, find the matching profile\nQuery: ");
model.embedDocument(doc, null);
```

## PII detection with GLiNER

`helios-onnx` also runs [GLiNER 2.5](https://huggingface.co/fastino/gliner2.5-multi-v1) (Fastino,
multilingual, Apache-2.0) as a `Detector` for a [cloak](security.md#cloaking-sensitive-values): you
choose the labels, such as `person` or `medical record number`, and it finds the spans of a text
that match them, which patterns cannot do for names and free-text addresses. The model downloads
from Hugging Face on first use into the same cache as embeddings, and a detection is labelled with
your label upper-cased (`MEDICAL_RECORD_NUMBER`). Put the deterministic `PatternDetector` first and
the model behind a `CachingDetector`, so each turn scans only its new messages:

<!-- snippet: OnnxSnippets#glinerDetector -->
```java
var config =
    DetectorConfig.newBuilder()
        .withLabels(List.of("person", "street address"))
        .withLabel("medical record number", "the number a clinic gives a patient")
        .build();
var gliner = DetectorProvider.resolve(OnnxDetectorModelId.GLINER_2_5_MULTI.id(), config);
var cloak =
    Cloak.newBuilder()
        .withDetector(PatternDetector.standard())
        .withDetector(new CachingDetector(gliner, 1_000_000))
        .build();
var options = SessionOptions.newBuilder().withModel(model).withCloak(cloak).build();
```

A label can carry a description, as `withLabel("medical record number", "the number a clinic gives a
patient")` does above: a sentence of at most 200 characters that tells the model what the label
means. It is a hint, not a guarantee, and how much it helps depends on the text.

The model often finds a full name and misses the surname or short company name used after it.
`new NamePartsDetector(gliner, Set.of("PERSON", "ORGANIZATION"))` adds those short forms, at the
cost of some over-cloaking (see [cloaking](security.md#cloaking-sensitive-values)); wrap that in the
`CachingDetector`.

The detector holds the model until you close it. The model takes about 1.1 GB on disk and about
2 GB of memory, and runs on the CPU: roughly 80 ms for a 20-word text and 260 ms for 200 words on
4 cores. `OnnxDetectorModelId.GLINER_2_5_SMALL` is the English-only model of the same family, about
280 MB on disk, under 1 GB of memory and about half the latency, for English text.
Both are ONNX exports of Fastino's weights, published under
[`standardapplied`](https://huggingface.co/standardapplied) and pinned to a commit. A text of more than 384 words is read in overlapping windows. How much it finds depends on
the labels you choose and on the text: it is an aid that raises recall, not a guarantee, so a
value it misses is sent as it is.
