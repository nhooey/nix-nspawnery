---
state: implemented
needs:
  - flake-scaffold-and-dev-partition
touches:
  - flake.nix
  - dev/flake-module.nix
  - nix/modules/darwin.nix
  - nix/modules/templates/ssh-builder.conf
  - dev/checks/darwin-module.nix
  - tools/check-darwin-module
---

# Darwin remote builder module

## Observed state

No `darwinModules.default` or `darwinModules.nspawn-remote-builder` module exists to declaratively wire a macOS host's remote Linux `nspawn` builder.

## Desired state

- **Parameterized `nix-nspawnery.remoteBuilder` module (`nix/modules/darwin.nix`):** exported from `flake.nix` as `darwinModules.nspawn-remote-builder` and `darwinModules.default` with strict typed options:
  - **Distributed build settings:** enables `nix.distributedBuilds = true` and `nix.settings.builders-use-substitutes = true`, and registers `nix.buildMachines` entries defaulting `protocol` to `"ssh-ng"`, `systems` to `[ "aarch64-linux" ]`, and `supportedFeatures` to `[ "nixos-test" "uid-range" "devnet" "big-parallel" "benchmark" ]` (omitting `"kvm"` unless opted in).
  - **Non-interactive SSH config from standalone template:** renders `environment.etc."ssh/ssh_config.d/100-<name>.conf".source` from standalone `nix/modules/templates/ssh-builder.conf` via `pkgs.replaceVars` with `BatchMode yes`, `IdentitiesOnly yes`, and an OrbStack preset targeting loopback `127.0.0.1:32222` over `ssh-ng://<vm>@<vm>` without `ssh-proxy-fdpass` or `sshd` in the VM.
  - **Local-filesystem secret boundary and string context:** types `sshKey` and `knownHostsFile` strictly as local `types.nullOr types.str` paths with explicit Nix assertions rejecting `/nix/store` prefixes (so private keys never enter world-readable `/nix/store`) and leading `~/` (because `nix-daemon` runs as `root` under `/var/root`), while preserving Nix string context (`"${path}"`, never `toString`) on every store-backed `types.path` or `types.package` reference.

### Check

- `dev/checks/darwin-module.nix` evaluates `nix/modules/darwin.nix` via `lib.evalModules` against a minimal `nix-darwin` stub harness inside `nix flake check`, asserting `nix.buildMachines`, `nix.distributedBuilds`, rendered SSH config output, default omission of `"kvm"`, rejection of `/nix/store` and `~/` in `sshKey`, and `builtins.hasContext` on store-backed template/path outputs.

## Transition

1. Create standalone `nix/modules/templates/ssh-builder.conf` (zero inline multi-line config strings in `.nix`) and author `nix/modules/darwin.nix` under `nix-nspawnery.remoteBuilder.*` with `pkgs.replaceVars` and local-key path assertions.
2. Export `darwinModules.nspawn-remote-builder` and `darwinModules.default` from `flake.nix`.
3. Add pure `lib.evalModules` checks (including negative assertions for `/nix/store` and `~/` key paths and `builtins.hasContext` verification) in `dev/checks/darwin-module.nix` and register them in `dev/flake-module.nix`.
