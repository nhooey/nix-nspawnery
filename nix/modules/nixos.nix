{
  config,
  lib,
  pkgs,
  ...
}:
let
  inherit (lib)
    mkDefault
    mkEnableOption
    mkForce
    mkIf
    mkOption
    optionals
    remove
    systems
    types
    ;

  cfg = config.nix-nspawnery.host;

  defaultSystemFeatures = [
    "nixos-test"
    "benchmark"
    "big-parallel"
    "kvm"
  ]
  ++ optionals (pkgs.stdenv.hostPlatform ? gcc.arch) (
    [ "gccarch-${pkgs.stdenv.hostPlatform.gcc.arch}" ]
    ++ map (x: "gccarch-${x}") (
      systems.architectures.inferiors.${pkgs.stdenv.hostPlatform.gcc.arch} or [ ]
    )
  );
in
{
  options.nix-nspawnery.host = {
    enable = mkEnableOption "sandboxed systemd-nspawn NixOS container integration test host capabilities";

    cores = mkOption {
      type = types.ints.unsigned;
      default = 4;
      description = ''
        Bounded `nix.settings.cores` value per build job. Must be greater than
        zero; passing `0` is rejected by module assertion.
      '';
    };

    maxJobs = mkOption {
      type = types.ints.positive;
      default = 2;
      description = "Bounded `nix.settings.max-jobs` value for concurrent builds.";
    };

    minFree = mkOption {
      type = types.ints.positive;
      default = 1024 * 1024 * 1024;
      description = "Minimum free disk bytes before Nix triggers garbage collection.";
    };

    maxFree = mkOption {
      type = types.ints.positive;
      default = 5 * 1024 * 1024 * 1024;
      description = "Target free disk bytes when Nix garbage collection runs.";
    };

    trustedUsers = mkOption {
      type = types.listOf types.str;
      default = [
        "root"
        "@wheel"
      ];
      description = "Users trusted by the Nix daemon (must include any remote SSH builder user).";
    };

    stripKvmFeature = mkOption {
      type = types.bool;
      default = false;
      description = ''
        Strip `"kvm"` from `nix.settings.system-features` using `lib.mkForce`
        for non-KVM Linux VMs (such as OrbStack) while preserving `nixos-test`,
        `benchmark`, `big-parallel`, and `gccarch-*`.
      '';
    };

    extraSandboxPaths = mkOption {
      type = types.listOf types.str;
      default = [ "/dev/net" ];
      description = "Additional host paths exposed inside the Nix build sandbox.";
    };

    hostBridge = {
      enable = mkEnableOption "host-level systemd-nspawn tooling and CONFIG_BRIDGE_NETFILTER-safe bridge forwarding";

      name = mkOption {
        type = types.strMatching "^[A-Za-z0-9._-]{1,15}$";
        default = "nspawn-test0";
        description = ''
          Host bridge interface name (`<= 15` characters for Linux `IFNAMSIZ`,
          restricted to interface-safe characters) allowed for intra-bridge L2
          forwarding under nftables.
        '';
      };
    };
  };

  config = mkIf cfg.enable {
    assertions = [
      {
        assertion = cfg.cores > 0;
        message = "nix-nspawnery.host.cores must be > 0 (never set Nix cores = 0).";
      }
      {
        assertion = (config.nix.settings.cores or cfg.cores) > 0;
        message = "nix.settings.cores must be > 0 when nix-nspawnery.host.enable is true (never set cores = 0).";
      }
      {
        assertion = cfg.maxFree >= cfg.minFree;
        message = "nix-nspawnery.host.maxFree must be greater than or equal to nix-nspawnery.host.minFree.";
      }
      {
        assertion =
          !(cfg.hostBridge.enable && config.networking.firewall.filterForward)
          || config.networking.nftables.enable;
        message = "nix-nspawnery.host.hostBridge with networking.firewall.filterForward requires networking.nftables.enable = true.";
      }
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
      extra-sandbox-paths = cfg.extraSandboxPaths;
      trusted-users = cfg.trustedUsers;
      cores = mkDefault cfg.cores;
      max-jobs = mkDefault cfg.maxJobs;
      min-free = mkDefault cfg.minFree;
      max-free = mkDefault cfg.maxFree;
    }
    // lib.optionalAttrs cfg.stripKvmFeature {
      system-features = mkForce (remove "kvm" defaultSystemFeatures);
    };

    environment.systemPackages = optionals cfg.hostBridge.enable [
      pkgs.e2fsprogs
      pkgs.iproute2
      pkgs.nftables
    ];

    networking.firewall.extraForwardRules =
      mkIf
        (
          cfg.hostBridge.enable
          && config.networking.nftables.enable
          && config.networking.firewall.filterForward
        )
        ''
          iifname "${cfg.hostBridge.name}" oifname "${cfg.hostBridge.name}" accept
        '';
  };
}
