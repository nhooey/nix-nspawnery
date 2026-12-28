# Declarative OrbStack NixOS VM configuration for sandboxed systemd-nspawn tests.
# Pass directly to OrbStack v2.3.0+:
#   orbctl create nixos orbstack-nspawn --arch arm64 --config examples/orbstack-nixos.nix
{
  lib,
  pkgs,
  ...
}:
let
  defaultSystemFeatures = [
    "nixos-test"
    "benchmark"
    "big-parallel"
  ]
  ++ lib.optionals pkgs.stdenv.hostPlatform.isx86_64 [ "gccarch-x86-64" ]
  ++ lib.optionals pkgs.stdenv.hostPlatform.isAarch64 [ "gccarch-armv8-a" ];
in
{
  imports = [
    /etc/nixos/orbstack-defaults.nix
  ];

  boot.enableContainers = true;

  nix.settings = {
    experimental-features = [
      "nix-command"
      "flakes"
      "auto-allocate-uids"
      "cgroups"
    ];
    auto-allocate-uids = true;
    use-cgroups = true;
    extra-system-features = [
      "uid-range"
      "devnet"
    ];
    extra-sandbox-paths = [ "/dev/net" ];
    cores = 4;
    max-jobs = 2;
    # Apple Silicon OrbStack VMs do not expose /dev/kvm; strip kvm so Nix
    # never routes QEMU-only derivations here while keeping container tests.
    system-features = lib.mkForce (lib.remove "kvm" defaultSystemFeatures);
  };
}
