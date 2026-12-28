{ pkgs }:
let
  baseTest = pkgs.testers.runNixOSTest {
    name = "nspawn-chaos-smoke";

    skipTypeCheck = false;
    skipLint = false;

    # Container names stay <= 10 characters so run-nspawn keeps host veth names
    # (`alpha-eth1`, `beta-eth1`) under the 15-character Linux IFNAMSIZ limit.
    containers = {
      alpha = {
        environment.systemPackages = [ pkgs.iputils ];
      };
      beta = {
        environment.systemPackages = [ pkgs.iputils ];
      };
    };

    testScript = builtins.readFile ../../tests/nspawn/chaos_smoke.py;
  };
in
baseTest.overrideTestDerivation (old: {
  nativeBuildInputs = (old.nativeBuildInputs or [ ]) ++ [
    pkgs.iproute2
    pkgs.nftables
  ];
})
