# nix-darwin `modules/nix/linux-builder.nix` — `supportedFeatures` default

Pinned to `nix-darwin/nix-darwin` commit `2f904fcb274fc2a2e3b297779c995e099ec3375e`.

```nix
    supportedFeatures = mkOption {
      type = types.listOf types.str;
      default = [
        "kvm"
        "benchmark"
        "big-parallel"
      ];
      defaultText = literalExpression ''[ "kvm" "benchmark" "big-parallel" ]'';
```
