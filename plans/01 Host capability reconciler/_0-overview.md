---
state: implemented
needs:
  - flake-and-nix-modules-goal
  - evidence-catalog-and-citena-integration-goal
  - host-reconciler-cli-goal
---

# Host capability reconciler

Provide a declarative host-capability reconciler, reusable NixOS and `nix-darwin` modules, and a `citena`-anchored backend catalog so any Linux or macOS developer host can reproducibly run sandboxed `systemd-nspawn` NixOS container integration tests.
Rather than imperatively mutating `/etc/nix/nix.conf` or installing VMs silently, `nix-nspawnery` observes the host, resolves user backend preferences when multiple valid paths exist, emits exact declarative configuration diffs, and proves readiness with an opt-in 5-second container chaos smoke test.

| Before | After |
| --- | --- |
| Repository contains only minimal scaffold files (`README.md`, `AGENTS.md`, `.agents/skills.yaml`) | Flake exports `packages.<system>.default`, `nixosModules.default`, `darwinModules.default`, and opt-in `legacyPackages.<linux-system>.tests.nspawn-chaos-smoke` |
| Enabling `runNixOSTest` `containers.<name>` across Linux and macOS requires ad-hoc trial-and-error | `nix-nspawnery` implements `observe → resolve → plan → verify` plus `config show` with terminal tree and `--json` output across NixOS, non-NixOS Linux, `nix-darwin`, and vanilla macOS |
| Backend caveats, rejected runtimes, and empirical timings live in ephemeral notes | Single `citena`-anchored catalog drives both CLI option trees and composed `README.md` matrices with offline schema bundling and full 4-state drift verification |

**Scope:** Greenfield feature / app · Targets `nhooey/nix-nspawnery` (Nix flake, NixOS and `nix-darwin` modules, `citena` catalog, CLI) · Hard constraints: zero silent host mutation, stock Linux `nix flake check` stays green without `uid-range`/`devnet`, and zero private paths or hostnames in public artifacts.

## Desired state

- **Declarative flake exports:** `flake.nix` exports four public surfaces while keeping `checks.<linux-system>` free of `uid-range`/`devnet`-gated builds:
  - `packages.<system>.default` (`nix-nspawnery` CLI).
  - `nixosModules.default` (`nixosModules.nspawn-host`).
  - `darwinModules.default` (`darwinModules.nspawn-remote-builder`).
  - Opt-in `legacyPackages.<linux-system>.tests.nspawn-chaos-smoke`.
- **Single-source `citena` catalog:** `catalog/` stores every host-scoped backend option, caveat, empirical observation ledger entry, anchored upstream snapshot, host-level `systemd-nspawn` recipe, and `included`/`rejected` disposition, validates offline against `citena`'s Draft 2020-12 JSON Schemas plus a `citena schema bundle`-built backend schema under `--public-only --strict`, and composes `README.md` deterministically.
- **Pure-core CLI contract:** `nix-nspawnery` evaluates four host-agnostic capability predicates via pure core logic and thin read-only probes without mutating host state:
  - **Linux container kernel:** `systemd-nspawn`, cgroups v2, `bridge`, `veth`, `nftables` (`inet` and `bridge` hooks), and `tc netem` (`sch_netem`).
  - **Nix daemon sandbox features:** `experimental-features`, `auto-allocate-uids = true`, `use-cgroups = true`, `extra-system-features = [ "uid-range" "devnet" ]`, and `extra-sandbox-paths = [ "/dev/net" ]`.
  - **Non-interactive build path:** local Nix daemon on Linux, or `/etc/nix/machines` plus passwordless `BatchMode=yes` SSH verified via `nix store info --store <uri> --json` on macOS.
  - **Proof of life:** opt-in 5-second `pkgs.testers.runNixOSTest` (`containers.<name>`) chaos smoke test passes.
- **Opt-in chaos smoke test:** `legacyPackages.<linux-system>.tests.nspawn-chaos-smoke` runs standalone `tests/nspawn/chaos_smoke.py` inside `pkgs.testers.runNixOSTest` (`containers.<name>`) proving baseline connectivity, `ip link down/up`, dual-stack `nft bridge` drop (`ether type { ip, ip6 }`), and `tc qdisc ... netem delay 100ms loss 20%`.

### Check

- `nix flake check` passes cleanly on both macOS (`aarch64-darwin`) and stock Linux hosts without `uid-range`/`devnet`, covering module evaluations, `citena` schema and `--public-only --strict` verification, `README.md` composition parity, unit/property tests, CLI conformance checks, and formatters.
- On a capable Linux host or macOS with a configured Linux remote builder, `nix build .#legacyPackages.<linux-system>.tests.nspawn-chaos-smoke` passes in under 15 seconds (baseline ~5s on Apple Silicon OrbStack `aarch64-linux`).
- Running `nix-nspawnery observe --json`, `nix-nspawnery resolve --json`, `nix-nspawnery plan --backend orbstack-nixos --json`, and `nix-nspawnery config show --defaults` produces canonical schema-valid output matching `catalog/` with zero writes to `/etc` or `$XDG_CONFIG_HOME`.

## Scope boundaries

### Non-Goals

- **Imperative host mutation or VM provisioning:** `nix-nspawnery` never edits `/etc/nix/nix.conf`, `/etc/nix/machines`, or installs VM runtimes; it emits exact declarative diffs and module snippets for users or coding agents to apply.
- **QEMU `nodes.<name>` or nested `/dev/kvm` orchestration:** This plan targets `systemd-nspawn` `containers.<name>` and optional host-level `systemd-nspawn` workflows that operate without `/dev/kvm`.
- **Application-specific federation topologies:** Downstream repositories own their own multi-node application test topologies and consume `nix-nspawnery` outputs.

### Rabbit Holes

> [!WARNING]
> Do not place `nspawn-chaos-smoke` inside default `checks.<linux-system>`, or stock Linux machines and CI runners without `uid-range`/`devnet` will fail `nix flake check`.
> Do not write IPv4-only `nft bridge` drop rules or container names exceeding 10 characters in `chaos_smoke.py`; `runNixOSTest` populates both IPv4 and IPv6 in `/etc/hosts`, and `run-nspawn` hashes host veth names longer than 15 characters (`IFNAMSIZ`).
> Do not probe `/etc/nix/machines` with `nix store info` against a stopped OrbStack VM; check `orbctl list --format json` first so `observe` stays strictly non-waking.
> Do not use `local_file` witnesses or `--graph-only` to bypass `citena` offline drift verification; vendor public upstream snapshots under `catalog/snapshots/` with `web_doc`/`git_blob` witnesses and mount them via `--source`.
> Do not type private SSH key paths as Nix `types.path` or write literal `~/` in `/etc/ssh/ssh_config.d/`; `nix-daemon` runs as `root` and private keys must never enter `/nix/store`.

## Architecture and domains

### End-to-end caller journey

```bash
# 1. Inspect host OS, config manager, Nix daemon, VM runtimes, and 4 capabilities (read-only)
nix-nspawnery observe --json

# 2. Resolve path: exits 0 if ready or single-path, or exits 3 with option tree + Citena keys
nix-nspawnery resolve

# 3. Emit exact declarative Nix module or config diff for a chosen backend (no host writes)
nix-nspawnery plan --backend orbstack-nixos

# 4. Prove readiness with the built-in 5-second container chaos smoke test
nix-nspawnery verify

# 5. Inspect shipped defaults or effective merged user configuration with provenance
nix-nspawnery config show --defaults
```

| Command and outcome | Exit code | Output contract |
| --- | --- | --- |
| `observe` (valid snapshot, ready or unready) | `0` | Host snapshot + 4 capability verdicts (`tree` or canonical `--json`) |
| `resolve` (`ready` or unique backend `plan`) | `0` | Readiness summary or declarative plan for the single applicable backend |
| `resolve` or `plan` (`needs-preference`) | `3` | Full host-scoped option tree with caveats, rejected backends, empirical timings, and `citena` keys |
| `verify` (prerequisites or smoke test failed) | `1` | Failing predicate or `nix build` diagnostic envelope |
| Any command (usage, schema, config, or unknown/rejected backend) | `2` | Structured error envelope with path and closest-key hint |

```mermaid
flowchart LR
  Catalog["catalog/ + schemas/"] --> Verify["citena verify (--public-only --strict)"]
  Catalog --> Docs["Composed README.md"]
  Catalog --> Core["Pure core (reconcile + IR)"]
  Probes["Thin read-only probes (observe)"] --> Core
  Config["Shipped defaults + XDG config"] --> Core
  Core --> Render["Humble renderers (tree / --json)"]
  Render --> CLI["nix-nspawnery CLI"]
  CLI -->|"verify"| Smoke["legacyPackages.tests.nspawn-chaos-smoke"]
  Modules["nixosModules + darwinModules"] -->|"apply declaratively"| Probes
```

| Domain | Owns | Overview |
| --- | --- | --- |
| [01 Flake and Nix modules](01%20Flake%20and%20Nix%20modules/_0-overview.md) | `flake.nix`, `dev/` partition, `nixosModules.nspawn-host`, `darwinModules.nspawn-remote-builder`, opt-in `nspawn-chaos-smoke` | [Overview](01%20Flake%20and%20Nix%20modules/_0-overview.md) |
| [02 Evidence catalog and Citena integration](02%20Evidence%20catalog%20and%20Citena%20integration/_0-overview.md) | `catalog/` manifests, `schemas/backends.schema.json`, empirical observation ledger, offline drift checks, composed `README.md` | [Overview](02%20Evidence%20catalog%20and%20Citena%20integration/_0-overview.md) |
| [03 Host reconciler CLI](03%20Host%20reconciler%20CLI/_0-overview.md) | Pure 4-capability core and IR, shipped defaults, non-waking probes, `observe → resolve → plan → verify` + `config show` CLI, packaging and checks | [Overview](03%20Host%20reconciler%20CLI/_0-overview.md) |

- **Settled ADRs and reuse-ladder verification:** [`_1-decisions.md`](_1-decisions.md)
