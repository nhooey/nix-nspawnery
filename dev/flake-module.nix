{
  inputs,
  self,
  ...
}:
{
  imports = [
    inputs.clojure-repl-nix.flakeModules.default
    inputs.devshell.flakeModule
    inputs.treefmt-nix.flakeModule
  ];

  perSystem =
    {
      lib,
      pkgs,
      system,
      ...
    }:
    let
      toolchain = import ../nix/toolchain.nix { inherit pkgs; };
      inherit (toolchain) pinnedJdk pinnedClojure;
      cljPkgs = pkgs.extend inputs.clj-nix.overlays.default;
      sentencePerLine = inputs.document-skills.packages.${system}.markdown-sentence-per-line;
      sentencePerLineCheck = pkgs.writeShellApplication {
        name = "nix-nspawnery-markdown-sentence-per-line";
        runtimeInputs = [
          pkgs.babashka
          sentencePerLine
        ];
        text = ''exec bb ${../tools/markdown-sentence-per-line-check.clj} "$@"'';
      };

      depsCache = cljPkgs.mk-deps-cache {
        clojure = pinnedClojure;
        jdk = pinnedJdk;
        lockfile = ../deps-lock.json;
      };

      cljSrc = lib.fileset.toSource {
        root = ../.;
        fileset = lib.fileset.unions [
          ../.clj-kondo
          ../.cljfmt.edn
          ../README.md
          ../citena
          ../deps.edn
          ../nix/tests
          ../resources
          ../schemas
          ../src
          ../test
          ../tests
          ../tests.edn
          ../tools
        ];
      };

      pythonSrc = lib.fileset.toSource {
        root = ../.;
        fileset = lib.fileset.unions [
          ../examples
          ../scripts
          ../tests/python
        ];
      };

      mkConformanceCheck =
        {
          name,
          pkg,
          verifyLeydenAot ? false,
        }:
        pkgs.runCommand "nix-nspawnery-conformance-${name}" (
          {
            appBin = "${pkg}/bin/nix-nspawnery";
            nativeBuildInputs = [
              pkgs.gnugrep
              pkgs.jq
            ];
          }
          // lib.optionalAttrs verifyLeydenAot {
            verifyLeydenAot = "1";
          }
        ) (builtins.readFile ../tools/check-conformance-cli);
    in
    {
      clojureRepl = {
        enable = true;
        aliases = "-M:test:dev";
        clojurePackage = pinnedClojure;
        junit = {
          enable = true;
          projectName = "nix-nspawnery";
        };
      };

      checks = {
        citena-catalog = import ./checks/citena-catalog.nix {
          inherit
            depsCache
            pinnedClojure
            pinnedJdk
            pkgs
            ;
          citenaPkg = inputs.citena.packages.${system}.citena;
          citenaSchemas = inputs.citena.packages.${system}.schemas;
          sentencePerLineBin = lib.getExe sentencePerLineCheck;
          src = cljSrc;
        };

        clj-kondo = pkgs.runCommand "nix-nspawnery-clj-kondo" {
          citenaSrc = inputs.citena;
          src = cljSrc;
          nativeBuildInputs = [ pkgs.clj-kondo ];
        } (builtins.readFile ../tools/check-clj-kondo);

        conformance-jvm = mkConformanceCheck {
          name = "jvm";
          pkg = self.packages.${system}.nix-nspawnery-jvm;
        };

        conformance-leyden = mkConformanceCheck {
          name = "leyden";
          pkg = self.packages.${system}.nix-nspawnery-leyden;
          verifyLeydenAot = true;
        };

        darwin-module = import ./checks/darwin-module.nix {
          inherit lib pkgs;
          darwinModule = self.darwinModules.nspawn-remote-builder;
        };

        nixos-module = import ./checks/nixos-module.nix {
          inherit lib pkgs;
          inherit (inputs) nixpkgs;
          nixosModule = self.nixosModules.nspawn-host;
          orbstackNixosModule = self.nixosModules.orbstack-nspawn-host;
        };

        pages = pkgs.runCommand "nix-nspawnery-pages-check" {
          pagesPkg = self.packages.${system}.pages;
          nativeBuildInputs = [ pkgs.gnugrep ];
        } (builtins.readFile ../tools/check-pages);

        python-bootstrap-tests = pkgs.runCommand "nix-nspawnery-python-bootstrap-tests" {
          src = pythonSrc;
          nativeBuildInputs = [ pkgs.python3 ];
        } (builtins.readFile ../tools/check-python-tests);

        sentence-per-line-canary = pkgs.runCommand "nix-nspawnery-sentence-per-line-canary" {
          fixture = ../test/fixtures/markdown/gfm-alert-canary.md;
          nativeBuildInputs = [
            sentencePerLine
            pkgs.gnugrep
          ];
        } ''bash ${../tools/check-sentence-per-line-canary} "$fixture"'';

        tests = pkgs.runCommand "nix-nspawnery-tests" {
          inherit depsCache;
          src = cljSrc;
          nativeBuildInputs = [
            pinnedClojure
            pinnedJdk
          ];
        } (builtins.readFile ../tools/check-tests);
      }
      // lib.optionalAttrs (self.packages.${system} ? nix-nspawnery-graal) {
        conformance-graal = mkConformanceCheck {
          name = "graal";
          pkg = self.packages.${system}.nix-nspawnery-graal;
        };
      };

      devshells.default = {
        devshell = {
          name = "nix-nspawnery";
          motd = ''
            {bold}{14}Entering nix-nspawnery dev shell{reset}
            Run {bold}menu{reset} to list available commands.
          '';
          startup.link-jdk.text = ''
            ln -sfn ${pinnedJdk} "$PRJ_ROOT/nix-jdk"
          '';
        };

        packages = [
          cljPkgs.deps-lock
          inputs.citena.packages.${system}.citena
          pkgs.babashka
          pkgs.check-jsonschema
          pkgs.clj-kondo
          pkgs.cljfmt
          pkgs.git
          pkgs.jq
          pkgs.ruff
        ];

        commands = [
          # build
          {
            category = "build";
            command = ''nix build .#default "$@"'';
            help = "Build the default nix-nspawnery CLI package";
            name = "build-cli";
          }
          {
            category = "build";
            command = ''nix build .#nix-nspawnery-graal "$@"'';
            help = "Build the GraalVM native-image nix-nspawnery package";
            name = "build-graal";
          }
          {
            category = "build";
            command = ''nix build .#nix-nspawnery-leyden "$@"'';
            help = "Build the JDK 25 Project Leyden AOT cache package";
            name = "build-leyden";
          }

          # dev
          {
            category = "dev";
            command = ''exec "$PRJ_ROOT/tools/compose-readme" "$@"'';
            help = "Compose README.md from the Citena backend catalog";
            name = "compose-readme";
          }
          {
            category = "dev";
            command = "nix fmt";
            help = "Format Nix, Clojure, YAML, Python, and Markdown files";
            name = "fmt";
          }
          {
            category = "dev";
            command = ''clj-kondo --copy-configs --dependencies --skip-lint --lint "$(clojure -Spath)" && clj-kondo --lint src test'';
            help = "Lint Clojure source and test namespaces";
            name = "lint";
          }
          {
            category = "dev";
            command = "clojure -M:test";
            help = "Run Kaocha unit and property tests";
            name = "tests";
          }
          {
            category = "dev";
            command = ''exec "$PRJ_ROOT/tools/update-deps" "$@"'';
            help = "Regenerate deps-lock.json from deps.edn";
            name = "update-deps";
          }
          {
            category = "dev";
            command = "nix flake update";
            help = "Update root flake.lock inputs";
            name = "update-flake";
          }

          # verify
          {
            category = "verify";
            command = "nix flake check";
            help = "Run all flake checks";
            name = "check-flake";
          }
        ];
      };

      treefmt = {
        projectRootFile = "flake.nix";
        programs = {
          cljfmt.enable = true;
          nixfmt.enable = true;
          ruff-check.enable = true;
          ruff-format.enable = true;
          rumdl-check.enable = true;
          yamlfmt.enable = true;
        };
        settings = {
          global.excludes = [ "citena/snapshots/**" ];
          formatter.markdown-sentence-per-line = {
            command = lib.getExe sentencePerLineCheck;
            includes = [ "*.md" ];
          };
        };
      };
    };
}
