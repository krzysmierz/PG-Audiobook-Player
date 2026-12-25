# PG Audiobook Player project profile

Verified on 2026-12-21 against the [requirements](../README.md), [project instructions](../AGENTS.md), repository root and Git metadata. Recheck mutable facts before acting.

## Scope and evidence

- The product is a personal offline audiobook player for Android and macOS. The README defines the MVP, planned PoCs, acceptance criteria, risk tests and open decisions. Product owners, device versions and the final stack remain unconfirmed.
- The repository contains planning material and agent configuration. There is no application, coordinator, dependency manifest or CI workflow. Setup, run, test, lint, formatting, type checking and build commands are undefined. No application checks have run.
- When tooling arrives, record each command's working directory, prerequisites and source in the project instructions. Mark it as declared until a run supplies a result and evidence.
- At setup, `git status --short --branch` showed an unborn `main`, and `git remote -v` returned no remotes. Until the first commit, inspect untracked files directly and compare against supplied originals. A clean diff alone cannot establish scope.
- Forge, PR base, required checks, reviewers, bot policy, attribution and draft conventions are unknown. Verify them before publication. Preserve authorship and follow [routing and authorization](routing/AGENTS-ROUTING.md).

## Verification by risk

| Risk | Example | Evidence |
| --- | --- | --- |
| Low | Instructions or wording | Compare against the README and check affected links and IDs. |
| Medium | Import ordering or chapter boundaries | Exercise the affected area with representative local fixtures and check both clients where relevant. |
| High | Position mapping, offline conflicts or protocol changes | Add regression checks and independent review. Cover mismatched editions and deliberate backward seeks. |
| Critical | Pairing, durable data migration or playback transfer | Also test integration and failure recovery on target hardware using isolated data. Check for unauthorized access, lost progress and simultaneous playback. |

Keep a permanent test when it protects against a realistic regression. Record one-off device evidence using the [PoC report template](../README.md#nadzór-prac-i-raportowanie). Use legally owned media and isolated copies of data. Record unknowns explicitly.
