{
  lib,
  pkgs,
  darwinModule,
}:
let
  inherit (lib) mkOption types;

  # Minimal nix-darwin stub harness defining the exact upstream options consumed
  # by `nix/modules/darwin.nix` so evaluation runs purely on Linux and Darwin.
  darwinStub = {
    options = {
      assertions = mkOption {
        type = types.listOf (
          types.submodule {
            options = {
              assertion = mkOption { type = types.bool; };
              message = mkOption { type = types.str; };
            };
          }
        );
        default = [ ];
      };

      nix = {
        distributedBuilds = mkOption {
          type = types.bool;
          default = false;
        };

        settings = mkOption {
          type = types.attrsOf types.anything;
          default = { };
        };

        buildMachines = mkOption {
          type = types.listOf types.anything;
          default = [ ];
        };
      };

      environment.etc = mkOption {
        type = types.attrsOf (
          types.submodule {
            options.source = mkOption { type = types.path; };
          }
        );
        default = { };
      };
    };
  };

  evalDarwin =
    extraModules:
    lib.evalModules {
      specialArgs = { inherit pkgs; };
      modules = [
        darwinStub
        darwinModule
      ]
      ++ extraModules;
    };

  assertTrue = cond: msg: if cond then true else throw "darwin-module check failed: ${msg}";

  # 1. OrbStack preset (default non-KVM)
  orbEval = evalDarwin [
    {
      nix-nspawnery.remoteBuilder = {
        enable = true;
        name = "orb-nixos";
        preset = "orbstack";
        sshKey = "/var/root/.ssh/orbstack_ed25519";
        knownHostsFile = "/var/root/.ssh/orbstack_known_hosts";
      };
    }
  ];
  orbCfg = orbEval.config;
  orbMachine = builtins.head orbCfg.nix.buildMachines;
  orbSshDrv = orbCfg.environment.etc."ssh/ssh_config.d/100-orb-nixos.conf".source;

  # 2. Custom remote Linux builder with KVM opted in (and deduplicated)
  remoteEval = evalDarwin [
    {
      nix-nspawnery.remoteBuilder = {
        enable = true;
        name = "lan-builder";
        preset = "custom";
        hostName = "builder.example.internal";
        port = 2222;
        sshUser = "nixbuild";
        systems = [ "x86_64-linux" ];
        supportedFeatures = [
          "nixos-test"
          "uid-range"
          "devnet"
          "kvm"
        ];
        enableKvm = true;
      };
    }
  ];
  remoteCfg = remoteEval.config;
  remoteMachine = builtins.head remoteCfg.nix.buildMachines;
  remoteSshDrv = remoteCfg.environment.etc."ssh/ssh_config.d/100-lan-builder.conf".source;

  # 3. Negative assertions: /nix/store, //nix/store, .., context, whitespace, and ~/ must fail
  assertRejectedKey =
    sshKey:
    lib.any (a: !a.assertion && lib.hasInfix "sshKey" a.message)
      (evalDarwin [
        {
          nix-nspawnery.remoteBuilder = {
            enable = true;
            inherit sshKey;
          };
        }
      ]).config.assertions;

  tildeKnownHostsRejected =
    lib.any (a: !a.assertion && lib.hasInfix "knownHostsFile" a.message)
      (evalDarwin [
        {
          nix-nspawnery.remoteBuilder = {
            enable = true;
            knownHostsFile = "~/.orbstack/ssh/known_hosts";
          };
        }
      ]).config.assertions;

  pureChecks =
    assert assertTrue orbCfg.nix.distributedBuilds "distributedBuilds must be true";
    assert assertTrue orbCfg.nix.settings.builders-use-substitutes
      "builders-use-substitutes must be true";
    assert assertTrue (orbMachine.protocol == "ssh-ng") "protocol must be ssh-ng";
    assert assertTrue (
      orbMachine.hostName == "orb-nixos"
    ) "buildMachine hostName must match SSH Host alias";
    assert assertTrue (
      orbMachine.sshUser == "orb-nixos"
    ) "orbstack preset sshUser must default to name";
    assert assertTrue (lib.elem "nixos-test" orbMachine.supportedFeatures)
      "nixos-test feature required";
    assert assertTrue (lib.elem "uid-range" orbMachine.supportedFeatures) "uid-range feature required";
    assert assertTrue (lib.elem "devnet" orbMachine.supportedFeatures) "devnet feature required";
    assert assertTrue (!(lib.elem "kvm" orbMachine.supportedFeatures)) "kvm must be omitted by default";
    assert assertTrue (lib.all (a: a.assertion) orbCfg.assertions) "orbstack assertions must pass";
    assert assertTrue (builtins.hasContext "${
      orbSshDrv
    }") "rendered SSH drop-in must preserve Nix string context";
    assert assertTrue (lib.elem "kvm" remoteMachine.supportedFeatures) "enableKvm must append kvm";
    assert assertTrue (
      (lib.length (lib.filter (f: f == "kvm") remoteMachine.supportedFeatures)) == 1
    ) "kvm feature must be deduplicated";
    assert assertTrue (remoteMachine.systems == [ "x86_64-linux" ]) "custom systems must apply";
    assert assertTrue (lib.all (
      a: a.assertion
    ) remoteCfg.assertions) "custom remote assertions must pass";
    assert assertTrue (assertRejectedKey "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-key")
      "/nix/store sshKey must fail";
    assert assertTrue (assertRejectedKey "//nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-key")
      "//nix/store sshKey must fail";
    assert assertTrue (assertRejectedKey "/tmp/../nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-key")
      ".. traversal sshKey must fail";
    assert assertTrue (assertRejectedKey "${
      ../../nix/modules/templates/ssh-builder.conf
    }") "string-context sshKey must fail";
    assert assertTrue (assertRejectedKey "/var/root/key\nProxyCommand sh") "newline sshKey must fail";
    assert assertTrue (assertRejectedKey "~/.orbstack/ssh/id_ed25519") "~/ sshKey must fail";
    assert assertTrue tildeKnownHostsRejected "~/ knownHostsFile must fail";
    true;
in
pkgs.runCommand "nix-nspawnery-darwin-module-check" {
  inherit orbSshDrv remoteSshDrv;
  pureChecks = lib.boolToString pureChecks;
  nativeBuildInputs = [ pkgs.gnugrep ];
} (builtins.readFile ../../tools/check-darwin-module)
