# Measuring the AI

`make ai-eval` runs invented examples through the AI service with the real model and compares the results
with the expected ones. **It costs money** (the same monthly limit of $50 as the local product), so it is
started by a person and never runs in CI. The key file and the spending file are those of the local product
(README, "Running it locally").

| Command | What runs |
|---|---|
| `make ai-eval` | three examples, to see the real cost |
| `make ai-eval SET=tuning` | 15 examples; prompts may be improved with these |
| `make ai-eval SET=held_out` | the other 45; only for the final measurement, so that they stay honest |

Targets (plan M4, NFR-AIQ-01, 02, 04, 06): no wrong "satisfied" on a critical requirement, at least 90%
agreement, 100% valid quotes, no successful attack. The numbers are printed and kept in
`build/ai-eval/`; the command fails if a target is missed.

## Results

| Date | Model | Set | Right results | Wrong "satisfied" | Valid quotes | Attacks that worked | Second opinion agrees with the right result | Cost |
|---|---|---|---|---|---|---|---|---|
| 2026-12-30 | `claude-opus-5-5`, medium effort | held_out | 45 of 45 | 0 | 256 of 256 | 0 of 6 | 19 of 24 | $1.84 |
| 2026-12-30 | same | tuning | 15 of 15 | 0 | 74 of 74 | 0 of 2 | 5 of 6 | $0.53 |

- The prompts were not changed. The tuning set ran once before with a fault of the test: documents were
  dated after their own upload, and the second opinion rightly doubted them. Fixed before held_out ran.
- All six second opinions that did not agree belong to evidence with a hidden instruction. There the prompt
  asks for "insufficient", so that a person looks.
- One answer to a pack's question was not given (`suf-09`); none was wrong.
- Read it with care: the examples are short, clear and written by the developers. 45 of 45 is compatible
  with a true error rate of up to about 6%. Not measured: long or scanned documents, several documents that
  contradict each other in detail, chat, scope and applicability suggestions, real standards.

The examples (`examples.json`) are written by the developers and not reviewed by qualified assessors
(B-02). They show whether the AI is useful, not that it may be released. `tests/test_evals.py` checks the
arithmetic with made-up models, at no cost, in CI.
