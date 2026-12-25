---
description: Check and fix stale documentation after a code change.
---
# Doc Staleness Check

Target: $ARGUMENTS (branch name, PR description, or "current diff").

Walk documentation in dependency order and fix what is stale in one uninterrupted pass. Do not ask
for "fix" or "skip"; report all findings and fixes together at the end.

## Step order

1. **Core module** — `hensu-core/README.md` + `docs/developer-guide-core.md`
2. **DSL** — `hensu-dsl/README.md` + `docs/dsl-reference.md`
3. **Server** — `hensu-server/README.md` + `docs/developer-guide-server.md`
4. **Serialization** — `hensu-serialization/README.md` + `docs/developer-guide-serialization.md`
5. **CLI** — `hensu-cli/README.md`
6. **Architecture** — `docs/unified-architecture.md`
7. **Cross-cutting** — `AGENTS.md`
8. **Root** — `README.md`

## Per-step procedure

1. Read the target doc(s) for the current step.
2. Compare against the change set (diff, new files, modified interfaces).
3. If stale, fix it and record the finding: line range, what was stale, why.
4. If nothing is stale, record "Not stale".
5. Move to the next step without waiting for the user.

## Rules

- Complete all steps in one turn.
- End with one report: per step, a numbered list of findings and fixes, or "Not stale".
- Leave the edits uncommitted unless the user asks for a commit.
- When fixing, prefer minimal edits that match existing prose style.
- Do not add content beyond what the change set requires.
- Follow `02-output-density.md` for chat replies.
