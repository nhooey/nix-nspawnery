{
  config,
  lib,
  pkgs,
  ...
}:
let
  inherit (lib)
    elem
    hasPrefix
    mkDefault
    mkEnableOption
    mkIf
    mkOption
    optional
    splitString
    types
    unique
    ;

  cfg = config.nix-nspawnery.remoteBuilder;

  isOrbStack = cfg.preset == "orbstack";

  effectiveHostName =
    if cfg.hostName != null then
      cfg.hostName
    else if isOrbStack then
      "127.0.0.1"
    else
      cfg.name;

  effectivePort =
    if cfg.port != null then
      cfg.port
    else if isOrbStack then
      32222
    else
      22;

  effectiveSshUser = if cfg.sshUser != null then cfg.sshUser else cfg.name;

  effectiveSupportedFeatures = unique (cfg.supportedFeatures ++ optional cfg.enableKvm "kvm");

  hasWhitespaceOrControl = s: s != null && builtins.match ".*[[:space:]\r\n].*" s != null;

  normalizeSlashes =
    s: builtins.replaceStrings [ "//" ] [ "/" ] (builtins.replaceStrings [ "//" ] [ "/" ] s);

  isForbiddenSecretPath =
    pathStr:
    if pathStr == null then
      false
    else
      let
        norm = normalizeSlashes pathStr;
        segments = splitString "/" pathStr;
      in
      builtins.hasContext pathStr
      || hasWhitespaceOrControl pathStr
      || hasPrefix "~" pathStr
      || hasPrefix "//" pathStr
      || elem ".." segments
      || hasPrefix builtins.storeDir norm
      || hasPrefix "/nix/store" norm;

  renderedSshConfig = pkgs.replaceVars cfg.templateFile {
    inherit (cfg) name;
    hostName = effectiveHostName;
    port = toString effectivePort;
    sshUser = effectiveSshUser;
    identityFileLine =
      if cfg.sshKey != null then
        "  IdentityFile ${cfg.sshKey}"
      else
        "  # IdentityFile unset (using SSH daemon default)";
    knownHostsLine =
      if cfg.knownHostsFile != null then
        "  UserKnownHostsFile ${cfg.knownHostsFile}"
      else
        "  # UserKnownHostsFile unset (using system known_hosts)";
  };
in
{
  options.nix-nspawnery.remoteBuilder = {
    enable = mkEnableOption "declarative macOS remote Linux builder for sandboxed systemd-nspawn NixOS tests";

    name = mkOption {
      type = types.strMatching "^[A-Za-z0-9._-]+$";
      default = "nspawn-builder";
      description = "SSH Host alias and `/etc/ssh/ssh_config.d/100-<name>.conf` drop-in name.";
    };

    preset = mkOption {
      type = types.enum [
        "custom"
        "orbstack"
      ];
      default = "orbstack";
      description = ''
        Transport preset. `"orbstack"` targets OrbStack's loopback SSH endpoint
        (`127.0.0.1:32222`) routing `User <vm>` directly without `sshd` inside
        the VM.
      '';
    };

    hostName = mkOption {
      type = types.nullOr (types.strMatching "^[^[:space:]\r\n]+$");
      default = null;
      description = "Remote SSH hostname or IP (defaults to `127.0.0.1` for `orbstack`, else `name`).";
    };

    port = mkOption {
      type = types.nullOr types.port;
      default = null;
      description = "Remote SSH port (defaults to `32222` for `orbstack`, else `22`).";
    };

    sshUser = mkOption {
      type = types.nullOr (types.strMatching "^[^[:space:]\r\n]+$");
      default = null;
      description = "Remote SSH username (defaults to `name`, matching OrbStack VM routing).";
    };

    sshKey = mkOption {
      type = types.nullOr types.str;
      default = null;
      description = ''
        Absolute local filesystem path to the SSH private key used by
        `nix-daemon` (`root`). Rejects Nix string context, `/nix/store`,
        `..` segments, whitespace/newlines, and leading `~`.
      '';
    };

    knownHostsFile = mkOption {
      type = types.nullOr types.str;
      default = null;
      description = ''
        Absolute local filesystem path to an SSH `known_hosts` file (for example
        the OrbStack SSH `known_hosts` path). Rejects Nix string context,
        `/nix/store`, `..` segments, whitespace/newlines, and leading `~`.
      '';
    };

    systems = mkOption {
      type = types.listOf types.str;
      default = [ "aarch64-linux" ];
      description = "Linux target systems built by this remote builder.";
    };

    maxJobs = mkOption {
      type = types.ints.positive;
      default = 4;
      description = "Maximum concurrent jobs delegated to this builder.";
    };

    speedFactor = mkOption {
      type = types.ints.positive;
      default = 2;
      description = "Relative scheduling speed factor for `nix.buildMachines`.";
    };

    supportedFeatures = mkOption {
      type = types.listOf types.str;
      default = [
        "nixos-test"
        "uid-range"
        "devnet"
        "big-parallel"
        "benchmark"
      ];
      description = ''
        System features advertised in `/etc/nix/machines`. Deliberately omits
        `"kvm"` unless `enableKvm = true`.
      '';
    };

    mandatoryFeatures = mkOption {
      type = types.listOf types.str;
      default = [ ];
      description = "Mandatory features required for Nix to schedule builds on this builder.";
    };

    enableKvm = mkOption {
      type = types.bool;
      default = false;
      description = "Append `\"kvm\"` to `supportedFeatures` when targeting a KVM-capable remote Linux host.";
    };

    buildersUseSubstitutes = mkOption {
      type = types.bool;
      default = true;
      description = "Set `nix.settings.builders-use-substitutes = true` so the builder fetches closures from caches directly.";
    };

    templateFile = mkOption {
      type = types.path;
      default = ./templates/ssh-builder.conf;
      description = "Standalone SSH config drop-in template rendered with `pkgs.replaceVars`.";
    };
  };

  config = mkIf cfg.enable {
    assertions = [
      {
        assertion = !(isForbiddenSecretPath cfg.sshKey);
        message = "nix-nspawnery.remoteBuilder.sshKey must be a clean absolute local filesystem path (never /nix/store, Nix string context, .., whitespace, or ~/).";
      }
      {
        assertion = !(isForbiddenSecretPath cfg.knownHostsFile);
        message = "nix-nspawnery.remoteBuilder.knownHostsFile must be a clean absolute local filesystem path (never /nix/store, Nix string context, .., whitespace, or ~/).";
      }
      {
        assertion = cfg.sshKey == null || hasPrefix "/" cfg.sshKey;
        message = "nix-nspawnery.remoteBuilder.sshKey must be an absolute path starting with `/`.";
      }
      {
        assertion = cfg.knownHostsFile == null || hasPrefix "/" cfg.knownHostsFile;
        message = "nix-nspawnery.remoteBuilder.knownHostsFile must be an absolute path starting with `/`.";
      }
    ];

    nix = {
      distributedBuilds = true;
      settings.builders-use-substitutes = mkDefault cfg.buildersUseSubstitutes;
      buildMachines = [
        (
          {
            hostName = cfg.name;
            protocol = "ssh-ng";
            sshUser = effectiveSshUser;
            inherit (cfg)
              systems
              maxJobs
              speedFactor
              mandatoryFeatures
              ;
            supportedFeatures = effectiveSupportedFeatures;
          }
          // lib.optionalAttrs (cfg.sshKey != null) {
            inherit (cfg) sshKey;
          }
        )
      ];
    };

    environment.etc."ssh/ssh_config.d/100-${cfg.name}.conf".source = renderedSshConfig;
  };
}
