---
state: implemented
touches:
  - flake.nix
  - flake.lock
  - dev/flake.nix
  - dev/flake.lock
  - dev/flake-module.nix
  - nix/toolchain.nix
  - tools/markdown-sentence-per-line-check.clj
  - tools/check-sentence-per-line-canary
  - test/fixtures/markdown/gfm-alert-canary.md
  - .envrc
  - .gitignore
  - .rumdl.toml
---

# Flake scaffold and dev partition

## Observed state

The repository has no `flake.nix`, `dev/` partition, devshell, `.gitignore`, or `treefmt-nix` configuration, and `.envrc` only sources `.envrc.local`.

## Desired state

- **Root consumer flake (`flake.nix`):** uses `flake-parts.lib.mkFlake` with `nix-systems/default`, `partitions.dev`, deduplicated `nixpkgs` (`nixos-unstable`), `flake-parts.inputs.nixpkgs-lib.follows = "nixpkgs"`, `clj-nix` (with `inputs.devshell.follows = ""`), and `citena` (`github:nhooey/citena` following `nixpkgs`), with inputs ordered `nixpkgs`, `flake-parts`, `systems`, then alphabetical.
- **Isolated `dev/` partition:** `dev/flake.nix` prefixes partition inputs (`dev-nixpkgs`, `dev-flake-parts`, `dev-systems`) so `inputs // extraInputs` never shadows root inputs, and wires `clojure-repl-nix`, `devshell`, `document-skills`, and `treefmt-nix`.
- **Formatter and lint surface:** `dev/flake-module.nix` configures `treefmt-nix` with `nixfmt`, `cljfmt`, `yamlfmt`, `ruff-format`/`ruff-check`, `rumdl-check` (backed by `.rumdl.toml`), and `document-skills` `markdown-sentence-per-line`.
- **Fast devshell and clean workspace:** `nix/toolchain.nix` pins shared `pinnedJdk` (`pkgs.jdk25`) and `pinnedClojure`, `devShells.default` stays free of the repository's own compiled package with sorted categorized commands (`build`, `dev`, `verify`), `.envrc` loads `use flake` alongside `.envrc.local`, and `.gitignore` excludes `result`, `result-*`, and `nix-jdk`.

### Check

- `nix flake metadata` and `nix flake check` evaluate cleanly with zero deprecation warnings under `--option abort-on-warn true`.
- `nix fmt -- --fail-on-change` passes across Nix, YAML, and Markdown files.
- `nix-store --query --requisites "$(nix eval --raw .#devShells.<system>.default.drvPath)"` lists no derivation for `nix-nspawnery`.

## Transition

1. Pin `pinnedJdk` and `pinnedClojure` in `nix/toolchain.nix` and write `flake.nix` with `clj-nix.inputs.devshell.follows = ""` so downstream consumers do not inherit an extra `devshell` input.
2. Create `dev/flake.nix` (with `dev-*` prefixed shared inputs) and `dev/flake-module.nix` configuring `devshell`, `clojure-repl-nix`, and `treefmt-nix` (including `document-skills` `markdown-sentence-per-line` — verifying whether upstream still flags GFM `> [!WARNING]` lines and pairing a thin wrapper plus 3-state retirement canary if needed — and `ruff` for standalone Python test scripts).
3. Add `.rumdl.toml`, update `.gitignore` (`result`, `result-*`, `nix-jdk`) and `.envrc` (`use flake` before `source_env_if_exists .envrc.local`), stage all files, and verify `nix flake check` and `nix fmt -- --fail-on-change`.
