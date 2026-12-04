# Instructions for AI coding agents

These rules apply to any AI coding agent working in this repository: Codex, Claude Code or any other.
The owner, Michael Dailous, adopted them on 2026-12-03.
They are a subset of the DET page "Source Control & Agentic Coding Session Rules", which is NSH-scoped; nothing else from that page applies here.

## Commit messages

- Use [Conventional Commits 1.0.0](https://www.conventionalcommits.org/en/v1.0.0/): `type: description`, or `type(scope): description` when a meaningful scope exists. Don't invent a scope to fill the field.
- Don't use the `security` type on your own judgement. It is for vulnerability fixes the owner has classified as material; ordinary hardening uses `fix`, `feat` and so on.
- Every non-trivial commit has a body that says what changed and why, the important details, and any compatibility, migration or testing notes. Don't pad it with a file-by-file list.
- Write the message from the staged diff, not from the plan.
- Use semantic newlines: each paragraph is one physical line, and list items get their own lines. Don't hard-wrap at 72 or 80 columns. The same goes for Markdown files.

## Trailers

Trailers form one block at the end of the message, after a single blank line, with one value per line and no blank lines inside the block.
Check the finished message with `git interpret-trailers --parse` before committing; a line that isn't parsed as a trailer doesn't count.

| Trailer | When | Value |
|---|---|---|
| `Refs:` | The commit advances an issue without finishing it. | One issue per line: `Refs: #21`, or `Refs: owner/repo#12` for another repository. |
| `Closes:` | The commit finishes an issue. | One issue per line: `Closes: #21`. GitHub closes the issue when the commit is merged into `main`. Use it only when the issue is actually done. |
| `Assisted-By:` | An AI agent wrote or materially changed the committed code or docs. | The tool or surface you are running in, plus the model only if your session can see it, for example `Assisted-By: Claude Code (Claude Opus 5.5)`. Don't guess. |

- Pull request descriptions use the same `Refs:` and `Closes:` lines. GitHub acts on them only for pull requests into `main`.
- Trailers that your tool adds on its own, such as `Co-Authored-By:`, may stay if they are true.
- Don't add `Reviewed-by:`, `Tested-by:` or similar unless that event really happened.
- `Work-Session:`, `Decision-Ref:`, `Evidence-Ref:` and `Validation-Ref:` from the DET page are not used here.

Example:

```
fix(doorbell): ignore scans older than 30 seconds

A scan is used only if Protect's start time is recent, so a reconnect can't replay an old scan into a rule.

Refs: #21
Assisted-By: Claude Code (Claude Opus 5.5)
```

## Before you push

- Work on a branch and open a pull request into `main`; `main` is protected.
- Run the same checks as CI (`.github/workflows/checks.yml`):
  - `bash .github/scripts/security-check.sh`
  - `python3 .github/scripts/manifest-check.py . hubitat-unifi-protect` (CI passes the repository name; locally, give it yourself)
  - the Groovy parse check, with the pinned Docker image named in the workflow. If you can't run it, say so; CI runs it.
- Follow [SECURITY.md](SECURITY.md). Rules S1 to S9 are checked automatically; the rest are reviewed by hand.
- Never commit the continuity record (`*Living_Continuity_Record*.md`), keys or `.env` files.
- When code changes, raise `DRIVER_VERSION` in the changed file and add an entry under `[Unreleased]` in `CHANGELOG.md`. The version in `packageManifest.json` changes only at a release.
- Testing on the hub is done by the owner. Say plainly what was and wasn't tested.
