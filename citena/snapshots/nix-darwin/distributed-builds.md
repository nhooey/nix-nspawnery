# nix-darwin `modules/nix/default.nix` — `distributedBuilds` guard

Pinned to `nix-darwin/nix-darwin` commit `2f904fcb274fc2a2e3b297779c995e099ec3375e`.

```nix
      (mkIf (!cfg.distributedBuilds) { builders = null; })
```
