# Svar guidance
Svar owns structured LLM output and routing only.

## Invariants
- Blockether One must stay live.

## Decide
- Scope -> no databases, agents, ingestion, benchmarks, guards, CoD or CoVe.
- Tests -> Lazytest only.
- Logging -> keep the `taoensso.trove` v1.1.0 pin.

## Commands
- Iterate -> focused checks.
- Finish -> `./verify.sh`.
