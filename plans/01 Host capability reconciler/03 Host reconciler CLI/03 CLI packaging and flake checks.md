---
state: implemented
needs:
  - thin-effectful-host-probes-and-verify-runner
  - offline-schema-validation-and-doc-composition
touches:
  - flake.nix
  - dev/flake-module.nix
  - resources/nix-nspawnery/VERSION
  - resources/META-INF/native-image/io.github.nhooey/nix-nspawnery/resource-config.json
  - tools/check-clj-kondo
  - tools/check-tests
  - tools/check-conformance-cli
  - tools/stage-leyden-jar
  - tools/build-leyden
  - tools/leyden-wrapper.sh.in
  - tools/update-deps
---

# CLI packaging and flake checks

## Observed state

The flake does not yet build `packages.<system>.default` (`nix-nspawnery`) or run Clojure tests, linting, and CLI conformance checks inside `nix flake check`.

## Desired state

- **Packaged CLI outputs (`flake.nix`):** builds `nix-nspawnery-jvm` via `clj-nix.lib.mkCljApp` over a `lib.fileset.toSource` slice (`deps.edn`, `deps-lock.json`, `catalog/`, `resources/`, `src/`) reading version metadata from `resources/nix-nspawnery/VERSION`, and exports `packages.<system>.nix-nspawnery` and `packages.<system>.default` (plus optional `nix-nspawnery-leyden` and `nix-nspawnery-graal` variants when approved).
- **Standalone check scripts (`tools/` + `dev/flake-module.nix`):** wires `tools/check-clj-kondo`, `tools/check-tests` (Kaocha unit and property tests), and `tools/check-conformance-cli` (verifying `--help`, `observe`, `resolve`, `plan`, `config show --defaults`, exit codes `0`/`1`/`2`/`3`, and Leyden `-XX:AOTMode=on` when enabled against packaged binaries) into `checks.<system>` without writing wall-clock timings into `$out`, plus `tools/update-deps` in the devshell.
- **Instant devshell closure:** `devShells.default` remains free of the compiled `nix-nspawnery` package derivation.

### Check

- `nix build .#default` succeeds and `./result/bin/nix-nspawnery --help` lists `observe`, `resolve`, `plan`, `verify`, and `config`.
- `nix flake check` passes all Clojure, schema, module, `citena-catalog`, conformance, and formatter checks on both macOS and stock Linux without building `nspawn-chaos-smoke`.
- `nix-store --query --requisites "$(nix eval --raw .#devShells.<system>.default.drvPath)"` excludes `nix-nspawnery`.

## Transition

1. Add `resources/nix-nspawnery/VERSION` and `clj-nix.lib.mkCljApp` packaging in `flake.nix` using `lib.fileset.toSource` over `deps.edn`, `deps-lock.json`, `catalog/`, `resources/`, and `src/`.
2. Add standalone executable scripts `tools/check-clj-kondo`, `tools/check-tests`, `tools/check-conformance-cli`, and `tools/update-deps` (zero inline multi-line scripts in `.nix`) and wire them into `dev/flake-module.nix`.
3. Run `nix flake check` and verify `devShells.default` closure excludes the compiled `nix-nspawnery` derivation.
