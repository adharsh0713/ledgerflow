# LedgerFlow — CI/CD on GitHub Actions

Nothing here deploys by itself: CI runs on push and pull requests,
and CD is a manual workflow a human starts deliberately. Deployment
stays an explicit action, never a side effect of merging.

## What runs

### CI — `.github/workflows/ci.yml` (push + pull request)

Three independent jobs, least-privilege `contents: read`, actions
pinned to commit SHAs:

| Job | What it proves |
|---|---|
| `test` | Full `mvn -B test` on JDK 17 (Temurin, Maven cache): 344 unit tests plus 50 Testcontainers integration tests across 8 classes (394 total). GitHub-hosted ubuntu runners provide Docker, so this is where the integration tests run against real PostgreSQL; the development environment has no Docker, so locally they only compile. A failure fails the workflow; integration tests are never silently skipped. Surefire and JaCoCo reports upload as artifacts either way. |
| `docker` | `docker build` of the deployment image. Build only, nothing pushed to a registry. |
| `secret-scan` | gitleaks 8.24.2 (pinned, SHA-256 verified before running) over the worktree **and full git history** via `scripts/secret-scan.sh --history`. Accepted findings live in `.gitleaksignore` with reasons and a review date. |

Superseded pull-request runs are cancelled; push runs are not.

### CD — `.github/workflows/deploy.yml` (manual only)

`workflow_dispatch` only: **no deploy on push, ever**. Two gates:
a human starts the workflow and must type `DEPLOY` in the confirm
input, and the deploy job runs in the `production` GitHub
environment, which only allows the `master` branch. The `verify`
job re-runs the full test suite on the exact commit being deployed
before the deploy job starts, so a deploy cannot ship untested
code.

The deploy step runs `scripts/deploy-antideploy.sh`, which tars the
project tree (excluding `.git`, `target`, `node_modules`, `.env`),
POSTs it as multipart `archive` to the Antideploy deploy API with
the application ID from `.antideploy.json` and
`Authorization: Bearer $ANTIDEPLOY_PROJECT_KEY`, polls the
deployment until it succeeds or fails (15 minute timeout), then
health-checks the deployed app with cold-start retries. Dry-run it
any time with `DRY_RUN=1 bash scripts/deploy-antideploy.sh`: it
builds the tarball, prints the request shape, sends nothing and
needs no key.

Required secret: `ANTIDEPLOY_PROJECT_KEY`, set in the repository
settings by the maintainer. It is never committed.

## What CI does not prove

- A green `test` job proves the suite passes on a clean runner. It
  does not prove the deployed app is healthy; that is the deploy
  workflow's health check plus manual verification.
- The `docker` job proves the image builds. It does not push or
  run it.
- The secret scan proves no known secret patterns are present
  outside the accepted findings in `.gitleaksignore`. The seeded
  demo accounts were disabled by migration V10 and the demo is a
  per-visitor sandbox tenant; the historical demo credential remains
  in git history, hence the accepted fingerprints. Until V10 is
  deployed, the live deployment still has the old demo logins.
