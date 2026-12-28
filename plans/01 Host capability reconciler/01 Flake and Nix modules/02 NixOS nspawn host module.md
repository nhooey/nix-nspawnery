---
state: implemented
needs:
  - flake-scaffold-and-dev-partition
touches:
  - flake.nix
  - dev/flake-module.nix
  - nix/modules/nixos.nix
  - nix/modules/nixos-orbstack.nix
  - dev/checks/nixos-module.nix
  - tools/check-nixos-module
---

# NixOS nspawn host module

## Observed state

No `nixosModules.default` or `nixosModules.nspawn-host` module exists to declaratively enable `systemd-nspawn` container tests on NixOS hosts or OrbStack NixOS VMs.

## Desired state

- **Parameterized `nix-nspawnery.host` module (`nix/modules/nixos.nix`):** exported from `flake.nix` as `nixosModules.nspawn-host` and `nixosModules.default` with strict typed `lib.mkOption` declarations across four concerns:
  - **Nix daemon sandbox features:** enables `boot.enableContainers`, configures `nix.settings` (`experimental-features = [ "nix-command" "flakes" "auto-allocate-uids" "cgroups" ]`, `auto-allocate-uids = true`, `use-cgroups = true`, `extra-system-features = [ "uid-range" "devnet" ]`, `extra-sandbox-paths = [ "/dev/net" ]`, `trusted-users`, and `min-free`/`max-free`), and enforces bounded `cores` and `max-jobs` with a Nix assertion forbidding `cores = 0`.
  - **Non-KVM feature stripping:** provides an opt-in non-KVM toggle (for environments such as OrbStack VMs) that strips `"kvm"` from `nix.settings.system-features` using `lib.mkForce` over `lib.remove "kvm"` while preserving `nixos-test`, `benchmark`, `big-parallel`, and `gccarch-*`.
  - **Optional host-bridge and host `systemd-nspawn` support:** when `nix-nspawnery.host.hostBridge.enable = true`, installs `iproute2`, `nftables`, and `e2fsprogs` (`chattr`), emits `CONFIG_BRIDGE_NETFILTER`-safe `iifname "<bridge>" oifname "<bridge>" accept` into `networking.firewall.extraForwardRules` strictly when `config.networking.nftables.enable && config.networking.firewall.filterForward`, and adds an assertion guiding `nftables` enablement when `filterForward` is requested.
  - **OrbStack pure-eval helper:** guards `/etc/nixos/orbstack-defaults.nix` with `builtins ? currentSystem && builtins.pathExists /etc/nixos/orbstack-defaults.nix`, falls back to `${modulesPath}/virtualisation/lxc-container.nix`, and sets `networking.useHostResolvConf = lib.mkOverride 900 false` and `networking.useDHCP = lib.mkOverride 900 false` so pure evaluation on macOS stays green without tripping `resolved.nix` or LXC DHCP units while remaining overridable by normal user config.
- **Closure-safe path handling:** any path-typed option preserves Nix string context (`"${path}"`, never `toString`).

### Check

- `dev/checks/nixos-module.nix` evaluates `nix/modules/nixos.nix` via `nixpkgs.lib.nixosSystem` across default, non-KVM OrbStack fallback, `nftables`+`filterForward` host-bridge, non-`nftables` host-bridge, and `cores = 0` failure-assertion fixtures inside `nix flake check`.
- Module evaluation passes with `--option abort-on-warn true` on both `aarch64-linux` and `x86_64-linux` and verifies `builtins.hasContext` on any path-typed option.

## Transition

1. Implement `nix/modules/nixos.nix` under `nix-nspawnery.host.*`, using `lib.mkForce` for non-KVM `system-features` removal (because `nixos/modules/config/nix.nix` sets `defaultSystemFeatures` at normal priority) and gating `extraForwardRules` on `config.networking.nftables.enable && config.networking.firewall.filterForward`.
2. Export `nixosModules.nspawn-host` and `nixosModules.default` from `flake.nix`.
3. Add pure evaluation assertions in `dev/checks/nixos-module.nix` (including `lxc-container.nix` fallback and `cores = 0` rejection) and wire the check into `dev/flake-module.nix`.
