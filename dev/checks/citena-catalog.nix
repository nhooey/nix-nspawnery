{
  citenaPkg,
  citenaSchemas,
  pkgs,
  sentencePerLineBin,
  src,
}:
pkgs.runCommand "nix-nspawnery-citena-catalog-check" {
  inherit
    citenaSchemas
    sentencePerLineBin
    src
    ;
  nativeBuildInputs = [
    citenaPkg
    pkgs.check-jsonschema
  ];
} (builtins.readFile ../../tools/check-citena-catalog)
