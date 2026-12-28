---
state: implemented
needs:
  - pure-core-model-and-shipped-defaults
  - thin-effectful-host-probes-and-verify-runner
  - cli-packaging-and-flake-checks
---

# Host reconciler CLI

Owns the pure-core `nix-nspawnery` CLI (`observe → resolve → plan → verify` plus `config show`), shipped defaults, thin read-only host probes, structured output IR and humble renderers, and `clj-nix` packaging.

## Desired state

- **Pure functional core (`defaults`, `catalog`, `reconcile`, `ir`, `render`):** evaluates the four host-agnostic capability predicates, merges sparse XDG/env/flag overrides over one complete shipped `defaults.yaml` with per-key provenance, resolves backend choices (`ready`, single-path `plan`, or `needs-preference` exit `3`) across all four host archetypes (NixOS, non-NixOS Linux, macOS + `nix-darwin`, vanilla macOS + Determinate/upstream Nix), produces a typed presentation IR, and projects canonical `--json` (`citena.hash/canonical-json`) and terminal trees through decision-free humble renderers.
- **Thin effectful shell (`shell.probe`, `shell.verify`, `cli`):** reuses `citena.shell.proc` for strictly read-only, non-waking host observation, emits declarative Nix/config diffs without mutating `/etc` or host state, runs `verify` against `legacyPackages.<linux-system>.tests.nspawn-chaos-smoke`, and exposes `config show [--defaults]`.
- **Packaged CLI and checks:** `packages.<system>.default` builds via `clj-nix` and passes linting, unit/property tests, and CLI conformance checks in `nix flake check`.

### Check

- Unit and property tests assert semantic invariants directly against the pure core IR across every OS, config manager, preference state, and capability combination with zero host I/O, while narrow renderer tests verify tree framing and canonical JSON serialization.
- CLI conformance tests verify exit codes (`0`, `1`, `2`, `3`), `--json` schema validity, `config show [--defaults]` provenance output, and zero host filesystem writes.

## Scope boundaries

### Non-Goals

- Applying changes to `/etc/nix/nix.conf`, `/etc/nix/machines`, or installing third-party VM apps (strictly read-only observation plus declarative plan emission).
- Defining NixOS or `nix-darwin` modules (owned by `flake-and-nix-modules-goal`).

## Leaf split

- `01 Pure core model and shipped defaults.md`: `deps.edn`, `deps-lock.json`, `resources/nix-nspawnery/defaults.yaml`, pure capability evaluation, resolution, presentation IR, and humble renderers with unit and property tests.
- `02 Thin effectful host probes and verify runner.md`: non-waking `observe` probes via `citena.shell.proc`, `resolve`/`plan`/`config show` wiring, `verify` smoke-test runner, and `babashka.cli` dispatch.
- `03 CLI packaging and flake checks.md`: `clj-nix` package exports (`default`, optional Leyden/Graal variants), `clj-kondo` linting, and CLI conformance checks in `nix flake check`.
