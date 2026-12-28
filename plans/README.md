# Plans

Active multi-step engineering plans live under `plans/` as domain-first Markdown graphs.
When the `plans` CLI is available on `PATH`, run `plans status` for rollups and `plans ready` for unblocked work waves.

## Active plans

| Plan | Kind | Essence |
| --- | --- | --- |
| [01 Host capability reconciler](01%20Host%20capability%20reconciler/_0-overview.md) | Greenfield feature / app | Build the declarative host-capability reconciler CLI, NixOS and `nix-darwin` modules, opt-in 5-second container chaos smoke test, and `citena`-backed option catalog. |

## Boundaries & cross-plan order

- **01 Host capability reconciler:** Owns the root flake layout, NixOS and `nix-darwin` host modules, `citena`-anchored backend catalog, and pure-core `observe → resolve → plan → verify` CLI.
- **Future downstream integrations:** Downstream repositories own their own multi-node application test topologies and import `nix-nspawnery` outputs rather than placing app-specific topologies in this repository.
