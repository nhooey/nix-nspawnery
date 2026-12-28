import re
import subprocess


def run_host(cmd: list[str]) -> str:
    result = subprocess.run(cmd, check=True, capture_output=True, text=True)
    return result.stdout


def extract_avg_rtt_ms(ping_output: str) -> float:
    match = re.search(
        r"rtt min/avg/max/mdev = [0-9.]+/([0-9.]+)/[0-9.]+/[0-9.]+ ms",
        ping_output,
    )
    assert match is not None, f"Could not parse ping RTT from:\n{ping_output}"
    return float(match.group(1))


start_all()
alpha.wait_for_unit("multi-user.target")
beta.wait_for_unit("multi-user.target")

# 1. Baseline dual-stack connectivity across the private sandbox bridge
alpha.succeed("ping -4 -c 1 -W 2 beta")
alpha.succeed("ping -6 -c 1 -W 2 beta")
beta.succeed("ping -4 -c 1 -W 2 alpha")

# 2. Hard link partition (ip link down / up) on beta-eth1
run_host(["ip", "link", "set", "beta-eth1", "down"])
try:
    alpha.fail("ping -4 -c 1 -W 1 beta")
    beta.fail("ping -4 -c 1 -W 1 alpha")
finally:
    run_host(["ip", "link", "set", "beta-eth1", "up"])

alpha.succeed("ping -4 -c 1 -W 2 beta")
beta.succeed("ping -4 -c 1 -W 2 alpha")

# 3. Asymmetric dual-stack nft bridge drop (verify both IPv4 and IPv6 are dropped)
run_host(["nft", "add", "table", "bridge", "nspawn_chaos"])
try:
    run_host(
        [
            "nft",
            "add",
            "chain",
            "bridge",
            "nspawn_chaos",
            "forward",
            "{ type filter hook forward priority 0; policy accept; }",
        ]
    )
    run_host(
        [
            "nft",
            "add",
            "rule",
            "bridge",
            "nspawn_chaos",
            "forward",
            "iifname",
            "alpha-eth1",
            "oifname",
            "beta-eth1",
            "ether",
            "type",
            "{ ip, ip6 }",
            "drop",
        ]
    )
    alpha.fail("ping -4 -c 1 -W 1 beta")
    alpha.fail("ping -6 -c 1 -W 1 beta")
finally:
    run_host(["nft", "delete", "table", "bridge", "nspawn_chaos"])

alpha.succeed("ping -4 -c 1 -W 2 beta")
alpha.succeed("ping -6 -c 1 -W 2 beta")

# 4. tc netem latency and packet loss injection + teardown (-c 10 keeps all-drop < 1e-7)
run_host(
    [
        "tc",
        "qdisc",
        "add",
        "dev",
        "alpha-eth1",
        "root",
        "netem",
        "delay",
        "100ms",
        "loss",
        "20%",
    ]
)
try:
    delayed_out = alpha.succeed("ping -4 -c 10 -i 0.1 -W 2 beta")
    avg_rtt = extract_avg_rtt_ms(delayed_out)
    assert avg_rtt >= 80.0, f"Expected >= 80ms netem RTT, got {avg_rtt}ms"
finally:
    run_host(["tc", "qdisc", "del", "dev", "alpha-eth1", "root"])

clean_out = alpha.succeed("ping -4 -c 3 -i 0.1 -W 2 beta")
clean_rtt = extract_avg_rtt_ms(clean_out)
assert clean_rtt < 50.0, f"Expected clean RTT < 50ms after teardown, got {clean_rtt}ms"
