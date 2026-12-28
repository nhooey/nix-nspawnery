{
  lib,
  nixpkgs,
  pkgs,
  nixosModule,
  orbstackNixosModule,
}:
let
  evalForSystem =
    system: extraModules:
    nixpkgs.lib.nixosSystem {
      inherit system;
      modules = [
        nixosModule
        (
          { ... }:
          {
            system.stateVersion = "25.05";
            fileSystems."/" = {
              device = "/dev/null";
              fsType = "ext4";
            };
            boot.loader.grub.enable = false;
          }
        )
      ]
      ++ extraModules;
    };

  assertTrue = cond: msg: if cond then true else throw "nixos-module check failed: ${msg}";

  checkSystem =
    system:
    let
      # 1. Default host configuration
      defaultEval = evalForSystem system [
        {
          nix-nspawnery.host.enable = true;
        }
      ];
      defaultCfg = defaultEval.config;

      # 2. Non-KVM OrbStack pure-eval fallback (lxc-container.nix)
      orbstackEval = nixpkgs.lib.nixosSystem {
        inherit system;
        modules = [
          orbstackNixosModule
          {
            system.stateVersion = "25.05";
            fileSystems."/" = {
              device = "/dev/null";
              fsType = "ext4";
            };
            boot.loader.grub.enable = false;
            systemd.network.enable = true;
            services.resolved.enable = true;
          }
        ];
      };
      orbstackCfg = orbstackEval.config;

      # 2b. User override on OrbStack pure-eval fallback must not conflict (priority 900 < 100)
      orbstackUserOverrideEval = nixpkgs.lib.nixosSystem {
        inherit system;
        modules = [
          orbstackNixosModule
          {
            system.stateVersion = "25.05";
            fileSystems."/" = {
              device = "/dev/null";
              fsType = "ext4";
            };
            boot.loader.grub.enable = false;
            networking.useDHCP = true;
          }
        ];
      };
      orbstackUserOverrideCfg = orbstackUserOverrideEval.config;

      # 3. Host bridge with nftables + filterForward
      bridgeNftEval = evalForSystem system [
        {
          nix-nspawnery.host = {
            enable = true;
            hostBridge = {
              enable = true;
              name = "br-chaos0";
            };
          };
          networking = {
            nftables.enable = true;
            firewall.filterForward = true;
          };
        }
      ];
      bridgeNftCfg = bridgeNftEval.config;

      # 4. Host bridge without nftables / filterForward (no extraForwardRules injected)
      bridgePlainEval = evalForSystem system [
        {
          nix-nspawnery.host = {
            enable = true;
            hostBridge.enable = true;
          };
          networking.nftables.enable = false;
        }
      ];
      bridgePlainCfg = bridgePlainEval.config;

      # 5. Negative assertion: cores = 0 must trigger assertion failure
      coresZeroEval = evalForSystem system [
        {
          nix-nspawnery.host = {
            enable = true;
            cores = 0;
          };
        }
      ];
      coresZeroFailed = lib.any (
        a: !a.assertion && lib.hasInfix "cores must be > 0" a.message
      ) coresZeroEval.config.assertions;

      # 5b. Negative assertion: direct nix.settings.cores = 0 override must also fail
      directCoresZeroEval = evalForSystem system [
        {
          nix-nspawnery.host.enable = true;
          nix.settings.cores = 0;
        }
      ];
      directCoresZeroFailed = lib.any (
        a: !a.assertion && lib.hasInfix "nix.settings.cores must be > 0" a.message
      ) directCoresZeroEval.config.assertions;

      # 6. Negative assertion: filterForward without nftables must trigger assertion failure
      bridgeBadFirewallEval = evalForSystem system [
        {
          nix-nspawnery.host = {
            enable = true;
            hostBridge.enable = true;
          };
          networking = {
            nftables.enable = false;
            firewall.filterForward = true;
          };
        }
      ];
      bridgeBadFirewallFailed = lib.any (
        a: !a.assertion && lib.hasInfix "networking.nftables.enable = true" a.message
      ) bridgeBadFirewallEval.config.assertions;

      # Verify Nix string context is preserved on generated /etc/nix/nix.conf source
      nixConfSource = "${defaultCfg.environment.etc."nix/nix.conf".source}";
    in
    assert assertTrue defaultCfg.boot.enableContainers "${system}: boot.enableContainers must be true";
    assert assertTrue defaultCfg.nix.settings.auto-allocate-uids
      "${system}: auto-allocate-uids must be true";
    assert assertTrue defaultCfg.nix.settings.use-cgroups "${system}: use-cgroups must be true";
    assert assertTrue (lib.elem "uid-range" defaultCfg.nix.settings.extra-system-features)
      "${system}: uid-range missing";
    assert assertTrue (lib.elem "devnet" defaultCfg.nix.settings.extra-system-features)
      "${system}: devnet missing";
    assert assertTrue (lib.elem "/dev/net" defaultCfg.nix.settings.extra-sandbox-paths)
      "${system}: /dev/net missing";
    assert assertTrue (defaultCfg.nix.settings.cores == 4) "${system}: default cores must be 4";
    assert assertTrue (lib.all (
      a: a.assertion
    ) defaultCfg.assertions) "${system}: default assertions must pass";
    assert assertTrue (
      !(lib.elem "kvm" orbstackCfg.nix.settings.system-features)
    ) "${system}: kvm must be stripped";
    assert assertTrue (lib.elem "nixos-test" orbstackCfg.nix.settings.system-features)
      "${system}: nixos-test must remain";
    assert assertTrue (
      orbstackCfg.networking.useHostResolvConf == false
    ) "${system}: useHostResolvConf must default false under lxc fallback";
    assert assertTrue (
      orbstackCfg.networking.useDHCP == false
    ) "${system}: useDHCP must default false under lxc fallback";
    assert assertTrue (lib.all (
      a: a.assertion
    ) orbstackCfg.assertions) "${system}: orbstack assertions must pass";
    assert assertTrue (
      orbstackUserOverrideCfg.networking.useDHCP == true
    ) "${system}: user networking.useDHCP must override orbstack fallback cleanly";
    assert assertTrue
      (lib.hasInfix ''iifname "br-chaos0" oifname "br-chaos0" accept'' bridgeNftCfg.networking.firewall.extraForwardRules)
      "${system}: extraForwardRules missing bridge accept rule";
    assert assertTrue (lib.all (
      a: a.assertion
    ) bridgeNftCfg.assertions) "${system}: bridgeNft assertions must pass";
    assert assertTrue (
      bridgePlainCfg.networking.firewall.extraForwardRules == ""
    ) "${system}: extraForwardRules must stay empty without nftables+filterForward";
    assert assertTrue (lib.all (
      a: a.assertion
    ) bridgePlainCfg.assertions) "${system}: bridgePlain assertions must pass";
    assert assertTrue coresZeroFailed "${system}: cores = 0 must fail assertion";
    assert assertTrue directCoresZeroFailed
      "${system}: direct nix.settings.cores = 0 must fail assertion";
    assert assertTrue bridgeBadFirewallFailed
      "${system}: hostBridge + filterForward without nftables must fail assertion";
    assert assertTrue (builtins.hasContext nixConfSource)
      "${system}: nix.conf source must preserve Nix string context";
    true;

  evaluated = checkSystem "aarch64-linux" && checkSystem "x86_64-linux";
in
pkgs.runCommand "nix-nspawnery-nixos-module-check" {
  evaluated = lib.boolToString evaluated;
} (builtins.readFile ../../tools/check-nixos-module)
