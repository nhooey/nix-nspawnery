{
  citenaPkg,
  citenaSchemas,
  depsCache,
  pinnedClojure,
  pinnedJdk,
  pkgs,
  sentencePerLineBin,
  src,
}:
pkgs.runCommand "nix-nspawnery-citena-catalog-check" {
  inherit
    citenaSchemas
    depsCache
    sentencePerLineBin
    src
    ;
  nativeBuildInputs = [
    citenaPkg
    pinnedClojure
    pinnedJdk
    pkgs.check-jsonschema
  ];
} (builtins.readFile ../../tools/check-citena-catalog)
