---
state: implemented
needs:
  - flake-scaffold-and-dev-partition
  - nixos-nspawn-host-module
  - darwin-remote-builder-module
  - opt-in-nspawn-chaos-smoke-test
---

# Flake and Nix modules

Owns the root `flake.nix` (`flake-parts` + `partitions.dev`), reusable NixOS and `nix-darwin` host modules, and the opt-in 5-second `pkgs.testers.runNixOSTest` container chaos smoke test.

## Desired state

- `flake.nix` exposes `nixosModules.default` (`nixosModules.nspawn-host`), `darwinModules.default` (`darwinModules.nspawn-remote-builder`), and `legacyPackages.<linux-system>.tests.nspawn-chaos-smoke` while keeping `dev/` isolated in a `flake-parts` partition.
- Both NixOS and `nix-darwin` modules evaluate purely under `nix flake check` on Linux and macOS without requiring `uid-range` or `devnet` on the evaluating host.
- `nspawn-chaos-smoke` proves baseline connectivity, `ip link down/up`, dual-stack `nft bridge` drop (`ether type { ip, ip6 }`), and `tc netem delay 100ms loss 20%` via a standalone typed Python script loaded with `builtins.readFile`.

### Check

- `nix flake show --all-systems --no-write-lock-file` lists the expected module and `legacyPackages` outputs cleanly.
- `nix flake check` passes module evaluation checks on both `aarch64-darwin` and stock `x86_64-linux`/`aarch64-linux`.
- `nix build .#legacyPackages.<linux-system>.tests.nspawn-chaos-smoke` passes on a capable Linux builder.

## Scope boundaries

### Non-Goals

- CLI source code and packaging (owned by `host-reconciler-cli-goal`).
- Citena evidence catalog and composed documentation (owned by `evidence-catalog-and-citena-integration-goal`).

## Leaf split

- `01 Flake scaffold and dev partition.md`: root `flake.nix`, `dev/flake.nix`, `dev/flake-module.nix`, `nix/toolchain.nix`, `.envrc`, `.gitignore`, and `.rumdl.toml`.
- `02 NixOS nspawn host module.md`: `nixosModules.nspawn-host` configuring `boot.enableContainers`, Nix sandbox features, `CONFIG_BRIDGE_NETFILTER`-safe forwarding, and pure-eval OrbStack support.
- `03 Darwin remote builder module.md`: `darwinModules.nspawn-remote-builder` configuring `/etc/nix/machines`, non-interactive SSH builder config, and local SSH key assertions.
- `04 Opt-in nspawn chaos smoke test.md`: standalone 2-container `runNixOSTest` chaos smoke test under `legacyPackages.<linux-system>.tests`.
