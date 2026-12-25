# Project routing

Use the [project profile](../PROFIL.md) for scope and evidence, and [skill levels](SKILL-LEVELS.md) to choose a procedure. Load only the relevant [installed skill](../../.agents/skills/). Follow the user's request, project instructions, global guidelines and runtime permissions.

- The primary agent owns ordinary work end to end, including fixes, testing, final device checks, PRs and watchers. Delegate only when permitted and useful. Give each delegate a fresh context and a self-contained brief. No model or named role is required.
- For high-risk changes, use one independent read-only reviewer for Standards and Spec. Use the README backlog and gates for Spec. Allow one review and at most one follow-up on unresolved findings or changed behavior. Fix minor issues directly. If independent review is unavailable, state the gap.
- Use one review process per change. An explicitly requested `code-review` replaces `dev-review-loop` for that scope.
- Skills grant no permissions. Require explicit authorization for push, force-push, rebasing published branches, PR changes, comments, CI reruns and merge. Check the actual remote before forge operations. Follow the host's linking and watcher rules. Never poll for PR status.

## Maintenance

The active copies in `.agents/skills/` are project adaptations of the eight Polish AI_agents dev-harness procedures. Compare local edits before updating. Their source is [tstack at b4260d8](https://github.com/t3dotgg/tstack/tree/b4260d887cf22bd26617cdf86847138577d46414) under the [MIT license](../LICENSE). The review criteria also draw on [Matt Pocock's skills](https://github.com/mattpocock/skills/tree/61703f8f71d668e40369940cc95e0d758d02e67b).
