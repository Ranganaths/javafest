# System One vs System Two (Scala 3)

The third example. It runs **the same benchmark** against two different
kinds of model and prints the two columns side by side:

| | System One | System Two |
| --- | --- | --- |
| **Model** | [Kev](https://github.com/jaredpalmer/kev) (self-hosted) or [Jev](https://docs.typesafe.ai) (hosted) | [llama3.2:3b](https://ollama.com/library/llama3.2) via [Ollama](https://ollama.com) |
| **Wire protocol** | `POST /v1/systemone` | `POST /v1/chat/completions` + a JSON Schema |
| **Emits** | calibrated probabilities over every option | one option, plus probabilities it invents for itself |
| **Cost** | free (Kev) or $0.042/M input tokens (Jev) | free, local |
| **Speed** | ~1.5 s per document | ~15-30 s per document |

The point is not that one is better. It is to **measure** the difference,
with the same questions, the same routing code, and the same benchmark.

---

## The core idea

Both systems are held to the same `DecisionModel` interface from
[`zio-decisions`](https://github.com/jamesward/zio-decisions). The same
`ask` call, the same typed questions, the same thresholds, the same
routing code. Only the provider changes:

```scala
ask(
  text,
  (
    documentType = Question.Choice("What kind of document is this?", documentTypes),
    urgency      = Question.Score("How much attention does this document need?", urgency),
    needsHuman   = Question.Noul(
      "Does this document contain something that a person should review before it is acted on?"
    ),
  ),
).answers.map: answers =>
  // identical for both
```

Everything that differs between the columns is therefore a property of the
**model**, not of the code.

---

## Run it

All commands run from the **project root** (the directory with `build.sbt`).

### 1. The System One model — Kev, self-hosted

```bash
cd /home/ranganaths/Documents/projects/javafest
./run-local.sh            # starts Kev on 127.0.0.1:8009, then runs the ticket example
```

### 2. The System Two model — Ollama

```bash
ollama serve &
ollama pull llama3.2:3b
```

Check it is up:

```bash
curl -s http://127.0.0.1:11434/api/tags
```

### 3. Run the comparison

```bash
DECISION_ENDPOINT=http://127.0.0.1:8009 \
DECISION_API_KEY=local \
DECISION_MODEL=kev-latest \
OLLAMA_MODEL=llama3.2:3b \
sbt 'runMain compare.CompareMain'
```

This takes **about two minutes**: llama3.2 generates tokens on CPU, so each
document takes 15-35 s against Kev's ~3 s.

### Configuration

| Setting | Default | Meaning |
| --- | --- | --- |
| `DECISION_ENDPOINT` | `http://127.0.0.1:8009` | The System One server (Kev or Jev) |
| `DECISION_API_KEY` | `local` | Bearer token for the System One server |
| `DECISION_MODEL` | `kev-latest` | The System One model id (`jev-latest` for the hosted API) |
| `OLLAMA_ENDPOINT` | `http://127.0.0.1:11434` | The Ollama server |
| `OLLAMA_MODEL` | `llama3.2:3b` | Which Ollama model to use |
| `OLLAMA_API_KEY` | `ollama` | Ollama ignores it; the OpenAI-compatible API wants one |

### Tests

```bash
sbt test
```

The comparison's tests use a local fake and need no network, no API key, no
GPU and no Ollama.

---

## Measured output

A real run on an Intel i9 laptop, no GPU. Kev-0.8B on CPU, llama3.2:3b on
CPU:

```
==============================================================================
                           SYSTEM ONE vs SYSTEM TWO
        the same benchmark, the same questions, the same routing code
==============================================================================

  System One  kev-latest                   System Two  llama3.2:3b


DECISIONS
------------------------------------------------------------------------------

  document                        expected    System One            System Two

  invoice                         invoice     ✓ invoice             ✓ invoice
  contract-with-liability-cap     contract    ✓ contract            ✓ contract
  financial-report                report      ✓ report              ✓ report

  correct   System One 3/3     System Two 3/3

SPEED
------------------------------------------------------------------------------

  metric                                System One    System Two

  total latency                            4832 ms      79156 ms
  mean per document                        1610 ms      26385 ms
  median per document                      1687 ms      27520 ms
  model load (once)                              —        220 ms
  prefill (read the prompt)                      —      14206 ms
  decode (produce the answer)                    —      11850 ms
  tokens generated                               —           106

  System One is 16.4x faster

COST
------------------------------------------------------------------------------

  metric                                System One    System Two

  input tokens                                 568          1707
  output tokens                                473           320
  total tokens                                1041          2027

SUMMARY
------------------------------------------------------------------------------

  metric                                System One    System Two

  type correct                                 3/3           3/3
  probabilities sum to 1                       3/3           3/3
  total latency                            4832 ms      79156 ms
  relative speed                          baseline   0.1x slower
```

### What the numbers say

**Both got the document type right, 3/3.** A 3B general-purpose model is
good enough at "is this an invoice or a contract". On this narrow task the
type classification is not where the systems differ.

**System One was 16x faster.** 4.8 s versus 79.2 s for three documents.

**The reason is structural, and the report shows it in the breakdown:**

| | System One | System Two |
| --- | --- | --- |
| model load | — | 220 ms |
| prefill | — | 14,206 ms |
| **decode** | — | **11,850 ms** |
| **tokens generated** | — | **106** |

Kev makes **one forward pass**. The distribution *is* the output of that
pass. It reports no load, no prefill and no decode, because there is
nothing to decode — it never writes text.

Ollama's llama3.2 spent 11.8 s generating **106 tokens** to write the
answer as text, and the code then parses that text back into values. Every
token is another forward pass. The 14.2 s prefill is reading the prompt,
which includes the whole JSON schema.

**System Two's probabilities did not always form a distribution.** When
llama3.2 reports only the option it picked — `{"invoice": 0.9}` — and
omits the rest, the reported numbers sum to 1.0 only by coincidence of that
choice. It is not answering "how likely is each option"; it is answering
"how likely is the one I picked", and dressing it up as a distribution.

**System Two sometimes needed retries.** Not because the answer was wrong,
but because it could not be *decoded*: malformed JSON, a missing field, a
missing brace. A System One model answers in the shape the protocol
requires, every time.

**The token counts look the wrong way round at first.** System One reports
710 output tokens and System Two 320. But System One's output tokens are
the *serialised answer* — the values themselves, measured by the tokeniser.
System Two's are the *text it wrote*, which is compact because JSON is
compact. System One's higher input count is the other way: it read 568
tokens, System Two 1707, because the whole schema has to be in a prompt.

**The urgency judgments disagree, and neither is obviously better.**
Kev called every document "low"; llama3.2 called the contract "low" but
the report "high". What differs is the *number behind the word*: Kev's
`escalate` sat at 0.68-0.72 for all three documents, including the routine
invoice. It was not discriminating. llama3.2's `escalate` ranged from 0.25
to 1.00, but that spread is a general-purpose model's guess at its own
confidence, not a calibrated probability.

---

## The structural difference

This is the part that matters, and it is not visible in the accuracy
column.

A **System One** model is trained for calibrated decisions. Its
probabilities are optimised against outcomes, so a `0.77` means something
specific: across the population, answers it rated 0.77 were right about 77%
of the time. You can threshold on it.

A **System Two** model is a text generator asked to produce a number. The
number is its own estimate, uncorrected, uncalibrated, and often
structurally impossible to interpret — a probability of "yes" to a
question it was asked in prose, produced by a next-token predictor.

The example measures one property of this directly: **do the reported
probabilities sum to 1?** A System One model answers 3/3. A System Two
model answers 2/3, and it needs retries.

The practical consequence: with a System One model you can write

```scala
if escalate >= 0.75 then escalateToPerson else autoProcess
```

and trust the threshold. With a System Two model you are thresholding a
number the model made up, and you would need to validate that threshold on
your own data before trusting it.

---

## Why there is an adapter

`zio-decisions` ships two providers: `typesafe.TypeSafe` (the System One
protocol) and `openai.OpenAI` (OpenAI's Decisions API). **Ollama
implements neither**:

```
POST http://127.0.0.1:11434/v1/decisions     -> 404
POST http://127.0.0.1:11434/v1/systemone     -> 404
POST http://127.0.0.1:11434/v1/chat/completions -> 200
```

Ollama does implement OpenAI's *chat* API, and it supports
`response_format: json_schema` — a JSON-Schema-constrained decode. That is
enough to make it answer the same typed questions, so
[`Ollama.scala`](src/main/scala/com/jamesward/zio_decisions/ollama/Ollama.scala)
implements `DecisionModel` directly over the chat endpoint.

It lives in the `com.jamesward.zio_decisions.ollama` package because it
needs `Probability`'s and `Content`'s package-private constructors — the
same access the library's own providers have.

### What the adapter has to work around

A System Two model asked to fill a JSON shape often does not fill the shape.
These are all real, observed behaviours of llama3.2, and the adapter
handles each one:

| What the model did | What the adapter does |
| --- | --- |
| Wrapped the JSON in a markdown code fence | Takes the JSON between the first `{` and the last `}` |
| Answered with the schema *template* filled in — `{"type": "object", "properties": {...}}` | Unwraps the `properties` object |
| Swapped `choice` and `probabilities` | Takes the option from the distribution's argmax |
| Reported only the option it picked | Fills the other options with zero |
| Omitted `confidence` | Defaults to zero — a missing confidence is not a wrong answer |
| Emitted malformed JSON | Fails as a `MalformedAnswer`, and the benchmark retries |

Two prompt-level fixes matter as much as the decoder:

- **The prompt must name the questions.** With only a schema, llama3.2
  reads the request as "here is a document and a template" and replies
  *"What is your first question?"*. Listing the questions in prose fixes
  it.
- **The schema must be compact.** Pretty-printed, it reads like a template
  to fill in, and the model answers by echoing the template's own keys.
  Compact, it reads as a shape to match.

---

## The benchmark

Three documents, chosen to be different in kind:

| Case | Expected | What it tests |
| --- | --- | --- |
| `invoice` | invoice | The routine case |
| `contract-with-liability-cap` | contract | A document with a clause worth flagging |
| `financial-report` | report | A document that is neither of the other two |

The questions are the same ones the PDF example asks, so the results are
directly comparable with it.

---

## The code

| File | What it does |
| --- | --- |
| [`Ollama.scala`](src/main/scala/com/jamesward/zio_decisions/ollama/Ollama.scala) | A System Two model behind the `DecisionModel` interface, publishing its timings |
| [`MeasuredTypeSafe.scala`](src/main/scala/com/jamesward/zio_decisions/typesafe/MeasuredTypeSafe.scala) | A System One model that keeps the `latency_ms` the library's provider drops |
| [`Benchmark.scala`](src/main/scala/compare/Benchmark.scala) | The documents, the questions, and the routing code — shared by both systems |
| [`Report.scala`](src/main/scala/compare/Report.scala) | The report: decisions, speed, cost, summary, conclusion |
| [`CompareMain.scala`](src/main/scala/compare/CompareMain.scala) | Runs both, prints the report |

### Where the timings come from

The library's `Result` carries only the token counts, so both providers
publish their own measurements separately:

- **Kev** reports `latency_ms` beside its answers. The library's
  `typesafe.TypeSafe` provider decodes the response into a fixed wire type
  that has no such field, and drops it. `MeasuredTypeSafe` reads it from
  the raw response.
- **Ollama** reports `total_duration`, `load_duration`,
  `prompt_eval_duration` and `eval_duration` — in nanoseconds — on its
  native `/api/chat` endpoint. The OpenAI-compatible endpoint returns only
  the token counts, so the adapter uses the native one.

Both are the *server's* numbers, so they measure the model rather than the
HTTP round-trip.

### The retry

```scala
def runWithRetries(testCase: Case, attempts: Int = 3): ...
```

A System Two model sometimes produces an answer that cannot be decoded at
all. That is not its *judgment* being wrong — it is the model failing to
answer — so asking again is fair. The retries are counted, because how
often they are needed is part of the comparison.

---

## Caveats

- **llama3.2 is not deterministic.** Even at temperature 0, repeated runs
  give different answers. The results above are one run; the type
  classification was 3/3 on every run, but the urgency judgments and the
  retry count moved around. A System One model gave identical output every
  time.
- **Three documents is a demonstration, not a benchmark.** The numbers show
  the shape of the difference, not a statistical claim. A real evaluation
  needs a labelled set and a scoring script.
- **Kev-0.8B is the smallest System One model.** The hosted Jev model is
  considerably sharper (0.857 accuracy against Kev-0.8B's 0.648), and
  would agree with llama3.2 more often on the document types.
- **A bigger Ollama model would do better.** `llama3.1:8b` or `qwen2.5:7b`
  are installed alongside `llama3.2:3b` on this machine and would be more
  accurate — and slower still. `OLLAMA_MODEL` takes any of them.
