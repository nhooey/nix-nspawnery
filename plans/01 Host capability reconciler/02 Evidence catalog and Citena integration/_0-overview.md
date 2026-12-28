---
state: implemented
needs:
  - backend-catalog-and-citena-manifests
  - offline-schema-validation-and-doc-composition
---

# Evidence catalog and Citena integration

Owns the single `citena`-backed backend option catalog, empirical observation ledger, vendored public upstream snapshots, offline Draft 2020-12 JSON Schema bundling and verification, and deterministic `README.md` matrix composition.

## Desired state

- `catalog/` holds all Linux and macOS backend definitions, caveats, `included`/`rejected` dispositions, anchored public upstream snapshots, host-level `systemd-nspawn` caveats, and sanitized empirical observation records with zero private paths or hostnames.
- `nix flake check` validates `schemas/backends.schema.json` via `citena schema bundle --check`, validates every manifest offline against `citena`'s `packages.<system>.schemas` and `schemas/backends.schema.json`, and runs full offline `citena verify --project catalog --public-only --strict --source ...` against vendored `catalog/snapshots/` (zero `--graph-only` bypass and zero `local_file` witnesses).
- `README.md`'s backend option matrix, rejected-backend rationale, host `systemd-nspawn` notes, and citations are composed deterministically from `catalog/` so documentation and CLI output share one source of truth.

### Check

- `nix flake check` passes `citena-catalog` schema, privacy (`--public-only --strict`), drift, and `README.md` parity checks offline.
- Editing a backend caveat in `catalog/backends.yaml` causes the `README.md` freshness check to fail with a clear diff until recomposed.

## Scope boundaries

### Non-Goals

- Runtime host probing or interactive CLI rendering (owned by `host-reconciler-cli-goal`).
- Network-dependent live scraping inside `nix flake check` (all check inputs are vendored public snapshots or sanitized empirical witnesses).

## Leaf split

- `01 Backend catalog and Citena manifests.md`: author `catalog/` Citena manifests, `schemas/backends.template.yaml`, vendored public upstream snapshots, empirical observation ledger, and host-scoped backend records.
- `02 Offline schema validation and doc composition.md`: bundle `schemas/backends.schema.json`, wire offline schema + `--public-only --strict` drift verification, and compose `README.md` deterministically in `nix flake check`.
