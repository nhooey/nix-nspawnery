---
state: implemented
needs:
  - flake-scaffold-and-dev-partition
touches:
  - citena/
  - schemas/backends.template.yaml
  - schemas/backends.schema.json
---

# Backend catalog and Citena manifests

## Observed state

Backend options, caveats, rejected runtimes (`docker-desktop`, `podman-machine`), upstream NixOS/`nix-darwin` claims, and empirical Linux/macOS measurements exist only in planning notes with no structured `citena` manifests or consumer schema template.

## Desired state

- **Standard `citena` manifests under `catalog/`:** conforms strictly to `citena`'s closed Malli / Draft 2020-12 contracts with zero `local_file` witnesses and zero standalone `witnesses.yaml`:
  - `catalog/citena.yaml`: sets `policy.require_public: true`, `policy.forbid_unused_witnesses: true`, and `drift.strict: true`.
  - `catalog/sources.yaml`: declares `works`, `profiles`, and `sources` with inline `witness` maps (`web_doc`/`git_blob` for vendored public upstream snapshots and `code_experiment`/`experiment` for sanitized empirical measurements, all `visibility: public`).
  - `catalog/snapshots/`: vendors public upstream documentation and code excerpts mounted via `--source` so offline 4-state drift checks run without `--graph-only`.
  - `catalog/citations.yaml`: pins upstream claims with `file_sha256` and structural container/span anchors referencing `sources.yaml`.
  - `catalog/ledger.yaml`: records time-stamped empirical verification runs (`observed_at`, `outcome: confirmed`, `artifact_hashes`, `witness_ids`, `details`) conforming to `:citena/Ledger`.
  - `catalog/document.yaml`: provides the pure core `citena` Hybrid B IR prose shell (built-in node kinds only) referencing every `sources.yaml` witness not cited in `citations.yaml` or `ledger.yaml`.
- **Consumer backend registry (`catalog/backends.yaml` + `schemas/backends.template.yaml`):** models every supported and rejected backend across NixOS, non-NixOS Linux, and macOS (`local-nixos`, `local-linux`, `orbstack-nixos`, `remote-linux-builder`, `nix-darwin-linux-builder`, `lima-nixos`, `utm-nixos`, plus rejected `docker-desktop` and `podman-machine`) with host applicability, rank, caveats, `citena` citation/witness IDs, and declarative plan template IDs, backed by a Draft 2020-12 template referencing `urn:citena:schema:defs#/$defs/...` for offline bundling via `citena schema bundle`.
- **Live-verified upstream claims and sanitized empirical baselines:**
  - **Upstream claims:** OrbStack lack of `/dev/kvm` and `CONFIG_BRIDGE_NETFILTER=y`; `nixpkgs` `nixos/lib/testing/run.nix` `requiredFeatures` matrix (`uid-range` when `containers != {}`, `nixos-test = true`, `kvm` only when `nodes != {}`, `devnet` when both `containers` and `nodes` exist); `run-nspawn` (`run_nspawn/__init__.py`) host veth hash truncation past 15 characters (`IFNAMSIZ`) and `/dev/net` sandbox warning; `nixos/modules/profiles/nix-builder.nix` guest defaults (enables `auto-allocate-uids`, `cgroups` experimental feature, `uid-range`, `devnet`, and `/dev/net` while omitting `use-cgroups = true`) versus `nix-darwin` `nix.linux-builder.supportedFeatures` (defaults to `[ "kvm" "benchmark" "big-parallel" ]`, omitting `nixos-test`, `uid-range`, and `devnet`) and `nix.distributedBuilds = true`.
  - **Empirical measurements and host `systemd-nspawn` caveats:** sanitized 5.00s sandboxed chaos smoke baseline, 12ms host `systemd-nspawn` ephemeral boot, `tc netem` latency/loss telemetry, dual-stack `ether type { ip, ip6 }` bridge drop requirement, and host `systemd-nspawn` template layout (`btrfs` `/var/tmp` reflinks, `usr/bin`, `etc/os-release`, `sbin/init -> <toplevel>/init`, `--console=pipe`, `--private-users=no`, `systemd-run -M` `PATH`, `chattr -i -R`, and `--bind=/dev/net/tun --property="DeviceAllow=/dev/net/tun rwm" --capability=CAP_NET_ADMIN`) with zero private paths, personal hostnames, or private repository names.

### Check

- `check-jsonschema --schemafile` validates `catalog/sources.yaml`, `catalog/citations.yaml`, `catalog/ledger.yaml`, and `catalog/document.yaml` against `citena`'s `packages.<system>.schemas` with zero errors.
- `citena verify --project catalog --public-only --strict --source ...` reports zero `:policy/non-public-witness`, `:policy/unused-witness`, or drift findings.

## Transition

1. Create `catalog/citena.yaml`, vendor public upstream excerpts under `catalog/snapshots/` (using `web_doc`/`git_blob` witnesses, never `local_file`), and pin citations in `catalog/sources.yaml` and `catalog/citations.yaml` via `citena pin`.
2. Record sanitized empirical measurements in `catalog/sources.yaml` (`code_experiment`/`experiment` witnesses) and `catalog/ledger.yaml` (`:citena/Ledger` entries), ensuring every `sources.yaml` witness is cited in `citations.yaml`, `document.yaml`, or `ledger.yaml` so `--strict` reports zero `:policy/unused-witness` findings.
3. Author `catalog/document.yaml` (core `citena` IR kinds only), `catalog/backends.yaml`, and `schemas/backends.template.yaml` referencing `urn:citena:schema:defs#/$defs/...`, then verify offline with `citena verify --project catalog --public-only --strict`.
