# ADR 0001: Host capability reconciler architecture and packaging

- **Status:** Accepted

## Context

Running sandboxed `systemd-nspawn` NixOS container integration tests (`pkgs.testers.runNixOSTest` with `containers.<name>`) across Linux and macOS requires specific kernel capabilities, Nix daemon sandbox settings, and non-interactive Linux remote builders without `/dev/kvm`.
`nix-nspawnery` provides a read-only host capability reconciler CLI (`observe → resolve → plan → verify` plus `config show`), reusable NixOS and `nix-darwin` modules, an opt-in 5-second container chaos smoke test, and a `citena`-backed backend evidence catalog.

## Decisions

### 1. Implementation stack and packaging (`nix-nspawnery-graal` default, `nix-nspawnery-jvm` fallback)

Implement the `nix-nspawnery` CLI in Clojure (`deps.edn` + `deps-lock.json`) packaged via `clj-nix.lib.mkCljApp`, embedding `io.github.nhooey/citena` directly as a library for YAML 1.2 parsing, schema validation, observation ledgers, privacy redaction, canonical JSON, and bounded subprocess execution.
Keep dispatch AOT-safe with `babashka/cli` and zero `requiring-resolve` calls so `packages.<system>.default` exports the native GraalVM image (`nix-nspawnery-graal`) on supported platforms and falls back to `nix-nspawnery-jvm` where GraalVM native-image is unavailable (`x86_64-darwin`).
Enforce three-way pin parity (`flake.lock` == `deps.edn` == `deps-lock.json`) in `checks.citena-pin-parity` and keep `citena`'s own `nixpkgs` and `clj-nix` locks in `flake.nix` so `citena-graal` reuses binary-cache hits.

### 2. Pure 4-capability core, read-only probes, and exit-code contract

Separate pure capability evaluation, layered shipped-defaults merging, backend resolution, presentation IR, and humble tree/JSON renderers (`defaults`, `catalog`, `reconcile`, `ir`, `render`) from thin read-only host probes and the `verify` runner (`shell.probe`, `shell.verify`, `cli`).
Evaluate hosts against four host-agnostic prerequisites: Linux container kernel (`systemd-nspawn`, cgroups v2, `nftables`, `sch_netem`), Nix daemon sandbox features (`auto-allocate-uids`, `use-cgroups`, `uid-range`, `devnet`, `/dev/net`), non-interactive build path, and proof-of-life smoke test.
Keep the CLI strictly read-only with deterministic exit codes: `0` for `observe`, `config show`, `ready`, `ready-to-verify`, single-path `resolve`/`plan`, and passing `verify`; `1` for failed `verify` or unmet prerequisites; `2` for usage, schema, config, unknown/rejected backend, or I/O errors; and `3` for `needs-preference` when multiple valid backends apply without a saved preference.

### 3. Nix module namespaces and local SSH key boundaries

Expose NixOS options under `nix-nspawnery.host.*` (`nixosModules.nspawn-host`, plus `nixosModules.orbstack-nspawn-host` for pure-eval OrbStack VMs) and `nix-darwin` options under `nix-nspawnery.remoteBuilder.*` (`darwinModules.nspawn-remote-builder`).
Gate host-bridge `networking.firewall.extraForwardRules` on `config.networking.nftables.enable && config.networking.firewall.filterForward` so `CONFIG_BRIDGE_NETFILTER=y` forwarding rules never trigger NixOS assertions on `iptables` hosts.
Type `nix-darwin` SSH private key and `known_hosts` paths as local `types.str` values with explicit assertions forbidding `/nix/store` prefixes and leading `~/`, preventing private keys from entering world-readable `/nix/store` and avoiding `/var/root` expansion under `nix-daemon`.
Order macOS probes to check `orbctl status` and `orbctl list --format json` before probing `/etc/nix/machines` over SSH so `observe` never wakes stopped OrbStack VMs.

### 4. Opt-in chaos smoke test outside default `checks.<linux-system>`

Export the 2-container chaos smoke test at `legacyPackages.<linux-system>.tests.nspawn-chaos-smoke` rather than `checks.<linux-system>` so stock Linux hosts and CI runners without `uid-range` or `devnet` still pass `nix flake check`.
Keep container names `<= 10` characters (`alpha`, `beta`) to avoid `run-nspawn`'s 15-character `IFNAMSIZ` host veth hash truncation, and match `ether type { ip, ip6 }` in asymmetric `nft bridge` drop rules because `runNixOSTest` populates both IPv4 and IPv6 addresses in `/etc/hosts`.

### 5. Offline `citena/` evidence catalog and plain Markdown `README.md`

Keep host backend definitions, caveats, rejected-runtime rationale, empirical observation ledgers, and vendored public upstream snapshots under `citena/` (`citena.yaml`, `backends.yaml`, `sources.yaml`, `citations.yaml`, `ledger.yaml`, `snapshots/`), validated offline under `--public-only --strict` via `citena verify`, `citena schema bundle --check`, `check-jsonschema`, and `nix_nspawnery.catalog/verify-catalog` without `--graph-only` bypasses or `local_file` witnesses.
Author `README.md` directly as plain Markdown linted by `rumdl` and `markdown-sentence-per-line` rather than composing it through `citena/document.yaml`, keeping user-facing docs free of IR ceremony while `nix_nspawnery.catalog` remains the runtime source of truth for the CLI.
