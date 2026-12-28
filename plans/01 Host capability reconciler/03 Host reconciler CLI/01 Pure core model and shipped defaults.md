---
state: implemented
needs:
  - backend-catalog-and-citena-manifests
touches:
  - deps.edn
  - deps-lock.json
  - tests.edn
  - .cljfmt.edn
  - .clj-kondo/config.edn
  - .clj-kondo/hooks/citena/result.clj
  - resources/nix-nspawnery/defaults.yaml
  - resources/nix-nspawnery/templates/
  - src/nix_nspawnery/defaults.clj
  - src/nix_nspawnery/catalog.clj
  - src/nix_nspawnery/reconcile.clj
  - src/nix_nspawnery/ir.clj
  - src/nix_nspawnery/render.clj
  - test/nix_nspawnery/reconcile_test.clj
---

# Pure core model and shipped defaults

## Observed state

No Clojure source tree, `deps.edn`, shipped `defaults.yaml`, or pure host-capability reconciliation model exists yet.

## Desired state

- **Dependency pinning (`deps.edn` + `deps-lock.json`):** pins `io.github.nhooey/citena` by 40-character Git SHA alongside `clj-nix` lockfile `deps-lock.json`, `:test` (Kaocha + `test.check`) and `:dev` (nREPL/rebel) aliases, and a `:local-citena` override alias for multi-repo REPL work.
- **Complete shipped defaults and layered config (`resources/nix-nspawnery/defaults.yaml` + `nix_nspawnery.defaults`):**
  - Stores every application setting with comments in `resources/nix-nspawnery/defaults.yaml` (zero defaults hardcoded in Clojure).
  - Parses YAML 1.2 via `citena.yaml/parse-string` and merges sparse layers (`defaults → user ($XDG_CONFIG_HOME/nix-nspawnery/config.yaml) → environment (NIX_NSPAWNERY_*) → flags`) using `medley.core/deep-merge` (recursively merging maps and replacing vectors whole) with per-key provenance tracking for `config show [--defaults]`.
  - Validates merged config against a closed Malli schema (`malli.core/{schema,decode,explain}` + `malli.error/with-error-messages`) that rejects unknown keys with closest-key suggestions (note: does not call `citena.defaults/resolve-config`, which is closed to `citena`'s own schema).
- **Catalog loader (`nix_nspawnery.catalog`):** loads `catalog/` manifests and `catalog/backends.yaml` via `citena.api/load-project`, `citena.yaml/parse-string`, and `citena.privacy/redact-provenance` with zero hardcoded backend tables in source code.
- **Pure reconciler (`nix_nspawnery.reconcile`):** evaluates the four host-agnostic capability predicates, resolves `ready`, single-path `plan`, or `needs-preference` (exit `3`) purely from observed host snapshots, and emits declarative plans covering all four host archetypes:
  - **NixOS (Linux):** `nixosModules.default` (`nix-nspawnery.host`) import snippet plus exact `nix.settings` fallback and optional host-bridge / host `systemd-nspawn` notes.
  - **Non-NixOS Linux:** exact `/etc/nix/nix.conf` additions, `systemctl restart nix-daemon`, and cgroups v2 / kernel module checks (`sch_netem`, `nf_tables`).
  - **macOS + `nix-darwin`:** `darwinModules.default` (`nix-nspawnery.remoteBuilder`) or `nix.linux-builder` override snippet (adding `nixos-test`, `uid-range`, and `devnet` to `supportedFeatures` and `use-cgroups = true` in `config`) tailored to the chosen backend.
  - **Vanilla macOS + Determinate or upstream Nix:** exact `/etc/nix/machines` entry, `/etc/nix/nix.custom.conf` (Determinate Nix) or `/etc/nix/nix.conf` (upstream Nix) additions, and `/etc/ssh/ssh_config.d/100-<name>.conf` snippet.
- **Separated presentation IR and humble renderer (`nix_nspawnery.ir` + `nix_nspawnery.render`):** `ir` builds typed, deterministic view models (ordering, filtering, caveats, rejected backends, provenance annotations, and `citena` keys) as plain data, and `render` projects them into canonical RFC 8785 `--json` (`citena.hash/canonical-json`) or readable terminal trees without domain branching.

### Check

- Kaocha unit and `test.check` property tests in `test/nix_nspawnery/reconcile_test.clj` assert semantic invariants directly on pure `reconcile` and `ir` data across all four host archetypes, capability states, and preference layers with zero host I/O.
- Config tests verify `defaults.yaml` parses and matches the Malli schema 1:1, empty user config yields exact defaults, sparse overrides merge maps recursively and replace vectors whole, unknown keys fail with closest-key suggestions, and narrow renderer tests cover terminal tree framing and canonical JSON serialization.

## Transition

1. Create `deps.edn` (pinning `io.github.nhooey/citena` by Git SHA), `tests.edn`, `.cljfmt.edn`, and `.clj-kondo/config.edn`, then generate `deps-lock.json` via `deps-lock`.
2. Author commented `resources/nix-nspawnery/defaults.yaml` and `src/nix_nspawnery/defaults.clj` using `citena.yaml`, `medley.core/deep-merge`, and closed Malli validation with per-key provenance tracking.
3. Implement `catalog.clj`, `reconcile.clj`, `ir.clj`, and humble `render.clj` returning `citena.result` envelopes, and write IR-level unit, property, and defaults-parity tests in `test/nix_nspawnery/reconcile_test.clj`.
