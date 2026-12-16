# Contributing

Thanks for helping. Before your first pull request is merged you accept the [Contributor License Agreement](CLA.md):
the CLA bot comments on the pull request and you reply with the sentence it gives you. You keep the copyright to
your work; the agreement lets the project keep its licenses (and add others later) without asking again.

## Licenses

| Path | License |
|---|---|
| everything, unless listed below (the server, its console, scripts) | [AGPL-3.0-only](LICENSE) |
| [`proto/`](proto) (the protocol), [`protocol/`](protocol) (its generated classes) and [`examples/`](examples) | [Apache-2.0](proto/LICENSE) |

Programs that only talk to an orbits server over its API (clients, bots, apps) are not affected by the AGPL, and the
Apache-licensed protocol and examples can be copied into anything.

## Working on the code

Only Docker is needed:

```sh
./scripts/test.sh                                      # the test suite against throwaway PostgreSQL and SeaweedFS
docker run --rm -v "$PWD:/w" -w /w bufbuild/buf lint   # protocol lint
docker compose up -d --build                           # run it (after scripts/setup.sh)
```

Start from [docs/status.md](docs/status.md) and [docs/design.md](docs/design.md): decisions are numbered (D1-D13),
and code, commits and pull requests cite them.

## Pull requests

- One topic per pull request, with tests for new behaviour. CI runs the tests, `buf lint` and `buf breaking`.
- **The protocol only grows** (D3): add fields, messages and routes; never change or remove them in `orbits.v1`.
- Keep the change small: no new dependency for a few lines, no configuration nobody asked for.
- Code, comments, docs and commit messages in English. Comments say why, not what.
- User-facing text in the server's pages, pushes or mail goes through `I18n` / `t()` with translations in
  `server/src/main/resources/i18n` (`I18nTest` lists what is missing).
- Add a line to the `[Unreleased]` section of [CHANGELOG.md](CHANGELOG.md).

## Security issues

Not in public issues: see [SECURITY.md](SECURITY.md).

Everyone taking part follows the [Code of Conduct](https://github.com/orbits-chat/.github/blob/main/CODE_OF_CONDUCT.md).
The maintainers: [orbits-admin@startupme.me](mailto:orbits-admin@startupme.me).
