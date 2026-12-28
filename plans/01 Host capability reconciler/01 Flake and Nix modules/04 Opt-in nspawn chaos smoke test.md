---
state: implemented
needs:
  - flake-scaffold-and-dev-partition
touches:
  - flake.nix
  - nix/tests/nspawn-chaos-smoke.nix
  - tests/nspawn/chaos_smoke.py
  - ruff.toml
---

# Opt-in nspawn chaos smoke test

## Observed state

No built-in `pkgs.testers.runNixOSTest` container smoke test exists to prove a host or remote builder supports sandboxed `systemd-nspawn` networking and kernel chaos primitives.

## Desired state

- **2-container sandboxed NixOS test (`nix/tests/nspawn-chaos-smoke.nix`):** uses `pkgs.testers.runNixOSTest` with `containers.alpha` and `containers.beta` (names `<= 10` characters so `run-nspawn` keeps host veth names `alpha-eth1` and `beta-eth1` within the 15-character Linux `IFNAMSIZ` limit without hash truncation), loads standalone `tests/nspawn/chaos_smoke.py` via `builtins.readFile`, and keeps NixOS's built-in `ty` type check and `ruff` lint enabled (`skipTypeCheck = false`, `skipLint = false`).
- **Four chaos assertions (`tests/nspawn/chaos_smoke.py`):** proves baseline connectivity, `ip link set <iface> down/up` recovery, asymmetric dual-stack `nft bridge` drop (`ether type { ip, ip6 }` preventing IPv6 `/etc/hosts` fallback), and `tc qdisc ... netem delay 100ms loss 20%` latency/loss injection and teardown inside the Nix sandbox's private netns.
- **Opt-in flake export:** `flake.nix` exposes the derivation exclusively at `legacyPackages.<linux-system>.tests.nspawn-chaos-smoke` (gated by `pkgs.stdenv.hostPlatform.isLinux`) and excludes it from default `checks.<linux-system>`.

### Check

- `nix eval .#legacyPackages.aarch64-linux.tests.nspawn-chaos-smoke.drvPath` and `nix eval .#legacyPackages.x86_64-linux.tests.nspawn-chaos-smoke.drvPath` succeed without triggering a build during `nix flake check`.
- Running `nix build .#legacyPackages.<linux-system>.tests.nspawn-chaos-smoke` on a configured Linux host or macOS remote builder passes both the `nixos-test-driver` `ty`/`ruff` checks and all four chaos assertions with zero `sudo` and zero host bridge mutation.

## Transition

1. Write standalone `tests/nspawn/chaos_smoke.py` implementing the four network-chaos assertions with explicit dual-stack `ether type { ip, ip6 }` bridge rules and clean teardown while satisfying NixOS's `ty` and `ruff --select F` checks.
2. Author `nix/tests/nspawn-chaos-smoke.nix` using `pkgs.testers.runNixOSTest` with `containers.alpha` and `containers.beta` (`<= 10` characters) and `testScript = builtins.readFile ../../tests/nspawn/chaos_smoke.py`.
3. Expose `legacyPackages.<linux-system>.tests.nspawn-chaos-smoke` in `flake.nix` gated by `pkgs.stdenv.hostPlatform.isLinux` and verify `nix flake check` on stock hosts evaluates cleanly without building the smoke derivation.
