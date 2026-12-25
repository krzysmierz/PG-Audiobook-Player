# Skill selection

L0 requires an explicit request. L1 is discretionary. Apply L2 when its condition holds and L3 on every matching action. These levels guide selection. Runtime discovery and permissions still apply.

| Project skill | Level | Trigger and outcome |
| --- | --- | --- |
| `dev-full-stop` | L0 | Prepare a PR for manual merge on explicit request. Report readiness and stop before merge. |
| `dev-catch-up` | L1 | Refresh stale context. Read only by default and explain DROP or CONTINUE. |
| `dev-takeover` | L2 | Take over existing work. Verify the handoff and preserve authorship. |
| `dev-modernize` | L2 | Resume an old branch with history. Assess MODERNIZE, REWORK or CLOSE before changing it. |
| `dev-review-loop` | L2 | Review high-risk changes independently under the [review rules](AGENTS-ROUTING.md). |
| `dev-file-pr` | L2 | Create or update a requested PR. Verify scope, base, head and link. |
| `dev-babysit-pr` | L2 | Monitor a PR or reach requested readiness. Report checks for the current head. |
| `dev-leaving-pr-comments` | L3 | Check evidence and privacy for every authorized PR comment and verify publication. |

## Complementary skills

Use available global skills for domain terminology (`domain-modeling`), focused research (`research`), feasibility experiments (`prototype`), design (`codebase-design`), test-driven work (`tdd`) and bug diagnosis (`diagnosing-bugs`). A prototype alone cannot establish device support.

Reserve `code-review` and architecture audits for explicit requests. Respect manual invocation settings for interviews, specs, tickets and handoffs. If a skill is missing, follow the applicable project procedure and report the gap.
