---
state: implemented
needs:
  - backend-catalog-and-citena-manifests
  - pure-core-model-and-shipped-defaults
touches:
  - dev/flake-module.nix
  - dev/checks/citena-catalog.nix
  - schemas/backends.schema.json
  - README.md
  - tools/compose-readme
  - tools/check-citena-catalog
  - src/nix_nspawnery/compose.clj
---

# Offline schema validation and doc composition

## Observed state

`README.md` is a three-line placeholder, `schemas/backends.schema.json` has not been bundled from `schemas/backends.template.yaml`, and no automated flake check validates `catalog/` or enforces `README.md` parity.

## Desired state

- **Bundled offline backend schema (`schemas/backends.schema.json`):** generated deterministically via `citena schema bundle --input schemas/backends.template.yaml --out schemas/backends.schema.json` with zero remote `$id`/`$ref` URLs and zero `/nix/store` paths, passing `check-jsonschema --check-metaschema`.
- **Single-source README composer (`src/nix_nspawnery/compose.clj` + `tools/compose-readme`):** loads `catalog/` through `nix_nspawnery.catalog`, calls `citena.api/build` over pure core `catalog/document.yaml` with `:primary-output {:path "README.md" :transform ...}` injecting the backend option matrix, caveats, rejected-backend rationale, host-level `systemd-nspawn` notes, and citations directly from `catalog/backends.yaml`, `catalog/sources.yaml`, and `catalog/ledger.yaml` with one sentence per line.
- **Offline flake check (`dev/checks/citena-catalog.nix`):** runs inside `nix flake check` with zero network access and verifies four gates:
  - `citena schema bundle --check` parity and metaschema validity for `schemas/backends.schema.json`.
  - `check-jsonschema` validation of `catalog/sources.yaml`, `catalog/citations.yaml`, `catalog/ledger.yaml`, and `catalog/document.yaml` against `citena`'s `packages.<system>.schemas`, plus `catalog/backends.yaml` against `schemas/backends.schema.json`.
  - Full offline `citena verify --project catalog --public-only --strict --source ...` (mounting `catalog/snapshots/`, never `--graph-only`) plus custom `citena.api/verify` `:policy-checks` confirming every `source_id` and `witness_id` referenced in `catalog/backends.yaml` exists in `catalog/sources.yaml` and passes `--public-only`.
  - Byte-for-byte `diff` parity between tracked `README.md` and `tools/compose-readme` output plus `markdown-sentence-per-line` verification.

### Check

- `nix flake check` runs `citena-catalog` and passes offline on both macOS and stock Linux.
- Modifying a single caveat in `catalog/backends.yaml` without re-running `tools/compose-readme` causes `citena-catalog` to fail with a clear diff.

## Transition

1. Run `citena schema bundle --input schemas/backends.template.yaml --out schemas/backends.schema.json` and confirm `check-jsonschema --check-metaschema` and `check-jsonschema --schemafile schemas/backends.schema.json catalog/backends.yaml` pass offline.
2. Implement `src/nix_nspawnery/compose.clj` (combining `citena.api/build` `:primary-output` transformation with custom `:policy-checks` for `backends.yaml` referential integrity) and standalone `tools/compose-readme`, then generate tracked `README.md`.
3. Add `dev/checks/citena-catalog.nix` executing all four offline gates and wire it into `dev/flake-module.nix` `checks`.
