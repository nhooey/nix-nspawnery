"""Pure core unit tests for `scripts/bootstrap`."""

from __future__ import annotations

import importlib.machinery
import importlib.util
import sys
import unittest
from pathlib import Path

BOOTSTRAP_PATH = Path(__file__).resolve().parents[2] / "scripts" / "bootstrap"
_loader = importlib.machinery.SourceFileLoader("bootstrap_mod", str(BOOTSTRAP_PATH))
_spec = importlib.util.spec_from_loader("bootstrap_mod", _loader)
assert _spec is not None
mod = importlib.util.module_from_spec(_spec)
sys.modules["bootstrap_mod"] = mod
_loader.exec_module(mod)

EMPTY_PREFS = mod.Preferences()


def make_req(
    *,
    mode: str = "plan",
    provider_override: str | None = None,
    vm_override: str | None = None,
    arch_override: str = "auto",
    skip_brew_upgrade: bool = False,
    verify: bool = False,
) -> mod.Request:
    return mod.Request(
        mode=mode,
        provider_override=provider_override,
        vm_override=vm_override,
        arch_override=arch_override,
        config_path="examples/orbstack-nixos.nix",
        lima_template="template:nixos",
        prefs_path="/tmp/test-bootstrap.json",
        skip_brew_upgrade=skip_brew_upgrade,
        verify=verify,
        non_interactive=True,
        as_json=True,
        flake_ref="github:nhooey/nix-nspawnery",
    )


def make_snapshot(
    *,
    os_name: str = "darwin",
    host_arch: str = "arm64",
    brew_available: bool = True,
    orbstack_cask_installed: bool = True,
    orbstack_version: str | None = "2.3.2",
    orbstack_outdated: bool = False,
    orbctl_available: bool = True,
    orbstack_running: bool = True,
    orbstack_vms: tuple[mod.VmInfo, ...] = (),
    lima_formula_installed: bool = False,
    lima_version: str | None = None,
    lima_outdated: bool = False,
    limactl_available: bool = False,
    lima_vms: tuple[mod.VmInfo, ...] = (),
    saved_prefs: mod.Preferences = EMPTY_PREFS,
) -> mod.HostSnapshot:
    return mod.HostSnapshot(
        os_name=os_name,
        host_arch=host_arch,
        brew_available=brew_available,
        orbstack_cask_installed=orbstack_cask_installed,
        orbstack_version=orbstack_version,
        orbstack_outdated=orbstack_outdated,
        orbctl_available=orbctl_available,
        orbstack_running=orbstack_running,
        orbstack_vms=orbstack_vms,
        lima_formula_installed=lima_formula_installed,
        lima_version=lima_version,
        lima_outdated=lima_outdated,
        limactl_available=limactl_available,
        lima_vms=lima_vms,
        saved_prefs=saved_prefs,
    )


class BootstrapPureCoreTest(unittest.TestCase):
    def test_semver_parsing_and_minimum_gate(self) -> None:
        self.assertEqual(mod.parse_semver("2.3.2_12345"), (2, 3, 2))
        self.assertTrue(mod.version_meets_minimum("2.3.0"))
        self.assertFalse(mod.version_meets_minimum("2.2.9"))

    def test_parse_orbctl_and_limactl_lists(self) -> None:
        orb_raw = (
            '[{"name":"dev-nixos","state":"running","image":{"distro":"nixos","arch":"arm64"}},'
            '{"name":"ubuntu-box","state":"stopped","image":{"distro":"ubuntu","arch":"arm64"}}]'
        )
        self.assertEqual(
            mod.nixos_vms(mod.parse_orbctl_list_json(orb_raw)),
            (
                mod.VmInfo(
                    name="dev-nixos", distro="nixos", arch="arm64", state="running"
                ),
            ),
        )
        lima_raw = (
            '{"name":"lima-nspawn","status":"Running","arch":"aarch64"}\n'
            '{"name":"default","status":"Stopped","arch":"aarch64"}\n'
        )
        self.assertEqual(
            [vm.name for vm in mod.parse_limactl_list_jsonl(lima_raw)],
            ["lima-nspawn", "default"],
        )

    def test_fresh_macos_with_neither_provider_exits_3_for_provider_choice(
        self,
    ) -> None:
        snap = make_snapshot(
            orbstack_cask_installed=False,
            orbstack_version=None,
            orbctl_available=False,
            orbstack_running=False,
        )
        outcome = mod.reconcile(snap, make_req())
        self.assertIsInstance(outcome, mod.NeedsProviderChoice)
        assert isinstance(outcome, mod.NeedsProviderChoice)
        self.assertEqual(outcome.exit_code, 3)
        self.assertEqual(
            [pid for pid, _, _ in outcome.options], ["orbstack", "lima-vz"]
        )

    def test_explicit_orbstack_on_fresh_macos_plans_install_and_vm(self) -> None:
        snap = make_snapshot(
            orbstack_cask_installed=False,
            orbstack_version=None,
            orbctl_available=False,
            orbstack_running=False,
        )
        outcome = mod.reconcile(
            snap, make_req(provider_override="orbstack", verify=True)
        )
        self.assertIsInstance(outcome, mod.PlanOutcome)
        assert isinstance(outcome, mod.PlanOutcome)
        self.assertEqual(outcome.provider, "orbstack")
        self.assertEqual(
            [a.kind for a in outcome.actions],
            [
                "install-orbstack",
                "launch-orbstack",
                "save-preference",
                "create-vm",
                "verify-vm",
            ],
        )

    def test_explicit_lima_vz_on_fresh_macos_plans_brew_install_and_vz_vm(self) -> None:
        snap = make_snapshot(
            orbstack_cask_installed=False,
            orbstack_version=None,
            orbctl_available=False,
            orbstack_running=False,
        )
        outcome = mod.reconcile(
            snap, make_req(provider_override="lima-vz", verify=True)
        )
        self.assertIsInstance(outcome, mod.PlanOutcome)
        assert isinstance(outcome, mod.PlanOutcome)
        self.assertEqual(outcome.provider, "lima-vz")
        self.assertEqual(outcome.vm_name, "lima-nspawn")
        self.assertEqual(
            [a.kind for a in outcome.actions],
            ["install-lima", "save-preference", "create-vm", "verify-vm"],
        )
        create_action = next(a for a in outcome.actions if a.kind == "create-vm")
        self.assertIn("--vm-type=vz", create_action.command)

    def test_existing_nixos_vms_without_preference_exits_3_no_duplication(self) -> None:
        snap = make_snapshot(
            orbstack_vms=(
                mod.VmInfo(
                    name="my-nixos", distro="nixos", arch="arm64", state="stopped"
                ),
                mod.VmInfo(
                    name="work-nixos", distro="nixos", arch="arm64", state="running"
                ),
            )
        )
        outcome = mod.reconcile(snap, make_req())
        self.assertIsInstance(outcome, mod.NeedsVmChoice)
        assert isinstance(outcome, mod.NeedsVmChoice)
        self.assertEqual(outcome.exit_code, 3)
        self.assertEqual(
            [vm.name for vm in outcome.candidates], ["my-nixos", "work-nixos"]
        )

    def test_saved_preference_reuses_existing_vm_without_duplicating(self) -> None:
        snap = make_snapshot(
            orbstack_vms=(
                mod.VmInfo(
                    name="my-nixos", distro="nixos", arch="arm64", state="running"
                ),
            ),
            saved_prefs=mod.Preferences(
                provider="orbstack", vm_name="my-nixos", arch="arm64"
            ),
        )
        outcome = mod.reconcile(snap, make_req())
        self.assertIsInstance(outcome, mod.PlanOutcome)
        assert isinstance(outcome, mod.PlanOutcome)
        self.assertEqual(outcome.status, "ready")
        self.assertTrue(outcome.vm_exists)
        self.assertEqual(outcome.actions, ())

    def test_outdated_orbstack_below_2_3_0_forces_upgrade(self) -> None:
        snap = make_snapshot(
            orbstack_version="2.2.5",
            orbstack_outdated=True,
            orbstack_vms=(
                mod.VmInfo(
                    name="my-nixos", distro="nixos", arch="arm64", state="running"
                ),
            ),
            saved_prefs=mod.Preferences(
                provider="orbstack", vm_name="my-nixos", arch="arm64"
            ),
        )
        outcome = mod.reconcile(snap, make_req(skip_brew_upgrade=True))
        self.assertIsInstance(outcome, mod.PlanOutcome)
        assert isinstance(outcome, mod.PlanOutcome)
        self.assertEqual([a.kind for a in outcome.actions], ["upgrade-orbstack"])

    def test_non_darwin_host_fails_with_exit_2(self) -> None:
        snap = make_snapshot(os_name="linux")
        outcome = mod.reconcile(snap, make_req())
        self.assertIsInstance(outcome, mod.ErrorOutcome)
        assert isinstance(outcome, mod.ErrorOutcome)
        self.assertEqual(outcome.exit_code, 2)
        self.assertEqual(outcome.code, "host/unsupported-os")

    def test_subcommand_cli_parser_accepts_status_plan_apply_verify(self) -> None:
        parser = mod.build_arg_parser()
        ns_status = parser.parse_args(["status", "--json"])
        self.assertEqual(ns_status.command, "status")
        self.assertTrue(ns_status.as_json)

        ns_apply = parser.parse_args(
            ["apply", "--provider", "orbstack", "--vm", "orbstack-nspawn", "--verify"]
        )
        self.assertEqual(ns_apply.command, "apply")
        self.assertEqual(ns_apply.provider_override, "orbstack")
        self.assertEqual(ns_apply.vm_override, "orbstack-nspawn")
        self.assertTrue(ns_apply.verify)

        ns_verify = parser.parse_args(["verify", "--provider", "lima-vz", "--json"])
        self.assertEqual(ns_verify.command, "verify")
        self.assertEqual(ns_verify.provider_override, "lima-vz")
        self.assertTrue(ns_verify.as_json)


if __name__ == "__main__":
    unittest.main()
