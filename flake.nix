{
  description = "Declarative host-capability reconciler and Nix modules for sandboxed systemd-nspawn NixOS container integration tests";

  inputs = {
    # Track nixos-unstable for current pkgs.testers.runNixOSTest container
    # support, JDK 25, and citena parity.
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";

    flake-parts = {
      url = "github:hercules-ci/flake-parts";
      inputs.nixpkgs-lib.follows = "nixpkgs";
    };

    systems.url = "github:nix-systems/default";

    citena = {
      url = "github:nhooey/citena";
      inputs = {
        clj-nix.follows = "clj-nix";
        flake-parts.follows = "flake-parts";
        nixpkgs.follows = "nixpkgs";
        systems.follows = "systems";
      };
    };

    clj-nix = {
      url = "github:jlesquembre/clj-nix";
      inputs = {
        nixpkgs.follows = "nixpkgs";
        devshell.follows = "";
      };
    };

    hextra = {
      url = "github:imfing/hextra";
      flake = false;
    };
  };

  outputs =
    {
      self,
      nixpkgs,
      flake-parts,
      systems,
      citena,
      clj-nix,
      hextra,
    }@inputs:
    flake-parts.lib.mkFlake { inherit inputs; } {
      systems = import systems;

      imports = [
        flake-parts.flakeModules.partitions
      ];

      partitionedAttrs = {
        checks = "dev";
        devShells = "dev";
        formatter = "dev";
      };

      partitions.dev = {
        extraInputsFlake = ./dev;
        module = {
          imports = [ ./dev/flake-module.nix ];
        };
      };

      flake = {
        nixosModules = {
          nspawn-host = import ./nix/modules/nixos.nix;
          orbstack-nspawn-host = import ./nix/modules/nixos-orbstack.nix;
          default = self.nixosModules.nspawn-host;
        };

        darwinModules = {
          nspawn-remote-builder = import ./nix/modules/darwin.nix;
          default = self.darwinModules.nspawn-remote-builder;
        };
      };

      perSystem =
        {
          lib,
          pkgs,
          ...
        }:
        let
          toolchain = import ./nix/toolchain.nix { inherit pkgs; };
          appVersion = lib.strings.trim (builtins.readFile ./resources/nix-nspawnery/VERSION);

          appSrc = lib.fileset.toSource {
            root = ./.;
            fileset = lib.fileset.unions [
              ./citena
              ./deps.edn
              ./deps-lock.json
              ./resources
              ./src
            ];
          };

          baseCljModule = {
            jdk = toolchain.pinnedJdk;
            projectSrc = appSrc;
            name = "io.github.nhooey/nix-nspawnery";
            version = appVersion;
            main-ns = "nix-nspawnery.cli";
          };

          nix-nspawnery-jvm = clj-nix.lib.mkCljApp {
            inherit pkgs;
            modules = [
              (
                baseCljModule
                // {
                  customJdk.enable = false;
                  nativeImage.enable = false;
                }
              )
            ];
          };

          nix-nspawnery-leyden-jar = pkgs.runCommand "nix-nspawnery-leyden-jar-${appVersion}" {
            appJvm = nix-nspawnery-jvm;
          } (builtins.readFile ./tools/stage-leyden-jar);

          nix-nspawnery-leyden = pkgs.runCommand "nix-nspawnery-leyden-${appVersion}" {
            appLeydenJar = nix-nspawnery-leyden-jar;
            pinnedJdk = toolchain.pinnedJdk;
            runtimeShell = pkgs.runtimeShell;
            wrapperTemplate = ./tools/leyden-wrapper.sh.in;
            meta.mainProgram = "nix-nspawnery";
          } (builtins.readFile ./tools/build-leyden);

          pagesSrc = lib.fileset.toSource {
            root = ./.;
            fileset = lib.fileset.unions [
              ./README.md
              ./site
              ./tools/build-pages
            ];
          };

          pages =
            pkgs.runCommand "nix-nspawnery-pages-${appVersion}"
              {
                src = pagesSrc;
                nativeBuildInputs = [ pkgs.hugo ];
              }
              ''
                mkdir -p "$TMPDIR/themes"
                ln -s "${hextra}" "$TMPDIR/themes/hextra"
                bash "${pagesSrc}/tools/build-pages" \
                  --source "${pagesSrc}" \
                  --config "${pagesSrc}/site/hugo.yaml" \
                  --themes-dir "$TMPDIR/themes" \
                  --out "$out"
              '';

          supportsGraal = !(pkgs.stdenv.hostPlatform.isDarwin && pkgs.stdenv.hostPlatform.isx86_64);

          nix-nspawnery-graal = clj-nix.lib.mkCljApp {
            inherit pkgs;
            modules = [
              (
                baseCljModule
                // {
                  customJdk.enable = false;
                  nativeImage = {
                    enable = true;
                    extraNativeImageBuildArgs = [
                      "--initialize-at-build-time"
                      "-H:+ReportExceptionStackTraces"
                    ];
                  };
                }
              )
            ];
          };
          defaultCli = if supportsGraal then nix-nspawnery-graal else nix-nspawnery-leyden;
        in
        {
          packages = {
            inherit
              nix-nspawnery-jvm
              nix-nspawnery-leyden
              pages
              ;
            nix-nspawnery = defaultCli;
            default = defaultCli;
          }
          // lib.optionalAttrs supportsGraal {
            inherit nix-nspawnery-graal;
          };

          legacyPackages = lib.optionalAttrs pkgs.stdenv.hostPlatform.isLinux {
            tests.nspawn-chaos-smoke = import ./nix/tests/nspawn-chaos-smoke.nix {
              inherit pkgs;
            };
          };
        };
    };
}
