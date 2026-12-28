---
state: implemented
needs:
  - pure-core-model-and-shipped-defaults
  - opt-in-nspawn-chaos-smoke-test
touches:
  - src/nix_nspawnery/shell/probe.clj
  - src/nix_nspawnery/shell/verify.clj
  - src/nix_nspawnery/cli.clj
  - test/nix_nspawnery/cli_test.clj
---

# Thin effectful host probes and verify runner

## Observed state

No effectful host observation shell, CLI command dispatcher, or smoke-test runner exists to connect real host state to the pure reconciliation core.

## Desired state

- **Non-waking read-only host probe shell (`nix_nspawnery.shell.probe`):** reuses `citena.shell.proc` (`validate-argv`, `scrub-env`, `read-bounded-drain`, `destroy-process-tree!`) for bounded subprocess execution and gathers structured host snapshots without mutating host state:
  - **OS and config manager:** detects `linux` versus `darwin` and classifies `nixos`, `non-nixos-linux`, `nix-darwin`, or `vanilla-macos` (distinguishing Determinate Nix via `/nix/determinate-nixd` or `include nix.custom.conf` from upstream Nix).
  - **Nix daemon configuration:** runs `nix config show --json` and parses with `cheshire.core/parse-string` to inspect `experimental-features`, `auto-allocate-uids`, `use-cgroups`, `system-features`, `extra-sandbox-paths`, `builders-use-substitutes`, and bogus `"kvm"` advertisement on non-KVM hosts.
  - **VM runtimes (ordered before builder SSH probes):** detects installed binaries via `babashka.fs/which` (`orbctl`, `limactl`, `colima`, `utmctl`, `docker`, `podman`), queries `orbctl status` and `orbctl list --format json` without waking stopped VMs, and converts non-zero or unavailable `orbctl` exits into structured probe states (`:unavailable`, `:stopped`, `:running`) without aborting `observe`.
  - **Remote builders (`/etc/nix/machines`):** parses `/etc/nix/machines` with a structured parser verifying `nixos-test`, `uid-range`, and `devnet`, then checks reachable builders via `nix store info --store <uri> --json` with `NIX_SSHOPTS="-o BatchMode=yes -o ConnectTimeout=5"` while skipping any entry targeting an OrbStack VM reported `:stopped` (recording `:vm-stopped` so `observe` never wakes it).
  - **Linux kernel and host-nspawn probes:** reads `/sys/fs/cgroup/cgroup.controllers`, `/dev/net/tun`, `/proc/modules`, `/lib/modules/<release>/kernel/...` (without assuming `modprobe` or `lsmod` on minimal images), `net.bridge.bridge-nf-call-iptables`, and `/var/tmp` filesystem type (`btrfs` for optional host `systemd-nspawn --ephemeral` reflinks).
- **Smoke-test runner (`nix_nspawnery.shell.verify`):** invokes `nix build` via `citena.shell.proc` against `.#legacyPackages.<linux-system>.tests.nspawn-chaos-smoke` (or the configured flake reference) without ever passing `--cores 0`, enforcing bounded timeouts and returning a structured `citena.result` envelope with elapsed duration.
- **Static AOT-safe CLI (`nix_nspawnery.cli`):** uses `babashka.cli/dispatch` (zero `requiring-resolve`) exposing `observe`, `resolve`, `plan`, `verify`, and `config show [--defaults]` with `--json`, `--tree`, `--backend <id>`, and `--config <path>` flags, honoring the `0`/`1`/`2`/`3` exit-code contract with zero writes to `/etc` or `$XDG_CONFIG_HOME`.

### Check

- `test/nix_nspawnery/cli_test.clj` injects stubbed probe and verify adapters to test every subcommand (`observe`, `resolve`, `plan`, `verify`, `config show`), flag combination, stopped-VM non-wake guard, exit code (`0`, `1`, `2`, `3`), and error envelope without touching host `/etc`.
- Running `observe --json`, `resolve --json`, and `config show --defaults` on the development host exits cleanly with valid canonical JSON/YAML and zero filesystem writes.

## Transition

1. Implement `src/nix_nspawnery/shell/probe.clj` over `citena.shell.proc`, sequencing `orbctl` status/list inspection strictly ahead of `/etc/nix/machines` `nix store info --store <uri> --json` checks so stopped OrbStack VMs are never woken.
2. Implement `src/nix_nspawnery/shell/verify.clj` over `citena.shell.proc` with bounded timeouts, clean process-tree teardown, and zero `--cores 0` arguments.
3. Implement `src/nix_nspawnery/cli.clj` dispatching `observe`, `resolve`, `plan`, `verify`, and `config show` over injected shell adapters and cover all paths in `test/nix_nspawnery/cli_test.clj`.
