# Customer Support Triage with a System One model (Scala 3)

A small, complete example of using a **System One decision model** to triage customer
support tickets.

System One models are not chat models. They never write text. You send them a piece of
**state** and a set of **typed questions**, and they answer with **calibrated
probabilities** your Scala code branches on directly. No output parsing, no regex, no
hallucinated enum values.

Two interchangeable backends, same code:

| Backend | Cost | Where it runs |
| --- | --- | --- |
| **[Jev](https://docs.typesafe.ai)** (TypeSafe AI) | $0.042 / M input tokens | Hosted API |
| **[Kev](https://github.com/jaredpalmer/kev)** (Apache-2.0) | Free | Your laptop / your GPU |

## The examples

| Example | What it shows |
| --- | --- |
| **This one** — support tickets | The core pattern: text in, typed questions, typed answers, a routing decision |
| **[PDF triage](src/main/scala/docs/pdf/README.md)** — `docs.pdf.PdfMain` | The same pattern over a PDF. The PDF's text is extracted **locally** with PDFBox, so the file's bytes never leave your machine |
| **[System One vs System Two](src/main/scala/compare/README.md)** — `compare.CompareMain` | The same benchmark run against Kev (System One) and llama3.2 via Ollama (System Two), side by side |

## Run them

Full instructions for all three: **[RUNNING.md](RUNNING.md)**.

The short version:

```bash
# 1. start Kev (free, local) and run example 1 — support tickets
./run-local.sh

# 2. example 2 — PDF triage
DECISION_ENDPOINT=http://127.0.0.1:8009 DECISION_API_KEY=local DECISION_MODEL=kev-latest \
  sbt 'runMain docs.pdf.PdfMain'

# 3. example 3 — System One vs System Two (needs `ollama serve` too)
ollama serve & ollama pull llama3.2:3b
DECISION_ENDPOINT=http://127.0.0.1:8009 DECISION_API_KEY=local DECISION_MODEL=kev-latest \
  sbt 'runMain compare.CompareMain'

# tests — no network, no API key, no GPU, no Ollama
sbt test
```


## The usecase

A support ticket arrives. We ask three atomic questions in one round-trip:

| Question | Type | Meaning |
| --- | --- | --- |
| `department` | `Choice` | Which team owns this? billing / technical / account / sales |
| `urgency` | `Score` | How urgent? an ordered 3-level rubric |
| `needsHuman` | `Noul` | Does a human need to look at this? |

Then ordinary Scala code turns those answers into a routing decision.

## Run it

See **[RUNNING.md](RUNNING.md)** for full instructions for all three examples.

### Option 1 — free, local, self-hosted (Kev)

```bash
./run-local.sh
```

That's it. The script starts Kev if it isn't running (first time only: ~5 min to
download and install, ~15 s to load the model), then runs the app against it.

```
==> Kev is already serving at http://127.0.0.1:8009
==> Running the triage example...
--- Ticket T-1042: Charged twice for my subscription ---
  department : billing
  priority   : low
  confidence : 0.86
  action     : auto-reply + route
...
```

To point an example at a Kev you started by hand:

```bash
DECISION_ENDPOINT=http://127.0.0.1:8009 \
DECISION_API_KEY=local \
DECISION_MODEL=kev-latest \
sbt run
```

<details>
<summary>Hardware notes, from an actual run on this machine</summary>

Kev needs **Python 3.12 or 3.13** and a `uv` that is not shadowed by a pyenv shim.

| Model | Needs | This machine (no GPU, 15 GB RAM) |
| --- | --- | --- |
| Kev-0.8B | 4 GB GPU, or CPU | ✅ ~1–1.4 s/ticket on an i9 |
| Kev-4B | L40S/H100, or 32 GB Mac (MLX) | ❌ |
| Kev-9B / 27B | 17–66 GB | ❌ |

On Linux without an NVIDIA GPU, only Kev-0.8B with `--device cpu` fits. MLX is
Apple-Silicon only, so the CPU path is the fallback. Expect ~10 s of model loading
before the first request, and ~2 GB of RAM.

If `uv` is a pyenv shim, call the real binary and pin the interpreter:

```bash
export UV_PYTHON_INSTALL_DIR=/tmp/uv-python
~/.pyenv/versions/3.11.3/bin/uv python install 3.13
~/.pyenv/versions/3.11.3/bin/uv sync --extra serve --python 3.13
```

</details>

### Option 2 — hosted Jev (paid)

Get a key from the [TypeSafe console](https://console.typesafe.ai/), then:

```bash
export TYPESAFE_API_KEY=your-key-here
sbt run
```

Same output, same code — only the endpoint differs.

### Option 3 — tests, no model needed

```bash
sbt test
```

Runs against a local fake that speaks the same protocol. No network, no API key, no GPU.

Both print the same thing:

```
--- Ticket T-1042: Charged twice for my subscription ---
  department : billing
  priority   : low
  confidence : 0.86
  action     : auto-reply + route
```

## Measured results (Kev-0.8B, CPU, no GPU)

The output above is a real run against a self-hosted Kev-0.8B on an Intel i9 laptop
(no GPU). Four tickets, all classified correctly:

| Ticket | Department | Priority | Confidence | Action |
| --- | --- | --- | --- | --- |
| Charged twice for my subscription | billing ✓ | low | 0.86 | auto-reply |
| Password reset not working | account ✓ | low | 0.61 | escalate |
| API returning 500 errors | technical ✓ | high | 0.99 | auto-reply |
| Question about pricing tiers | sales ✓ | low | 0.69 | escalate |

Latency was ~1.0–1.4 s per ticket on CPU (Jev is 70–500 ms hosted).

Note the first ticket: the model rated a "card overdrawn, sorted today" complaint as
**low** priority. That is Kev-0.8B's honest answer, not a bug in the routing code — its
distribution was 0.42 Low / 0.25 Medium / 0.33 High. The larger Kev models are
considerably sharper; and the fix below is what makes the *distribution* usable.

## Configuration

| Setting | Default | Meaning |
| --- | --- | --- |
| `DECISION_ENDPOINT` | `https://api.typesafe.ai` | Base URL of the System One server |
| `DECISION_API_KEY` | falls back to `TYPESAFE_API_KEY` | Bearer token |
| `DECISION_MODEL` | `jev-latest` | Model id (`kev-latest` for Kev) |

System properties (`-DDECISION_ENDPOINT=…`) override environment variables.

**Swapping backends is a config change, not a code change** — that is the whole point of
the `POST /v1/systemone` protocol being shared.

## The code

Everything lives in
[`src/main/scala/support/TicketRouter.scala`](src/main/scala/support/TicketRouter.scala).

The core is one `ask` call. The `NamedTuple` keys become both the wire question ids and
the field names of the typed result:

```scala
ask(
  state,
  (
    department = Question.Choice("Which team should handle this ticket?", departments),
    urgency    = Question.Score("How urgent is this ticket?", urgency),
    needsHuman = Question.Noul("Does this ticket need a human agent rather than an automated reply?"),
  ),
).answers.map: answers =>
  // answers.department : ChoiceAnswer
  // answers.urgency    : ScoreAnswer
  // answers.needsHuman : Probability
  ...
```

The result is fully typed at compile time — `answers.department.choice` is a `String`,
`answers.urgency.score` is a `Double`, and every probability is a `Probability` that is
provably within `[0.0, 1.0]`.

### Thresholds live in your code, not the model's head

The model gives you a distribution; deciding what to *do* about it is ordinary business
logic.

**Read the level probabilities, not the expected score.** A `Score` answer has both, and
they disagree. The expected score is the probability-weighted mean of the levels, so one
confident "High" gets dragged down by the tail. A real production-outage ticket came
back as:

```
"urgency": { "score": 1.6368, "probabilities": { "0": 0.1297, "1": 0.1039, "2": 0.7665 } }
```

76.65% of the mass is on "High", but the expected score is 1.64 — under 2.0, so a
`score >= 2.0` threshold calls it "medium". The distribution says what the model
actually believes; the mean smooths it away.

```scala
val urgencyProbs = answers.urgency.probabilities
val highProb     = urgencyProbs.get(2).map(_.unwrap).getOrElse(0.0)
val medProb      = urgencyProbs.get(1).map(_.unwrap).getOrElse(0.0)

Routing(
  department = answers.department.choice,
  priority =
    if highProb >= UrgentProbabilityThreshold then "high"
    else if medProb >= UrgentProbabilityThreshold then "medium"
    else "low",
  needsHuman = answers.needsHuman.unwrap >= HumanEscalationThreshold || confidence < HumanEscalationThreshold,
  confidence = confidence,
)
```

This is the point of the model: it judges, your code acts.

### Choosing the backend

```scala
val live: URLayer[Client, DecisionModel] =
  ZLayer.scoped {
    ZIO.service[Client].flatMap { client =>
      val endpoint = env("DECISION_ENDPOINT").getOrElse(DefaultEndpoint)
      val apiKey   = env("DECISION_API_KEY").orElse(env("TYPESAFE_API_KEY")).getOrElse("")
      val model    = env("DECISION_MODEL").getOrElse(DefaultModel)

      val url = decode(endpoint).fold(
        e => throw new IllegalArgumentException(s"bad DECISION_ENDPOINT '$endpoint': $e"),
        identity,
      )

      TypeSafe
        .layer(TypeSafe.ApiKey(apiKey), ModelId(model), url)
        .build
        .map(_.get[DecisionModel])
        .provideSome[Scope](ZLayer.succeed(client))
    }
  }
```

`TypeSafe.layer(apiKey, model, endpoint)` — the `endpoint` parameter is what makes a
self-hosted model possible. The provider code is identical either way.

## The wire format

One `POST {endpoint}/v1/systemone` with a bearer token. The request the program sends:

```json
{
  "state": "Subject: Charged twice\n\nI was charged twice.",
  "model": "jev-latest",
  "questions": {
    "department": {
      "type": "choice",
      "instructions": "Which team should handle this ticket?",
      "criteria": {
        "billing": "Payment, subscription, invoice or refund questions",
        "technical": "Bugs, outages, errors or integration problems",
        "account": "Login, password, permissions or account settings",
        "sales": "Pricing plans, upgrading, quotes or new purchases"
      }
    },
    "urgency": {
      "type": "score",
      "instructions": "How urgent is this ticket?",
      "criteria": ["Low: ...", "Medium: ...", "High: ..."]
    },
    "needsHuman": {
      "type": "noul",
      "instructions": "Does this ticket need a human agent rather than an automated reply?"
    }
  }
}
```

The response is keyed by question id:

```json
{
  "model": "jev-latest",
  "answers": {
    "department": { "type": "choice", "choice": "billing", "confidence": 0.91, "probabilities": { "...": 0.0 } },
    "urgency":    { "type": "score",  "score": 2.0, "confidence": 0.88, "legend": { "0": "Low" }, "probabilities": { "0": 0.02 } },
    "needsHuman": { "type": "noul",   "noul": 0.12 }
  },
  "usage": { "input_tokens": 120, "output_tokens": 12 }
}
```

## Library

Uses [`zio-decisions`](https://github.com/jamesward/zio-decisions)
(`com.jamesward %% "zio-decisions" % "0.2.0`), a Scala 3 / ZIO library whose
`typesafe.TypeSafe` provider speaks the Jev / System One API. The provider is
provider-neutral underneath, so it also supports OpenAI's Decisions API via
`openai.OpenAI.live`.

## Tests

```bash
sbt test
```

The tests run against a local fake that speaks the Jev wire protocol, so they need no
network, no API key and no GPU.

## Choosing a backend: quality vs cost

Measured by the model authors on the community Decision Index (new sources, i.e.
datasets neither model trained on):

| Model | Accuracy | Brier (lower better) | Notes |
| --- | --- | --- | --- |
| Jev (hosted) | 0.857 | 0.211 | Paid; the reference |
| Kev-27B | 0.851 | 0.225 | Needs an 80 GB GPU |
| Kev-9B | 0.820 | 0.289 | 32 GB Mac or L40S |
| Kev-4B | 0.817 | 0.269 | 32 GB Mac or L40S |
| Kev-0.8B | 0.648 | 0.481 | Any laptop |

Caveats worth knowing before you migrate:

- **Confidence differs.** At a 5% error budget Jev can automate ~0.70 of decisions;
  Kev-4B/9B/27B manage 0.52–0.69. Revalidate your thresholds on your own data.
- **Knowledge questions regress.** Kev-27B trails Jev on MMLU-Pro (0.675 vs 0.840).
  Routing and entailment are fine; recall-style QA is not.
- **Fine-tuning is the real win.** Kev documents a support workload where a fine-tune
  took Kev-4B from 67.7% → 73.6% accuracy, and 34% → 48% of decisions automatable at a
  5% error budget. A fine-tune also refits the calibration temperature on *your* labels,
  which is what makes the thresholds trustworthy.
- **Jev's edge is its RLCD training.** Kev is not Jev with the same brain; it is a
  different, smaller, independently trained model.

## Notes

- `zio-decisions` 0.2.0's published POM lists `org.scala-lang:scala-reflect:3.9.0` and
  `org.scala-lang:scalap:3.9.0`, which are Scala 2.13 artifacts and do not exist for
  Scala 3. `build.sbt` excludes them and pins `scala3-library` directly.
- Cost on the hosted API is input-only: $0.042 per million input tokens, output is
  free. There are no output tokens, because there is no output text.
