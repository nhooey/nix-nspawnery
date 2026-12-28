# nix-nspawnery

Declarative host-capability reconciler and Nix modules for running sandboxed `systemd-nspawn` NixOS container integration tests across Linux and macOS.

Plans live in `plans/`.
Project skills are declared in `.agents/skills.yaml` and reconciled into `.agents/skills/` via `agent-skills-nix`.
