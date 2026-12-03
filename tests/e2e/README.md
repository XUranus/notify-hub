# Manual end-to-end tests

These scripts are developer-run end-to-end, fault-injection, and stress tests.
They are **not** part of `cargo test` or the Android unit tests and are not run by
CI.

| Script | Purpose |
| --- | --- |
| `fault_test.py` | Server restart, JWT expiry, listener restart, reconnect storms, durability, concurrent senders, large messages. Some cases use `iptables`/`tc` and need root. |
| `mode_switch_test.py` | Poll / SSE / WS mode transitions, rapid switching, overlapping connections. |
| `stress_test.py` | Sequential, concurrent, burst, and sustained send load plus DB/server metrics. |
| `stress_test_all_modes.py` | Sends the same load through each transport and compares delivery. |
| `stress_test.sh` | Shell version of the load test; needs `curl`, `jq`, and `sqlite3`. |

The scripts expect a running server and built CLI. By default they use the
paths from this checkout, but every value can be overridden:

```bash
export NOTIFYHUB_SERVER=http://localhost:3000
export NOTIFYHUB_CLI=$PWD/crates/target/release/notifyhub-cli
export NOTIFYHUB_SERVER_BIN=$PWD/crates/target/release/notifyhub-server
export NOTIFYHUB_DB=$PWD/crates/data/notifyhub.db
export NOTIFYHUB_ADMIN_USER=admin@notifyhub.local
export NOTIFYHUB_ADMIN_PASSWORD=admin123
```

Python dependencies:

```bash
python3 -m pip install -r tests/e2e/requirements.txt
```

Examples:

```bash
python3 tests/e2e/stress_test.py
python3 tests/e2e/mode_switch_test.py
python3 tests/e2e/stress_test_all_modes.py
sudo python3 tests/e2e/fault_test.py
tests/e2e/stress_test.sh
```

These tests send real messages, may restart the local server, and in the fault
suite may modify local firewall/qdisc state. Do not point them at a production
instance.
