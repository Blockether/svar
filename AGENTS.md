# Svar guidance
Svar owns structured LLM output and routing only.

## Invariants
- Blockether One must stay live.

## Decide
- Scope -> no databases, agents, ingestion, benchmarks, guards, CoD or CoVe.
- Tests -> Lazytest only; never `lazytest/skip=true`.
- Logging -> `taoensso.trove` v1.1.0, not Telemere.

## Commands
- Iterate -> focused checks.
- Finish -> `./verify.sh`.
