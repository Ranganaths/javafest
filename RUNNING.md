# How to run the examples

Everything below is verified against this machine: JDK 21, sbt 1.11.4,
Python 3.13 via `uv`, Ollama with `llama3.2:3b` installed.

---

## Contents

1. [Prerequisites](#prerequisites)
2. [Choose a backend](#choose-a-backend)
3. [Example 1 — support tickets](#example-1--support-tickets)
4. [Example 2 — PDF triage](#example-2--pdf-triage)
5. [Example 3 — System One vs System Two](#example-3--system-one-vs-system-two)
6. [Tests](#tests)
7. [Configuration reference](#configuration-reference)
8. [Troubleshooting](#troubleshooting)

---

## Prerequisites

| Tool | Needed for | Check |
| --- | --- | --- |
| **JDK 21** | all examples | `java -version` |
| **sbt** | all examples | `sbt --version` |
| **Python 3.13 + `uv`** | the Kev backend only | `uv --version` |
| **Ollama** | example 3 only | `ollama --version` |

Install the Scala side (once):

```bash
cd /home/ranganaths/Documents/projects/javafest
sbt compile          # downloads dependencies, ~1 min the first time
```

---

## Choose a backend

Examples 1 and 2 need a decision model. Pick one:

| Backend | Cost | Setup | Quality |
| --- | --- | --- | --- |
| **[Kev](https://github.com/jaredpalmer/kev)** (local) | Free | one script | 0.648 accuracy — good enough to run the code, not to trust the answers |
| **[Jev](https://docs.typesafe.ai)** (hosted) | $0.042 / M input tokens | an API key | 0.857 accuracy — the quality reference |

Both speak the same `POST /v1/systemone` protocol, so **swapping between
them is a config change, not a code change.**

### Start Kev (free, local, no API key)

```bash
cd /home/ranganaths/Documents/projects/javafest
./run-local.sh
```

The script starts Kev if it is not already running, then runs **example 1**.
First run takes ~5 min (clone + `uv sync` + model download); later runs take
~15 s to load the model.

To start Kev **without** running an example, or to check it by hand:

```bash
cd /tmp/opencode/kev
export UV_PYTHON_INSTALL_DIR=/tmp/opencode/uv-python
~/.pyenv/versions/3.11.3/bin/uv run --extra serve --python 3.13 \
  python -m kev.serve --run jaredpalmer/kev-0.8b --device cpu --port 8009
```

Verify it is up:

```bash
curl -s http://127.0.0.1:8009/v1/models
```

> **Kev's `uv` must not be a pyenv shim.** On this machine the shim
> intercepts `uv` and breaks the install. The script uses the real binary at
> `~/.pyenv/versions/3.11.3/bin/uv`. Override with `UV_BIN=/path/to/uv`.

### Get a Jev key (hosted, paid)

```bash
export TYPESAFE_API_KEY=your-key-here
```

Then leave `DECISION_ENDPOINT` unset — the default is `https://api.typesafe.ai`.

---

## Example 1 — support tickets

Classifies support tickets into a department, rates urgency, and decides
whether to escalate to a human.

```bash
cd /home/ranganaths/Documents/projects/javafest
DECISION_ENDPOINT=http://127.0.0.1:8009 \
DECISION_API_KEY=local \
DECISION_MODEL=kev-latest \
sbt run
```

Expected output:

```
--- Ticket T-1042: Charged twice for my subscription ---
  department : billing
  priority   : low
  confidence : 0.86
  action     : auto-reply + route

--- Ticket T-2001: Password reset not working ---
  department : account
  priority   : low
  confidence : 0.61
  action     : escalate to human agent

--- Ticket T-3003: API returning 500 errors ---
  department : technical
  priority   : high
  confidence : 0.99
  action     : auto-reply + route

--- Ticket T-4004: Question about pricing tiers ---
  department : sales
  priority   : low
  confidence : 0.69
  action     : escalate to human agent
```

**Shortcut:** if Kev is already running, `./run-local.sh` does all of the
above in one command.

For the hosted API, drop the three `DECISION_*` variables and set only the
key:

```bash
export TYPESAFE_API_KEY=your-key-here
sbt run
```

---

## Example 2 — PDF triage

Parses a PDF **locally** with PDFBox, then triages the extracted text. The
PDF's bytes never leave your machine.

```bash
cd /home/ranganaths/Documents/projects/javafest
DECISION_ENDPOINT=http://127.0.0.1:8009 \
DECISION_API_KEY=local \
DECISION_MODEL=kev-latest \
sbt 'runMain docs.pdf.PdfMain'
```

Note the `runMain` and the full class name — this is the second entry point,
so `sbt run` would ask you which one you meant.

Expected output:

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

The three PDFs are **generated in code** — nothing to download, no files in
the repository.

---

## Example 3 — System One vs System Two

Runs the same benchmark against Kev (System One) and llama3.2 via Ollama
(System Two), side by side.

This example needs **both** backends.

### 1. Start Kev

```bash
cd /home/ranganaths/Documents/projects/javafest
./run-local.sh        # this also runs example 1; that is fine
```

Or start it by hand as shown [above](#start-kev-free-local-no-api-key).

### 2. Start Ollama

```bash
ollama serve &
```

Check it is up:

```bash
curl -s http://127.0.0.1:11434/api/tags
```

### 3. Pull the model

```bash
ollama pull llama3.2:3b
```

Already installed on this machine. Other models you could use:

```bash
ollama pull llama3.1:8b      # more accurate, much slower on CPU
ollama pull qwen2.5:7b        # more accurate, much slower on CPU
```

### 4. Run the comparison

```bash
cd /home/ranganaths/Documents/projects/javafest
DECISION_ENDPOINT=http://127.0.0.1:8009 \
DECISION_API_KEY=local \
DECISION_MODEL=kev-latest \
OLLAMA_MODEL=llama3.2:3b \
sbt 'runMain compare.CompareMain'
```

Expected output (a real run — the numbers vary, see the note below):

```
document                           System One (Kev)           System Two (llama3.2)
--------------------------------------------------------------------------------------

invoice
  System One: ok  type=invoice    urgency=low      escalate=0.70  probs=1.00   3554 ms
  System Two: ok  type=invoice    urgency=high     escalate=0.08  probs=1.00  31671 ms
contract-with-liability-cap
  System One: ok  type=contract   urgency=low      escalate=0.72  probs=1.00   3315 ms
  System Two: ok  type=contract   urgency=medium   escalate=0.55  probs=1.01  34451 ms
financial-report
  System One: ok  type=report     urgency=low      escalate=0.68  probs=1.00   3132 ms
  System Two: ok  type=report     urgency=high     escalate=0.00  probs=1.00  31294 ms

summary
-------
  type correct          System One 3/3   System Two 3/3
  probabilities sum to 1  System One 3/3   System Two 3/3
  total latency         System One  10001 ms   System Two  97416 ms
```

> **This takes ~2 minutes.** llama3.2 generates tokens on CPU, so each
> document takes 15–35 s against Kev's ~3 s.

> **The System Two numbers move between runs.** llama3.2 is not
> deterministic even at temperature 0. The System One column does not move
> at all. That difference is itself part of the point.

---

## Tests

```bash
cd /home/ranganaths/Documents/projects/javafest
sbt test
```

16 tests. They need **no network, no API key, no GPU and no Ollama** — every
test runs against a local fake that speaks the same wire protocol.

```
16 tests passed. 0 tests failed. 0 tests ignored.
```

---

## Configuration reference

Every setting can be given as an environment variable or as a system
property; the **system property wins**.

```bash
# system property form
sbt -DDECISION_ENDPOINT=http://127.0.0.1:8009 run
```

### System One backend (examples 1, 2, and 3)

| Setting | Default | Meaning |
| --- | --- | --- |
| `DECISION_ENDPOINT` | `https://api.typesafe.ai` | Base URL of the System One server |
| `DECISION_API_KEY` | falls back to `TYPESAFE_API_KEY` | Bearer token |
| `DECISION_MODEL` | `jev-latest` | Model id — use `kev-latest` for Kev |

### System Two backend (example 3 only)

| Setting | Default | Meaning |
| --- | --- | --- |
| `OLLAMA_ENDPOINT` | `http://127.0.0.1:11434` | Ollama's base URL |
| `OLLAMA_MODEL` | `llama3.2:3b` | Which Ollama model to use |
| `OLLAMA_API_KEY` | `ollama` | Ollama ignores it; the OpenAI-compatible API wants one |

### Backend switches at a glance

| Scenario | `DECISION_ENDPOINT` | `DECISION_MODEL` |
| --- | --- | --- |
| Kev, local (free) | `http://127.0.0.1:8009` | `kev-latest` |
| Jev, hosted (paid) | unset (defaults to `api.typesafe.ai`) | unset (defaults to `jev-latest`) |

---

## Troubleshooting

### `sbt run` asks "Multiple main classes detected"

There are three entry points. Use `runMain` with the full name:

```bash
sbt 'runMain support.Main'
sbt 'runMain docs.pdf.PdfMain'
sbt 'runMain compare.CompareMain'
```

`sbt run` alone runs `support.Main`.

### `uv` fails with a pyenv shim error

Use the real binary and pin the interpreter:

```bash
export UV_PYTHON_INSTALL_DIR=/tmp/opencode/uv-python
~/.pyenv/versions/3.11.3/bin/uv python install 3.13
~/.pyenv/versions/3.11.3/bin/uv sync --extra serve --python 3.13
```

Or set `UV_BIN` when running the script:

```bash
UV_BIN=/path/to/uv ./run-local.sh
```

### Kev does not come up

Check the log:

```bash
tail -50 /tmp/opencode/kev-server.log
```

The usual cause is that the model download was interrupted. Delete the
checkout and let the script redo it:

```bash
rm -rf /tmp/opencode/kev
./run-local.sh
```

### `Transport error: connection timed out` against Ollama

The default zio-http timeout is 30 s, and a local LLM on CPU can exceed it.
Example 3 already raises the timeout to 5 minutes. If you hit this in your
own code, use a client with longer timeouts:

```scala
ZLayer.succeed(
  ZClient.Config.default.copy(
    connectionTimeout = Some(java.time.Duration.ofMinutes(5)),
    bodyReadTimeout    = Some(java.time.Duration.ofMinutes(5)),
  )
) >>> ZClient.fromConfig
```

### `MissingApiKey` / `401 Authentication`

`DECISION_API_KEY` is unset and `TYPESAFE_API_KEY` is too. For Kev, set
`DECISION_API_KEY=local` — Kev's default is an open server and ignores the
value.

### The comparison shows System Two failing to decode

Expected, and retried automatically. llama3.2 sometimes answers with
malformed JSON, a missing field, or a missing brace. The example retries up
to three times and reports how many retries it needed:

```
System Two needed a retry on  2 of 3 documents
```

A retry means the answer could not be *decoded*, not that it was wrong.

### Nothing is listening on port 8009

Kev is not running. Start it with `./run-local.sh`.

### Ollama: `connection refused` on port 11434

Ollama is not serving. Start it:

```bash
ollama serve &
```
