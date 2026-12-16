# Releases

## Versions

[Semantic Versioning](https://semver.org). Until 1.0, a **minor** release (0.x.0) may change configuration or
behaviour in ways that need attention; the CHANGELOG lists them under **Breaking**. A **patch** (0.x.y) only fixes.

What does not break, in any release:

- **The protocol.** `orbits.v1` only gains fields, messages and routes (D3). CI runs `buf breaking` against the base
  branch on every pull request. A breaking protocol change would be `orbits.v2`, served next to v1.
- **Upgrading.** Database migrations run on start and only move forward, so any release upgrades directly from any
  earlier one. Going back means restoring the backup taken before the upgrade
  ([operations.md](operations.md#upgrades)).

## Images

`ghcr.io/orbits-chat/orbits`, for linux/amd64 and linux/arm64:

| Tag | What |
|---|---|
| `0.1.0` | one release |
| `0.1` | the newest patch of 0.1 |
| `latest` | the newest release |
| `edge` | the newest commit on main that passed CI |
| `sha-abc1234` | one commit |

To run a release instead of building: put `ORBITS_IMAGE=ghcr.io/orbits-chat/orbits:0.1.0` in `.env`, then
`docker compose pull orbits && docker compose up -d`.

## Making a release

1. In `CHANGELOG.md`, move the unreleased entries under a version heading dated on the release day
   (for example, `## [0.1.0] - 2026-12-16`) and leave an empty `[Unreleased]` above it.
2. Commit, then tag and push: `git tag v0.1.0 && git push origin main v0.1.0`.
3. CI (`.github/workflows/ci.yml`) tests, builds and pushes the images, and creates the GitHub release with that
   CHANGELOG section as its notes. It fails if the section is missing.
