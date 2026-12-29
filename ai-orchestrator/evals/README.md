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

The examples (`examples.json`) are written by the developers and not reviewed by qualified assessors
(B-02). They show whether the AI is useful, not that it may be released. `tests/test_evals.py` checks the
arithmetic with made-up models, at no cost, in CI.
