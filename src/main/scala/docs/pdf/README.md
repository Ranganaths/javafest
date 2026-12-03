# PDF triage with a System One model (Scala 3)

The second example. It reads a PDF, extracts its text **locally**, and asks a
[System One](https://docs.typesafe.ai) model to classify and triage it.

The first example ([support tickets](../README.md)) sent text that was already
text. A PDF is not text, so this example adds the step in between:

```
PDF bytes ──▶ PDFBox (local) ──▶ text ──▶ Jev ──▶ typed answers ──▶ your code
             └─ never leaves the machine ─┘
```

**The model never sees the PDF.** It sees the text you chose to send, and
nothing else.

---

## Why extract locally

Three reasons, in order of how often they matter:

**Privacy.** A PDF often holds things you would not upload to a hosted API —
a signed contract, a payslip, a medical record. Extracting the text on your
own machine means the bytes never leave it. You decide what goes into the
state; the model sees exactly that.

**Cost.** The hosted API charges per *input token* and output tokens are
free. A PDF's text is usually a small fraction of its file size, so
extracting first is what keeps the bill proportional to how much the document
*says* rather than to how it was encoded.

**Structure.** PDF text arrives as it was laid out on the page — hard-wrapped
lines, runs of spaces used for column alignment, a form feed at every page
break. Left alone that noise dilutes the model's attention over the actual
sentences. `PdfReader.normalise` collapses the wrapping and tidies the
spacing, so the state reads like the document.

---

## The usecase

Three documents arrive. We ask three atomic questions in one round-trip:

| Question | Type | Meaning |
| --- | --- | --- |
| `documentType` | `Choice` | invoice / contract / report / receipt / other |
| `urgency` | `Score` | Routine / Notable / Critical |
| `needsHuman` | `Score`→`Noul` | does a person need to see this? |

Then ordinary Scala code turns those answers into a routing decision.

---

## Run it

All commands run from the **project root** (the directory with `build.sbt`).

### Option 1 — free, local, self-hosted (Kev)

```bash
cd /home/ranganaths/Documents/projects/javafest
./run-local.sh    # starts Kev on 127.0.0.1:8009, then runs the ticket example
```

That script starts Kev and runs the *ticket* example. For this example,
point the same Kev server at the PDF app:

```bash
DECISION_ENDPOINT=http://127.0.0.1:8009 \
DECISION_API_KEY=local \
DECISION_MODEL=kev-latest \
sbt 'runMain docs.pdf.PdfMain'
```

`runMain` and the full class name are needed: this is the second entry
point, so plain `sbt run` would ask you which one you meant.

### Option 2 — hosted Jev (paid)

```bash
export TYPESAFE_API_KEY=your-key-here
sbt 'runMain docs.pdf.PdfMain'
```

Same code, only the endpoint differs.

### Option 3 — tests, no model needed

```bash
sbt test
```

## Measured output

Two runs of the same code, one per backend. Hosted Jev first, then local
Kev-0.8B on CPU:

```
--- invoice-acme-2026-04.pdf ---      --- invoice-acme-2026-04.pdf ---
  pages      : 1                        pages      : 1
  text chars : 343                      text chars : 343
  type       : invoice                  type       : invoice
  urgency    : low                      urgency    : low
  confidence : 0.94                     confidence : 0.84
  escalate   : 0.05                     escalate   : 0.72
  action     : auto-process             action     : auto-process
```

Both backends agree on the invoice. They disagree on the contract, and the
disagreement is Kev-0.8B's, not the routing code's.

### Against hosted Jev

```
--- invoice-acme-2026-04.pdf ---
  A routine supplier invoice for a monthly subscription
  pages      : 1
  text chars : 343
  type       : invoice
  urgency    : low
  confidence : 0.94
  escalate   : 0.05
  action     : auto-process
--- contract-northwind-msa.pdf ---
  A master services agreement with an unusual liability clause
  pages      : 1
  text chars : 836
  type       : contract
  urgency    : high
  confidence : 0.88
  escalate   : 0.81
  action     : escalate to a person
--- scanned-financial-report.pdf ---
  A page with no text layer, the way a scan arrives
  pages      : 1
  text chars : 0
  no text layer: this looks like a scan
  action     : route to OCR (not sent to the model)
```

### Against local Kev-0.8B (CPU, no GPU)

A real run on an Intel i9 laptop, ~4 s per document:

```
--- invoice-acme-2026-04.pdf ---
  A routine supplier invoice for a monthly subscription
  pages      : 1
  text chars : 343
  type       : invoice
  urgency    : low
  confidence : 0.84
  escalate   : 0.72
  action     : auto-process
--- contract-northwind-msa.pdf ---
  A master services agreement with an unusual liability clause
  pages      : 1
  text chars : 836
  type       : contract
  urgency    : low
  confidence : 0.88
  escalate   : 0.74
  action     : auto-process
--- scanned-financial-report.pdf ---
  A page with no text layer, the way a scan arrives
  pages      : 1
  text chars : 0
  no text layer: this looks like a scan
  action     : route to OCR (not sent to the model)
```

Read that last document carefully. Kev-0.8B **classified the contract
correctly** (`type: contract`, 0.88 confidence) but rated it **low urgency**
and put `escalate` at 0.74 — just under the 0.75 escalation threshold — so
the contract was auto-processed. Jev rates the same document "high" and
escalates it.

That is the routing code working correctly on a weaker model, not a bug in
it. Two things are visible:

1. **The 0.75 threshold is doing its job.** At 0.74 the model is not
   confident enough to page a person, so it did not. Move the threshold to
   0.70 and the same contract would escalate. Where the threshold sits
   depends on what a miss costs you.
2. **Kev-0.8B is not sharp enough on this task.** Its accuracy is 0.648
   against 0.857 for Jev. Use it to run the code, not to trust the answers.

The `escalate` value is the one to watch. It sat at 0.72–0.74 on *both*
documents — including the routine invoice, which Jev rated 0.05. Kev-0.8B
is not discriminating well between a document that needs a person and one
that does not, so its `needsHuman` answers carry little signal.

### What this means for the threshold

The two backends disagree about the same contract. That is a property of the
model, not of the code, and it is exactly what the thresholds exist to absorb.
Revalidate them on your own documents before trusting either backend:

```scala
val EscalationThreshold = 0.75          // where a person gets involved
val UrgentProbabilityThreshold = 0.60  // how much mass a level needs
```

Both live in `DocumentTriage`. Change them, re-run against a set of
documents a person has already judged, and see whether the decisions match.

---

## The three sample PDFs

They are **generated in code** by `SamplePdfs`, so the repository carries no
binary blobs and the example runs from a clean checkout with no setup. Each
one is a different kind of document, so the decisions actually diverge rather
than showing three near-identical happy paths.

| Sample | What it is | Why it is there |
| --- | --- | --- |
| `invoice-acme-2026-04.pdf` | A supplier invoice | The routine case: confident, low urgency, auto-processed |
| `contract-northwind-msa.pdf` | A services agreement with a liability cap and a training-data clause | The interesting case: the model puts 0.77 on "Critical" |
| `scanned-financial-report.pdf` | A page with no text layer | The scan case: nothing to ask about, so it goes to OCR |

### The scan case is a first-class case

A PDF with no text layer is *not* an empty document. Sending it would ask the
model to judge nothing, and a low confidence score would come back for a
reason that has nothing to do with the document's content. `PdfReader` reports
`isEmpty`, and the example routes those files to OCR instead of to the model.

(For a genuinely scanned page, the other option is Jev's `Box` and image
support — send the rendered page as an image asset. That needs the
`TypeSafe-Danger-Zone-Images: true` header and a vision-capable model, so it
is out of scope for this example.)

---

## The code

| File | What it does |
| --- | --- |
| [`PdfReader.scala`](src/main/scala/docs/pdf/PdfReader.scala) | Extracts text from a PDF with PDFBox; normalises it |
| [`SamplePdfs.scala`](src/main/scala/docs/pdf/SamplePdfs.scala) | Builds the three sample PDFs in memory |
| [`DocumentTriage.scala`](src/main/scala/docs/pdf/DocumentTriage.scala) | The typed questions and the routing decision |
| [`PdfMain.scala`](src/main/scala/docs/pdf/PdfMain.scala) | Wires it together; picks the endpoint |
| [`FakeJevServer.scala`](src/main/scala/docs/pdf/FakeJevServer.scala) | A local stand-in for the Jev API, used by the tests |

### Reading the PDF

```scala
val extracted = PdfReader.extract(path)
val text      = PdfReader.normalise(extracted.text)
```

`PdfReader.extract` takes a `Path`, an `Array[Byte]`, or a page range. It
returns the text plus what it learned:

```scala
final case class Extracted(
  text:       String,
  pageCount:  Int,
  isEmpty:    Boolean,   // no text layer -- a scan
  charCount:  Int,       // non-whitespace characters
)
```

### Asking the model

Same shape as the support-ticket example. The `NamedTuple` keys are the wire
question ids *and* the field names of the result:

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
  // answers.documentType : ChoiceAnswer
  // answers.urgency      : ScoreAnswer
  // answers.needsHuman   : Probability
  ...
```

### Reading the level probabilities, not the expected score

This is the same trap as the support-ticket example, and the sample contract
is built to walk into it.

The contract's urgency comes back as:

```json
"urgency": { "score": 1.6368, "probabilities": { "0": 0.1297, "1": 0.1039, "2": 0.7665 } }
```

76.65% of the mass is on "Critical", but the expected score is 1.64 — under
2.0. A threshold on the score calls it "medium"; the model means "Critical".
The expected score is the probability-weighted mean, so one confident "Critical"
gets dragged down by the tail. The distribution is what the model actually
believes.

```scala
val levelProbs = answers.urgency.probabilities
val highProb   = levelProbs.get(2).map(_.unwrap).getOrElse(0.0)
val medProb    = levelProbs.get(1).map(_.unwrap).getOrElse(0.0)

urgency =
  if highProb >= UrgentProbabilityThreshold then "high"
  else if medProb >= UrgentProbabilityThreshold then "medium"
  else "low"
```

The thresholds live in your code, not in the model's head.

---

## Configuration

Identical to the support-ticket example:

| Setting | Default | Meaning |
| --- | --- | --- |
| `DECISION_ENDPOINT` | `https://api.typesafe.ai` | Base URL of the System One server |
| `DECISION_API_KEY` | falls back to `TYPESAFE_API_KEY` | Bearer token |
| `DECISION_MODEL` | `jev-latest` | Model id (`kev-latest` for Kev) |

System properties (`-DDECISION_ENDPOINT=…`) override environment variables.

---

## Notes

- **PDFBox 3.0.7** is the only new dependency. It is a pure-JVM library, so
  there is no native image library to install.
- **`PdfReader.normalise` drops the form feed** at each page boundary, so the
  model does not see a page break it cannot interpret. If page boundaries
  matter to your questions — "what is on page 3?" — keep them and say so in
  the instructions instead.
- **The standard-14 PDF fonts are Latin-1 only.** `SamplePdfs.sanitise`
  replaces the characters they cannot encode, so a curly quote in your own
  sample text will not throw deep inside PDFBox at save time.
- **Kev-0.8B is weak on this task.** The README's quality table puts it at
  0.648 accuracy, and it will not reliably spot a liability clause. The
  hosted Jev model is the quality reference; the local Kev server is there to
  show that the same code runs on both.
