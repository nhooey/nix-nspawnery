# Decisions — Host capability reconciler

## Reuse and dependency verification

| Sub-capability | Tier | Pinned library / tool | Verified public API entry point |
| --- | --- | --- | --- |
| Citation anchoring, 4-state drift detection, policy gates, privacy redaction, and doc composition | 2 | `io.github.nhooey/citena` (`github:nhooey/citena` + pinned Git SHA in `deps.edn`) | `citena.api/{load-project,verify,build,compose,pin}`, `citena.policy/evaluate-policies`, `citena.privacy/redact-provenance`, `citena.result/{ok,err,let-ok,collect}` |
| Empirical observation ledgers (3-state `confirmed`/`changed`/`inconclusive` with `artifact_hashes`) | 2 | `io.github.nhooey/citena` (`citena.ledger` + `ledger.schema.json`) | `citena.ledger/{validate-ledger,evaluate-ledger,evaluate-entry}` |
| Offline Draft 2020-12 JSON Schema export, consumer schema bundling, and validation | 2 | `citena` `packages.<system>.schemas` + `citena schema bundle` + `pkgs.check-jsonschema` | `citena.api/{export-schemas,bundle-schema}`, `citena schema bundle --check`, `check-jsonschema --check-metaschema --schemafile` |
| Strict YAML 1.2 parsing/emission, shipped-defaults merging, and closed schema validation | 2 / 4 | `citena.yaml`, `dev.weavejester/medley`, `metosin/malli` (transitively pinned with `citena`) | `citena.yaml/{parse-string,emit-string}`, `medley.core/deep-merge`, `malli.core/{schema,decode,explain}`, `malli.error/with-error-messages` |
| Hardened bounded subprocess execution, canonical JSON, CLI dispatch, and binary discovery | 2 / 4 | `citena.shell.proc`, `citena.hash`, `org.babashka/cli`, `cheshire/cheshire`, `babashka/fs` (transitively pinned with `citena`) | `citena.shell.proc/{validate-argv,scrub-env,read-bounded-drain,destroy-process-tree!}`, `citena.hash/canonical-json`, `babashka.cli/dispatch`, `cheshire.core/parse-string`, `babashka.fs/which` |
| Sandboxed Linux container integration test execution | 1 | `nixpkgs` `pkgs.testers.runNixOSTest` | `pkgs.testers.runNixOSTest` (`containers.<name>`, `requiredFeatures`, `testScript = builtins.readFile ...`, built-in `ty`/`ruff` checks) |
| NixOS container host, Nix daemon sandbox settings, and module evaluation | 1 | Upstream NixOS modules (`boot.enableContainers`, `nix.settings`, `networking.firewall`) + `nixpkgs.lib` | `nix.settings.{experimental-features,auto-allocate-uids,use-cgroups,system-features,extra-system-features,extra-sandbox-paths}`, `networking.firewall.{filterForward,extraForwardRules}`, `nixpkgs.lib.nixosSystem`, `builtins.hasContext` |
| macOS remote Linux builder and SSH configuration | 1 | Upstream `nix-darwin` modules + `nixpkgs.lib` | `nix.distributedBuilds`, `nix.buildMachines`, `nix.linux-builder.*`, `environment.etc."ssh/ssh_config.d/..."`, `lib.evalModules`, `builtins.hasContext` |
| Host Nix daemon and remote-builder observation | 1 | Installed `nix` CLI | `nix config show --json`, `nix store info --store <uri> --json` |
| Flake composition, devshell, formatting, sentence-per-line linting, and Clojure packaging | 2 / 4 | `flake-parts`, `numtide/devshell`, `numtide/treefmt-nix`, `github:nhooey/document-skills`, `clj-nix`, `clojure-repl-nix` | `flake-parts.lib.mkFlake`, `flake-parts.flakeModules.partitions`, `document-skills.packages.<system>.markdown-sentence-per-line`, `clj-nix.lib.mkCljApp` |
| Pure 4-capability host predicate evaluator, declarative plan IR, and humble terminal tree/table renderer | 5 | Bespoke `nix-nspawnery` pure core (`nix_nspawnery.reconcile`, `nix_nspawnery.ir`, `nix_nspawnery.render`) | `reconcile/evaluate`, `reconcile/resolve`, `ir/build-view`, `render/render-tree` (compromise disclosed below) |

### Tier 5 disclosure: pure host capability evaluator, plan IR, and humble terminal renderer

- **What was researched:** Upstream `nixpkgs` `testers.runNixOSTest`, `nixos/modules/profiles/nix-builder.nix`, `nix-darwin` `modules/nix/{default,linux-builder}.nix`, `nix config show --json`, `nix store info --json`, and local estate libraries (`citena.api`, `citena.defaults`, `citena.shell.proc`, `citena.cli`).
- **Why higher tiers did not fit:**
  - `citena.defaults/resolve-config` is closed to `citena`'s own `resources/citena/defaults.yaml` schema and cannot validate `nix-nspawnery`'s application config (so `nix_nspawnery.defaults` reuses `citena.yaml`, `medley.core/deep-merge`, and `malli` directly).
  - Upstream NixOS and `nix-darwin` modules apply host configuration once chosen, and `citena` manages evidence and composition, but no built-in or third-party tool combines cross-OS host capability observation, interactive/agent backend preference resolution, and `citena`-backed option-tree rendering.
  - `citena.cli` keeps small pure table formatting helpers inline without a third-party TUI framework, and adding a full TUI library for static tree/table output would add unnecessary Graal/JVM surface.
- **Compromise taken:** Keep bespoke code small and pure behind `reconcile` (4-capability evaluation + resolution), `ir` (typed presentation model), and `render` (decision-free humble terminal tree/table projection), driven strictly by data from `catalog/` and `resources/nix-nspawnery/defaults.yaml`, while delegating evidence, YAML 1.2, schema bundling, subprocess containment, canonical JSON, and privacy redaction to Tier 2 `citena`.

## CLI language choice

- **Decision:** Write the `nix-nspawnery` CLI and catalog composer in Clojure packaged via `clj-nix`, consuming `io.github.nhooey/citena` directly as a Tier 2 Clojure library (`citena.api`, `citena.yaml`, `citena.ledger`, `citena.privacy`, `citena.result`, `citena.shell.proc`, `citena.hash`).
- **Drivers:** Matches the functional-first language rule for applications and CLI tools, eliminates shelling out to `citena` for schema validation, YAML 1.2 parsing, privacy redaction, and doc composition, and reuses the exact `flake-parts` + `partitions.dev` + `clj-nix` + `clojure-repl-nix` estate architecture.

### Alternatives Considered

- **Babashka:** Rejected as primary runtime because `citena` depends on JVM libraries (`snakeyaml-engine`, `commonmark`, `java-json-canonicalization`, `jsoup`, `java-diff-utils`) that cannot be required directly in Babashka without shelling out to the `citena` CLI.
- **Rust:** Offers faster native cold start, but forces either shelling out to `citena` or duplicating YAML 1.2, JSON Schema, observation ledger, and privacy-redaction logic across a second language boundary.

## Default packaged binary variant

- **Decision:** Export `nix-nspawnery-jvm` as `packages.<system>.default` (matching `citena`'s `flake.nix`), while exposing `nix-nspawnery-leyden` and `nix-nspawnery-graal` as optional fast-start variants.
- **Drivers:** Keeps initial Nix builds fast and free of GraalVM reflection-config churn while preserving AOT-safe static dispatch (`babashka/cli`, zero `requiring-resolve`) so Leyden and Graal native-image builds work out of the box.

### Alternatives Considered

- **Default directly to GraalVM `native-image`:** Rejected as initial default because Graal builds add heavy compile time and require tracing-agent metadata maintenance before the CLI surface stabilizes.

## Exit code contract for needs-preference

- **Decision:** Use exit code `0` for `observe`, `config show`, `ready`, single-path `resolve`/`plan`, and passing `verify`; `1` for capability or verification failure in `verify`; `2` for CLI usage, schema, config, unknown/rejected backend, or I/O error; and `3` for `needs-preference` (multiple valid backends and no saved preference).
- **Drivers:** Mirrors `citena`'s `0`/`1`/`2` convention and lets coding agents and shell wrappers distinguish "host needs a backend choice" from a runtime or verification failure without scraping prose.

### Alternatives Considered

- **Exit `0` with a JSON field only:** Rejected because non-JSON human or shell invocations could not distinguish `ready` from `needs-preference` via `$?`.
- **Exit `1` for `needs-preference`:** Rejected because it conflates a normal preference prompt with a failed capability check or smoke test.

## Nix module option namespaces: `nix-nspawnery.host` and `nix-nspawnery.remoteBuilder`

- **Decision:** Expose NixOS options under `nix-nspawnery.host.*` (`nix/modules/nixos.nix`) and `nix-darwin` options under `nix-nspawnery.remoteBuilder.*` (`nix/modules/darwin.nix`).
- **Drivers:** `nix-nspawnery` configures host Nix daemon capabilities, optional container bridges, and remote build machines rather than running a standalone background daemon, so a symmetric top-level `nix-nspawnery.*` namespace avoids misclassifying host configuration under `services.*` while matching both platforms cleanly.

### Alternatives Considered

- **`services.nix-nspawnery` on NixOS:** Rejected because `services.*` implies a managed systemd service unit rather than Nix daemon and kernel-capability settings, and has no symmetric counterpart on `nix-darwin`.
- **`virtualisation.nspawnery`:** Rejected because `nix-darwin` has no `virtualisation.*` namespace for remote builders.

## Catalog schema bundling, pure core IR, and single-source README composition

- **Decision:** Keep all `citena` core manifests strictly standard inside `catalog/` (`citena.yaml`, `sources.yaml` with inline witnesses and zero standalone `witnesses.yaml`, `citations.yaml`, `ledger.yaml` for empirical observations, pure core IR `document.yaml`, and vendored public snapshots under `catalog/snapshots/`), validate `catalog/backends.yaml` against `schemas/backends.schema.json` bundled offline via `citena schema bundle`, and compose `README.md` via `tools/compose-readme` calling `citena.api/build` with `:primary-output {:path "README.md" :transform ...}`.
- **Drivers:**
  - `citena`'s `read-project-dir` and `packages.<system>.schemas` do not define a standalone `witnesses.yaml` or `backends.yaml`; witnesses live inline in `sources.yaml`, and `citena schema bundle` exists specifically to let consumer schemas compose `urn:citena:schema:defs#/$defs/...` offline.
  - Keeping `catalog/document.yaml` restricted to core `citena` IR node kinds allows both standalone `citena verify --project catalog --public-only --strict --source ...` and `citena`'s stock `ir.schema.json` to validate it without requiring custom `:leaf-handlers` in the standalone `citena` CLI.
  - Vendoring public upstream doc/code snapshots under `catalog/snapshots/` with `web_doc`/`git_blob` witnesses (never `local_file`, which fails `--public-only`) enables full offline 4-state drift detection without falling back to `--graph-only`.

### Alternatives Considered

- **Custom IR extension leaf (`kind: backend_matrix`) inside `catalog/document.yaml`:** Rejected because standalone `citena verify` CLI does not accept custom `:leaf-handlers` and stock `ir.schema.json` rejects non-core node kinds.
- **Duplicate backend tables inside `catalog/document.yaml` for raw `citena build` CLI:** Rejected because duplicating option tables across `backends.yaml` and `document.yaml` breaks single-source-of-truth guarantees between the CLI and `README.md`.
- **Use `--graph-only` in `nix flake check`:** Rejected because `--graph-only` sets `:skip-drift? true` and disables hash/anchor drift verification on pinned upstream claims.

## Smoke test placement outside default `checks.<linux-system>`

- **Decision:** Export the 5-second container chaos smoke test at `legacyPackages.<linux-system>.tests.nspawn-chaos-smoke` rather than `checks.<linux-system>`.
- **Drivers:** `pkgs.testers.runNixOSTest` with `containers.<name>` requires `nixos-test` and `uid-range` (plus `/dev/net` for VDE tap bridging and `devnet` for hybrid VM+container runs) on the Linux Nix daemon; placing it in default `checks` would break `nix flake check` on stock Linux machines and standard CI runners.

### Alternatives Considered

- **Place in `checks.<linux-system>`:** Rejected because `nix flake check` must stay green on stock Linux and macOS hosts without requiring pre-configured `uid-range`/`devnet`.
- **Separate sub-flake under `tests/`:** Rejected because relative `path:./subdir` sub-flake inputs fail when locked through intermediate flakes (`NixOS/nix#14762`).

## Dual-stack `nft bridge` drop, `CONFIG_BRIDGE_NETFILTER`, and `run-nspawn` veth naming

- **Decision:** Require dual-stack matching (`ether type { ip, ip6 }`) and `<= 10`-character container names (`alpha`, `beta`) in `nspawn-chaos-smoke`, and gate host-bridge `networking.firewall.extraForwardRules` in `nixosModules.nspawn-host` on `config.networking.nftables.enable && config.networking.firewall.filterForward`.
- **Drivers:**
  - `nixos/lib/testing/network.nix` populates both IPv4 (`192.168.<vlan>.<n>`) and IPv6 (`2001:db8:<vlan>::<n>`) in `/etc/hosts`, so IPv4-only bridge drops allow silent IPv6 fallback.
  - `run_nspawn/__init__.py` truncates and hashes any `<container>-<iface>` host veth name exceeding the 15-character Linux `IFNAMSIZ` limit (`f"{name[:8]}-{sha256[:6]}"`), so container names `<= 10` characters keep `<name>-eth1` predictable while downstream caveats document the hash rule.
  - `nixos/modules/services/networking/firewall.nix` asserts `filterForward -> networking.nftables.enable` and `firewall-nftables.nix` only emits `extraForwardRules` when `filterForward` is true under `nftables`.

### Alternatives Considered

- **IPv4-only `nft bridge` drop rules:** Rejected because dual-stack clients silently fall back to IPv6, producing false negatives in asymmetric partition tests.
- **Disabling IPv6 globally inside containers:** Rejected because downstream services should be tested under realistic dual-stack networking.
- **Unconditionally setting `networking.firewall.extraForwardRules`:** Rejected because hosts using the default `iptables` firewall backend ignore it and enabling `filterForward` without `networking.nftables.enable` triggers a NixOS assertion failure.

## Non-waking macOS VM probes and local SSH key boundaries

- **Decision:** Order macOS `observe` probes to query `orbctl status` and `orbctl list --format json` before probing `/etc/nix/machines` via `nix store info --store <uri> --json` (skipping stopped OrbStack VMs), and type `nix-darwin` SSH private key options (`sshKey`, `knownHostsFile`) as local `types.str` paths with explicit assertions forbidding `/nix/store` prefixes and leading `~/`.
- **Drivers:**
  - Connecting over SSH to OrbStack's loopback port (`127.0.0.1:32222`) automatically boots a stopped VM, violating strictly read-only, non-waking host observation.
  - On macOS, `nix-daemon` executes as `root` (`HOME=/var/root`), so literal `~/` in `/etc/ssh/ssh_config.d/` resolves to the wrong home directory, and typing private key paths as `types.path` would copy secrets into world-readable `/nix/store`.

### Alternatives Considered

- **Probe every `/etc/nix/machines` entry directly with `nix store info`:** Rejected because it silently wakes stopped OrbStack VMs and risks interactive SSH prompts without `NIX_SSHOPTS="-o BatchMode=yes -o ConnectTimeout=5"`.
- **Use `types.path` or `~/.orbstack/ssh/...` in `darwinModules.nspawn-remote-builder`:** Rejected because `types.path` copies private keys into `/nix/store` and `~` expands under `/var/root` for `nix-daemon`.
