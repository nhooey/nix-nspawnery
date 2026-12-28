{
  lib,
  modulesPath,
  ...
}:
let
  orbstackDefaultsPath = /etc/nixos/orbstack-defaults.nix;
  orbstackDefaultsPresent = builtins ? currentSystem && builtins.pathExists orbstackDefaultsPath;
in
{
  imports = [
    ./nixos.nix
    (
      if orbstackDefaultsPresent then
        orbstackDefaultsPath
      else
        "${modulesPath}/virtualisation/lxc-container.nix"
    )
  ];

  nix-nspawnery.host = {
    enable = lib.mkDefault true;
    stripKvmFeature = lib.mkDefault true;
  };

  # Under the pure-eval `lxc-container.nix` fallback, `container-config.nix` sets
  # `useHostResolvConf = mkDefault true` (priority 1000) and `useDHCP = true`,
  # tripping `systemd-resolved` assertions and `systemd.network` + `dhcpcd`
  # warnings. Priority 900 beats `mkDefault` (1000) while letting user configs
  # at normal priority (100) override cleanly without conflicting definitions.
  networking = lib.optionalAttrs (!orbstackDefaultsPresent) {
    useHostResolvConf = lib.mkOverride 900 false;
    useDHCP = lib.mkOverride 900 false;
  };
}
