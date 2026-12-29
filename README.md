# nix-nspawnery

Get any macOS, Linux, or Windows (WSL2) machine ready for fast, sandboxed `systemd-nspawn` NixOS container integration tests in **~5 seconds** — zero KVM, zero `sudo`, and no hand-tuned `/etc/nix` config.

- **`~5–6s` multi-container NixOS tests:** boots real `systemd` NixOS containers inside the Nix build sandbox (`12ms` host `nspawn` boot).
- **`0` KVM, `0` `sudo`:** runs across macOS, Linux, and Windows (WSL2) without nested virtualization.
- **Zero Nix required on macOS:** `scripts/bootstrap` uses stock macOS Python 3 to launch a removable OrbStack or open-source Lima NixOS VM.
- **Read-only by default:** probes your machine without editing files or waking stopped VMs, ready for any coding agent.

## Why `nix-nspawnery`?

Multi-node integration tests normally force a trade-off between slow KVM-dependent virtual machines and non-reproducible container networks without `systemd`:

| Approach | Node & network fidelity | Speed | KVM / host state |
| --- | --- | --- | --- |
| [QEMU VMs](https://nixos.org/manual/nixos/stable/#sec-nixos-tests) (`nodes.<name>`) | Full Linux kernel + `systemd` | Slow boot, heavy RAM | Requires `/dev/kvm` or slow emulation |
| [Docker / OCI Compose](https://docs.docker.com/compose/) | Shared kernel, no real `systemd` | Fast | Mutable daemon & host network state |
| [`nix-nspawnery`](#quick-start) (`systemd-nspawn` sandbox) | Full `systemd`, isolated virtual networks, NixOS configs | ~5–6s multi-node test | Zero KVM, zero `sudo`, sealed Nix sandbox |

`nixpkgs` supports `systemd-nspawn` containers (`pkgs.testers.runNixOSTest` with `containers.<name>`) directly inside the Nix build sandbox, and `nix-nspawnery` removes the fragile cross-OS host setup with three composable pieces:

- **Read-only host doctor and planner (`nix-nspawnery`):** inspects your host without mutating files or waking stopped VMs, surfaces backend trade-offs, and emits exact declarative config changes.
- **Zero-Nix macOS VM bootstrapper (`scripts/bootstrap`):** provisions an isolated OrbStack or open-source Lima (`vz`) NixOS VM on stock macOS Python 3 without installing Nix on macOS.
- **Reusable Nix modules and ~5s smoke test:** configures NixOS hosts, OrbStack VMs, or `nix-darwin` remote builders safely and verifies end-to-end multi-container `systemd-nspawn` readiness.

## Using with a coding agent

Works with Claude Code, Codex, Antigravity, or any terminal coding agent: `nix-nspawnery` probes read-only by default, emits canonical `--json`, and asks before installing or editing anything.
Paste this prompt into your agent session:

```text
Help me get a `systemd-nspawn`-capable Nix environment ready using
`github:nhooey/nix-nspawnery` without making changes before asking:

1. Check the OS (`uname -s`) and whether `nix` is installed
   (`command -v nix`). If Nix is not installed yet, do not
   install anything before asking me which approach I prefer:
   - On macOS: run Nix inside a Linux/NixOS VM (keeps macOS
     untouched; OrbStack is free for personal use, easy, and
     the fastest macOS VM, or Lima on Apple `vz`), OR install
     Nix on macOS + a Linux builder.
   - On non-NixOS Linux: install Nix (Determinate Nix or
     upstream Nix) on this host, OR use a remote NixOS host.
   - On Windows: use WSL2 with `systemd=true` (or NixOS-WSL),
     OR point at a remote Linux NixOS host over SSH.

2. If I choose the macOS VM-only path (no Nix on macOS), clone
   `https://github.com/nhooey/nix-nspawnery.git` (if not
   already in a local checkout) and use `scripts/bootstrap`
   (`status`, `plan`, `apply`, `verify`; supports `orbstack`
   and `lima-vz` on Apple Virtualization.framework):
   - Run `python3 scripts/bootstrap plan --non-interactive --json`.
   - If it exits `3` (`needs-provider-choice` or `needs-vm-choice`),
     show me the providers or existing VMs and ask which to use
     so we never duplicate VMs.
   - After I confirm, run:
     python3 scripts/bootstrap apply \
       --provider <provider> --vm <chosen> --verify
     to install/upgrade the provider via Homebrew, save my
     preference, create the VM if absent, and run `verify`.

3. If Nix is already on the host (or inside the NixOS VM), run:
   nix --extra-experimental-features 'nix-command flakes' \
     run github:nhooey/nix-nspawnery -- resolve --json

4. If `resolve` reports `ready` or `ready-to-verify`, run:
   nix --extra-experimental-features 'nix-command flakes' \
     run github:nhooey/nix-nspawnery -- verify

5. If `resolve` exits `3` (`needs-preference`), summarize the
   `included_backends` options and caveats for me, ask which
   backend I want, review the declarative `plan` changes before
   applying them, and finish with `verify`.
```

On macOS, `scripts/bootstrap` (`status`, `plan`, `apply`, `verify`) runs on stock macOS Python 3 with zero third-party dependencies, supports OrbStack (`--provider orbstack`, `>= 2.3.0` with `examples/orbstack-nixos.nix`) and open-source Lima on Apple `Virtualization.framework` (`--provider lima-vz`), and saves your chosen provider and VM in `$XDG_CONFIG_HOME/nix-nspawnery/bootstrap.json` without duplicating VMs.
Passing `--extra-experimental-features 'nix-command flakes'` ensures the bootstrap check works on stock Nix installations before `/etc/nix/nix.conf` is configured.
The agent never has to guess `/etc/nix` flags, never wakes stopped OrbStack VMs while probing, and has a single ~5-second `verify` command to prove the machine actually works.

## Quick start

### macOS without Nix yet (VM-only via `scripts/bootstrap`)

Run Nix and `systemd-nspawn` entirely inside a local NixOS VM while leaving macOS untouched (no `/nix` volume and no `nix-daemon` on your Mac).
Remove the VM anytime with `orbctl delete orbstack-nspawn` (OrbStack) or `limactl delete lima-nspawn` (Lima).

```bash
git clone https://github.com/nhooey/nix-nspawnery.git
cd nix-nspawnery

# 1. Inspect Homebrew, OrbStack, Lima (vz), and VMs (read-only)
python3 scripts/bootstrap status

# 2. Preview planned actions without modifying your Mac
python3 scripts/bootstrap plan

# 3. Provision OrbStack (fastest) or pass --provider lima-vz (100% open-source)
python3 scripts/bootstrap apply --provider orbstack --verify
```

The `--verify` flag boots two real `systemd` NixOS containers inside the VM's Nix sandbox and proves container networking and kernel isolation work end to end in ~5–6 seconds.

### Linux without Nix yet (Ubuntu, Debian, Fedora, Arch, etc.)

Install Nix via [Determinate Nix](https://docs.determinate.systems/) or the [upstream multi-user Nix installer](https://nixos.org/download/), then let `nix-nspawnery` auto-select `local-linux` and emit the exact `/etc/nix/nix.conf` (or `/etc/nix/nix.custom.conf`) additions without prompts:

```bash
# 1. Inspect kernel cgroups v2, systemd-nspawn, nf_tables, and sch_netem
nix --extra-experimental-features 'nix-command flakes' \
  run github:nhooey/nix-nspawnery -- observe

# 2. Emit exact /etc/nix config additions (auto-selects local-linux)
nix --extra-experimental-features 'nix-command flakes' \
  run github:nhooey/nix-nspawnery -- resolve

# 3. After applying the /etc/nix changes and restarting nix-daemon, verify
nix --extra-experimental-features 'nix-command flakes' \
  run github:nhooey/nix-nspawnery -- verify
```

### Windows (WSL2)

Sandboxed `systemd-nspawn` container tests require a Linux kernel with `systemd` and cgroups v2, so on Windows run inside WSL2 (either NixOS-WSL or a Linux WSL2 distro with `systemd=true` in `/etc/wsl.conf`):

```ini
# /etc/wsl.conf inside your WSL2 Linux distro (then run `wsl --shutdown` in PowerShell)
[boot]
systemd=true
```

Inside WSL2 (with Nix installed, or in NixOS-WSL), run the same `observe`, `resolve`, and `verify` commands as Linux above.
If the default WSL2 kernel lacks `nf_tables` bridge hooks or `sch_netem`, either use a custom WSL2 kernel with those modules enabled or configure `remote-linux-builder` against a LAN/Tailscale Linux NixOS host.

### Already have Nix (NixOS, Linux, or macOS with Nix)

Run `nix-nspawnery` directly with `nix run` — nothing is installed or modified on your host (pass `--extra-experimental-features 'nix-command flakes'` if flakes are not enabled in `/etc/nix/nix.conf` yet):

```bash
# 1. Resolve readiness and next step in one read-only command
nix run github:nhooey/nix-nspawnery -- resolve

# 2. Inspect raw host capabilities and detected VM runtimes
nix run github:nhooey/nix-nspawnery -- observe

# 3. Render exact declarative config snippets for a specific backend
nix run github:nhooey/nix-nspawnery -- plan --backend orbstack-nixos

# 4. Prove container tests work end to end (~5 seconds)
nix run github:nhooey/nix-nspawnery -- verify
```

On Linux, `resolve` automatically selects `local-nixos` (on NixOS) or `local-linux` (on other distributions) when prerequisites are missing.
On macOS, multiple valid Linux-builder backends apply (see [Comparing viable macOS backends](#comparing-viable-macos-backends)), so `resolve` exits with code `3` (`needs-preference`) until you pass `--backend <id>` or save your preference in `$XDG_CONFIG_HOME/nix-nspawnery/config.yaml`.

## Comparing viable macOS backends

OrbStack `v2.3.0` added declarative NixOS machine creation by passing a NixOS configuration directly to `orbctl create` (announced in [orbstack/orbstack#1211 "Allow passing `orbctl create` a NixOS configuration"](https://github.com/orbstack/orbstack/issues/1211#issuecomment-8044882053)), making a `systemd-nspawn`-ready Apple Silicon NixOS builder fast to provision and reproduce.

| Backend | Smoke-test performance & footprint | Provisioning & maintenance | Runtime & license | Primary trade-off |
| --- | --- | --- | --- | --- |
| [`orbstack-nixos`](#macos-backends) (OrbStack NixOS VM) | ~5.0s–6.34s sandboxed smoke test; 12ms host `nspawn` boot; low idle RAM/disk | Declarative `orbctl create --config` (OrbStack `v2.3.0+`) + `nixosModules.orbstack-nspawn-host` | Apple Virtualization; commercial app (free personal tier) | No `/dev/kvm` on Apple Silicon; probe must check `orbctl` before SSH to avoid waking stopped VMs |
| [`nix-darwin-linux-builder`](#macos-backends) (`nix-darwin` built-in) | Slower cold boot and higher RAM/disk footprint than OrbStack | Declarative inside `darwin-configuration.nix` via `nix.linux-builder` | QEMU VM; open-source | Upstream defaults omit `nixos-test`/`uid-range`/`devnet` and guest `use-cgroups = true` |
| [`remote-linux-builder`](#macos-backends) (LAN/Tailscale Linux host) | ~5s build + network RTT for closure uploads | Declarative `nixosModules.default` on the remote host + `ssh-ng` client config | External Linux machine; open-source | Requires a separate always-on Linux machine and `builders-use-substitutes = true` |
| [`lima-nixos`](#macos-backends) (Lima NixOS VM) | Comparable `vz` I/O; varies by guest kernel | Manual NixOS guest image + `/etc/nix/machines` SSH wiring | Apple Virtualization (`vz`); open-source | Manual provisioning; guest `sch_netem` and VirtioFS locking vary by image |
| [`utm-nixos`](#macos-backends) (UTM NixOS VM) | Heavier GUI lifecycle than headless builders | Manual NixOS VM install + `/etc/nix/machines` SSH wiring | `vz` or QEMU GUI; open-source | Highest manual setup and lifecycle overhead |

Shared by all: every viable macOS backend runs sandboxed `containers.<name>` tests over non-interactive `ssh-ng` without needing `/dev/kvm` on the macOS host.
OCI-only runtimes (`docker-desktop` and `podman-machine`) are excluded because they do not expose a `systemd-nspawn`-capable `nix-daemon`.

## Empirical baselines

Sandboxed 2-container `pkgs.testers.runNixOSTest` chaos smoke check (`alpha`, `beta`) passed in `6.34s` over a macOS `ssh-ng` OrbStack `aarch64-linux` builder with zero `sudo` and zero host bridge mutation.

Host-level ephemeral `systemd-nspawn` containers booted and executed via `systemd-run -M` in `12ms`, with `tc netem delay 100ms loss 20%` shifting RTT `0.17ms → 100.57ms → 0.14ms`.

Host-level `/dev/net/tun` inside `systemd-nspawn` passed with `--bind=/dev/net/tun --property="DeviceAllow=/dev/net/tun rwm" --capability=CAP_NET_ADMIN`.

## Using the Nix modules

Add `nix-nspawnery` to your `flake.nix` inputs:

```nix
{
  inputs.nix-nspawnery.url = "github:nhooey/nix-nspawnery";
}
```

### NixOS host

Import `nixosModules.default` to enable `boot.enableContainers` and the required `nix.settings` sandbox options:

```nix
{
  imports = [ inputs.nix-nspawnery.nixosModules.default ];

  nix-nspawnery.host = {
    enable = true;
    # Optional: enable host-level bridge forwarding rules under nftables
    hostBridge.enable = false;
  };
}
```

### macOS (`nix-darwin`) + OrbStack NixOS VM

On Apple Silicon macOS, pair `darwinModules.default` on the macOS host with `nixosModules.orbstack-nspawn-host` inside an OrbStack NixOS VM (on OrbStack `v2.3.0+`, provision directly with `orbctl create nixos orbstack-nspawn --arch arm64 --config examples/orbstack-nixos.nix`):

```nix
# darwin-configuration.nix (macOS host)
{
  imports = [ inputs.nix-nspawnery.darwinModules.default ];

  nix-nspawnery.remoteBuilder = {
    enable = true;
    preset = "orbstack";
    name = "orbstack-nspawn";
    sshKey = "/Users/<username>/.orbstack/ssh/id_ed25519";
    knownHostsFile = "/Users/<username>/.orbstack/ssh/known_hosts";
  };
}
```

```nix
# configuration.nix (inside the OrbStack NixOS VM; rebuild with --impure)
{
  imports = [ inputs.nix-nspawnery.nixosModules.orbstack-nspawn-host ];

  nix-nspawnery.host.enable = true;
}
```

Always pass absolute local paths for `sshKey` and `knownHostsFile` (never `~/` or Nix path literals) so private keys stay out of world-readable `/nix/store` and remain reachable by `nix-daemon` running as `root`.
On vanilla macOS without `nix-darwin` or on non-NixOS Linux, run `nix-nspawnery plan --backend <id>` to print the exact `/etc/nix/nix.conf`, `/etc/nix/machines`, and `/etc/ssh/ssh_config.d/` snippets for your machine.

## CLI reference

### Commands

| Command | What it does |
| --- | --- |
| `nix-nspawnery observe` | Read-only probe of OS, config manager, Nix daemon, kernel/builder features, and VM runtimes (never wakes stopped VMs). |
| `nix-nspawnery resolve` | Evaluates readiness and returns `ready`, `ready-to-verify`, a declarative `plan`, or `needs-preference` (exit `3`). |
| `nix-nspawnery plan` | Renders exact Nix module or `/etc/nix` snippets and commands for a backend (`--backend <id>`). |
| `nix-nspawnery verify` | Checks observable prerequisites and runs the opt-in 2-container chaos smoke test. |
| `nix-nspawnery config show` | Shows merged configuration with per-key provenance (`--defaults` prints the raw shipped defaults YAML). |

Pass `--json` to any command for canonical RFC 8785 JSON output (default is `--tree`).

### Configuration and overrides

Settings merge in order: shipped defaults → `$XDG_CONFIG_HOME/nix-nspawnery/config.yaml` (or `--config <path>`) → `NIX_NSPAWNERY_*` environment variables → CLI flags.
To save your preferred macOS backend so `resolve` and `plan` never prompt:

```yaml
# ~/.config/nix-nspawnery/config.yaml
backend: orbstack-nixos
```

Run `nix-nspawnery config show --defaults` to see every available setting and its comment.

### Exit codes

| Exit code | Meaning |
| --- | --- |
| `0` | `observe`, `config show`, `ready`, `ready-to-verify`, single-path `resolve`/`plan`, or passing `verify`. |
| `1` | Failed `verify` run or unmet verification prerequisites. |
| `2` | CLI usage, config/schema validation, unknown or rejected backend, or I/O error. |
| `3` | `needs-preference` (multiple valid backends apply and no preference is set). |

## What `nix-nspawnery` checks

A Linux or macOS development host is ready when all four host-agnostic prerequisites hold:

- **Linux container kernel:** `systemd-nspawn`, cgroups v2 (`cgroup2fs` with `cpuset cpu io memory pids`), `bridge`, `veth`, `nftables` (`inet` and `bridge` hooks), and `tc netem` (`sch_netem`) are available locally on Linux or on a reachable Linux builder from macOS.
- **Nix daemon sandbox features:** `experimental-features` includes `nix-command`, `flakes`, `auto-allocate-uids`, and `cgroups`, alongside `auto-allocate-uids = true`, `use-cgroups = true`, `extra-system-features = [ "uid-range" "devnet" ]`, and `extra-sandbox-paths = [ "/dev/net" ]`.
- **Non-interactive build path:** local Nix daemon on Linux, or `/etc/nix/machines` (`nixos-test,uid-range,devnet,big-parallel,benchmark`) with passwordless `BatchMode=yes` SSH verified via `nix store info --store <uri> --json` on macOS.
- **Proof of life:** `nix build .#legacyPackages.<linux-system>.tests.nspawn-chaos-smoke` passes end to end.

## Backend options and caveats

### Linux backends

| Backend | Disposition | Empirical timing | Summary |
| --- | --- | --- | --- |
| `local-nixos` (Local NixOS host) | `included` (recommended) | ~5s sandboxed 2-container chaos smoke test | Import `nixosModules.default` (`nix-nspawnery.host.enable = true`) directly into your NixOS configuration for native sandboxed `systemd-nspawn` container tests. |
| `local-linux` (Local non-NixOS Linux host) | `included` (recommended) | ~5s sandboxed 2-container chaos smoke test | Configure `/etc/nix/nix.conf` (or `/etc/nix/nix.custom.conf` on Determinate Nix), restart `nix-daemon`, and verify cgroups v2, `nftables`, and `sch_netem`. |
| `remote-linux-builder` (Remote Linux NixOS builder) | `included` (alternative) | 5s + network RTT for closure uploads | Delegate Linux container builds over SSH (`ssh-ng`) to an existing LAN or Tailscale Linux host running `nixosModules.default`. |
| `docker-desktop` (Docker Desktop) | `rejected` | — | Does not provide a Nix daemon supporting `auto-allocate-uids`, `use-cgroups`, `uid-range`, `devnet`, and nested `systemd-nspawn` inside the Nix build sandbox. |
| `podman-machine` (Podman Machine) | `rejected` | — | Does not expose a Nix daemon with `uid-range`, `devnet`, and `systemd-nspawn` sandbox support required by `pkgs.testers.runNixOSTest` `containers.<name>`. |

**Caveats:**

- **`local-nixos`:** Requires `boot.enableContainers = true`, `auto-allocate-uids = true`, `use-cgroups = true`, `extra-system-features = [ "uid-range" "devnet" ]`, and `extra-sandbox-paths = [ "/dev/net" ]`. Opt-in `nix-nspawnery.host.hostBridge.enable = true` adds `CONFIG_BRIDGE_NETFILTER`-safe `extraForwardRules` only when `networking.nftables.enable && networking.firewall.filterForward`.
- **`local-linux`:** Requires cgroups v2 (`cgroup2fs` exposing `cpuset cpu io memory pids`), `systemd-nspawn`, `nf_tables`, and `sch_netem` kernel support. Restarting `nix-daemon` via `systemctl restart nix-daemon` is required after editing `/etc/nix/nix.conf`.
- **`remote-linux-builder`:** Requires an external always-on Linux machine and passwordless `BatchMode=yes` SSH key access for `nix-daemon` (`root`). Set `nix.settings.builders-use-substitutes = true` so the builder fetches closures from caches directly instead of uploading over SSH.
- **`docker-desktop`:** OCI container runtimes isolate processes without exposing a `systemd-nspawn`-capable Nix builder daemon.
- **`podman-machine`:** Fedora CoreOS Podman VMs do not ship a configured `nix-daemon` with `uid-range`/`devnet` and `systemd-nspawn` NixOS test prerequisites.

### macOS backends

| Backend | Disposition | Empirical timing | Summary |
| --- | --- | --- | --- |
| `orbstack-nixos` (OrbStack NixOS VM) | `included` (recommended) | 5.00s–6.34s sandboxed chaos smoke test; 12ms host nspawn boot | Native Apple Silicon `aarch64-linux` OrbStack NixOS VM wired over loopback SSH (`127.0.0.1:32222`, `ssh-ng`) with zero KVM needed for `containers.<name>`. |
| `remote-linux-builder` (Remote Linux NixOS builder) | `included` (alternative) | 5s + network RTT for closure uploads | Delegate Linux container builds over SSH (`ssh-ng`) to an existing LAN or Tailscale Linux host running `nixosModules.default`. |
| `nix-darwin-linux-builder` (nix-darwin built-in linux-builder) | `included` (alternative) | Slower cold boot and higher RAM/disk footprint than OrbStack | Open-source built-in `nix.linux-builder` VM managed by `nix-darwin` with explicit `supportedFeatures` and guest `use-cgroups = true` override. |
| `lima-nixos` (Lima NixOS VM) | `included` (alternative) | — | Open-source Apple Virtualization (`vz`) Linux VM provisioned with NixOS and wired into `/etc/nix/machines`. |
| `utm-nixos` (UTM NixOS VM) | `included` (alternative) | — | Open-source Apple Virtualization (`vz`) or QEMU GUI VM running NixOS and exposed over SSH as a remote Nix builder. |
| `docker-desktop` (Docker Desktop) | `rejected` | — | Does not provide a Nix daemon supporting `auto-allocate-uids`, `use-cgroups`, `uid-range`, `devnet`, and nested `systemd-nspawn` inside the Nix build sandbox. |
| `podman-machine` (Podman Machine) | `rejected` | — | Does not expose a Nix daemon with `uid-range`, `devnet`, and `systemd-nspawn` sandbox support required by `pkgs.testers.runNixOSTest` `containers.<name>`. |

**Caveats:**

- **`orbstack-nixos`:** Commercial desktop app (free personal tier). No `/dev/kvm` on Apple Silicon (cannot run QEMU `nodes.<name>`; omit `kvm` from `nix.buildMachines` and strip `kvm` inside the guest via `nixosModules.orbstack-nspawn-host`). OrbStack kernel sets `CONFIG_BRIDGE_NETFILTER=y`; host bridge isolation needs intra-bridge `networking.firewall.extraForwardRules`. Always check `orbctl status` and `orbctl list --format json` before probing SSH so stopped VMs are not woken.
- **`remote-linux-builder`:** Requires an external always-on Linux machine and passwordless `BatchMode=yes` SSH key access for `nix-daemon` (`root`). Set `nix.settings.builders-use-substitutes = true` so the builder fetches closures from caches directly instead of uploading over SSH.
- **`nix-darwin-linux-builder`:** Upstream `nixos/modules/profiles/nix-builder.nix` already enables `auto-allocate-uids`, `cgroups` experimental feature, `uid-range`, `devnet`, and `/dev/net`, but omits `use-cgroups = true`. Upstream `nix-darwin` `nix.linux-builder.supportedFeatures` defaults to `[ "kvm" "benchmark" "big-parallel" ]`, so users must add `nixos-test`, `uid-range`, and `devnet` explicitly. Heavier RAM/disk footprint and slower virtualization I/O than OrbStack.
- **`lima-nixos`:** Requires manual NixOS guest image provisioning and SSH configuration in `/etc/nix/machines`. Kernel `sch_netem` module availability and VirtioFS locking behavior vary by guest kernel image.
- **`utm-nixos`:** Requires manual NixOS VM installation, networking setup, and `/etc/nix/machines` wiring. Heavier lifecycle management compared to headless `orbctl` or `nix.linux-builder`.
- **`docker-desktop`:** OCI container runtimes isolate processes without exposing a `systemd-nspawn`-capable Nix builder daemon.
- **`podman-machine`:** Fedora CoreOS Podman VMs do not ship a configured `nix-daemon` with `uid-range`/`devnet` and `systemd-nspawn` NixOS test prerequisites.

### Host-level `systemd-nspawn` and kernel constraints

- **`dual-stack-nft-bridge`:** NixOS container tests populate both IPv4 (`192.168.<vlan>.<n>`) and IPv6 (`2001:db8:<vlan>::<n>`) in `/etc/hosts`; asymmetric `nft bridge` drop rules must match `ether type { ip, ip6 }` to prevent silent IPv6 failover. (`w-exp-sandbox-chaos-smoke`)
- **`bridge-netfilter-forward`:** When `CONFIG_BRIDGE_NETFILTER=y` (`net.bridge.bridge-nf-call-iptables = 1`) and `networking.firewall.filterForward = true` under `nftables`, bridged L2 frames traverse the `inet` `forward` hook and require `iifname "<bridge>" oifname "<bridge>" accept` in `networking.firewall.extraForwardRules`. (`w-exp-host-nspawn-chaos`)
- **`run-nspawn-veth-ifnamsiz`:** `run-nspawn` names host veths `<container>-<intf>` and truncates names longer than 15 characters (`IFNAMSIZ`) to `<prefix8>-<sha256[:6]>`; keep container names `<= 10` characters for predictable `<name>-eth1` handles. (`w-nixpkgs-run-nspawn`)
- **`host-nspawn-rootfs-template`:** Host-level `systemd-nspawn --boot --ephemeral` templates must live on `btrfs` (`/var/tmp`, not `tmpfs`) for reflinks, include `usr/bin`, `etc/os-release`, and `sbin/init -> <toplevel>/init`, pass `--console=pipe` and `--private-users=no`, pass `--setenv=PATH=/run/current-system/sw/bin:/usr/bin:/bin` to `systemd-run -M`, and run `chattr -i -R` before `rm -rf` (`/var/empty` is immutable). (`w-exp-host-nspawn-chaos`)
- **`host-nspawn-dev-net-tun`:** Passing `/dev/net/tun` into host-level `systemd-nspawn` requires `--bind=/dev/net/tun --property="DeviceAllow=/dev/net/tun rwm" --capability=CAP_NET_ADMIN`. (`w-exp-host-nspawn-tun`)

<details>
<summary><b>Anchored sources and Citena witnesses</b></summary>

- **`w-exp-host-nspawn-chaos` (`exp-host-nspawn-chaos`):** Sanitized empirical `experiment` baseline (`host-nspawn-ephemeral-chaos-baseline`).
- **`w-exp-host-nspawn-tun` (`exp-host-nspawn-tun`):** Sanitized empirical `experiment` baseline (`host-nspawn-dev-net-tun-baseline`).
- **`w-exp-sandbox-chaos-smoke` (`exp-sandbox-chaos-smoke`):** Sanitized empirical `experiment` baseline (`nspawn-chaos-smoke-aarch64-orbstack`).
- **`w-nix-darwin-default-nix` (`nix-darwin-default-nix`):** Upstream source [nix-darwin-default-nix](https://github.com/nix-darwin/nix-darwin/blob/2f904fcb274fc2a2e3b297779c995e099ec3375e/modules/nix/default.nix).
- **`w-nix-darwin-linux-builder` (`nix-darwin-linux-builder`):** Upstream source [nix-darwin-linux-builder](https://github.com/nix-darwin/nix-darwin/blob/2f904fcb274fc2a2e3b297779c995e099ec3375e/modules/nix/linux-builder.nix).
- **`w-nixpkgs-nix-builder-profile` (`nixpkgs-nix-builder`):** Upstream source [nixpkgs-nix-builder](https://github.com/NixOS/nixpkgs/blob/08188e72276848880a783b2a36619fe3766f3173/nixos/modules/profiles/nix-builder.nix).
- **`w-nixpkgs-run-nix` (`nixpkgs-run-nix`):** Upstream source [nixpkgs-run-nix](https://github.com/NixOS/nixpkgs/blob/08188e72276848880a783b2a36619fe3766f3173/nixos/lib/testing/run.nix).
- **`w-nixpkgs-run-nspawn` (`nixpkgs-run-nspawn`):** Upstream source [nixpkgs-run-nspawn](https://github.com/NixOS/nixpkgs/blob/08188e72276848880a783b2a36619fe3766f3173/nixos/modules/virtualisation/nspawn-container/run-nspawn/src/run_nspawn/__init__.py).
- **`w-orbstack-nested-virt` (`orbstack-nested-virt`):** Upstream source [orbstack-nested-virt](https://docs.orbstack.dev/machines/).
- **`w-orbstack-nixos-config` (`orbstack-nixos-config`):** Upstream source [orbstack-nixos-config](https://github.com/orbstack/orbstack/issues/1211#issuecomment-8044882053).

</details>

## Flake exports

- **`packages.<system>.default`:** `nix-nspawnery` CLI (native `nix-nspawnery-graal` where supported, falling back to `nix-nspawnery-leyden`, with `nix-nspawnery-jvm` also exported).
- **`nixosModules.default` (`nixosModules.nspawn-host`):** configures `nix-nspawnery.host.*` (`boot.enableContainers`, Nix sandbox settings, optional non-KVM `system-features` stripping, and optional `nftables`-safe host bridge forwarding).
- **`nixosModules.orbstack-nspawn-host`:** pure-eval OrbStack NixOS VM companion module guarding `/etc/nixos/orbstack-defaults.nix` with `lxc-container.nix` fallback.
- **`darwinModules.default` (`darwinModules.nspawn-remote-builder`):** configures `nix-nspawnery.remoteBuilder.*` (`nix.distributedBuilds`, `nix.buildMachines`, `builders-use-substitutes`, and `/etc/ssh/ssh_config.d/100-<name>.conf` without copying private keys into `/nix/store`).
- **`legacyPackages.<linux-system>.tests.nspawn-chaos-smoke`:** opt-in 2-container chaos smoke test excluded from default `checks.<linux-system>` so stock Linux hosts without `uid-range`/`devnet` still pass `nix flake check`.
