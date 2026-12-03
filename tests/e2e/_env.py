"""Shared configuration for the manual end-to-end tests.

All values can be overridden with environment variables so the scripts are not
tied to this workstation's paths.
"""

import os
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]

SERVER = os.environ.get("NOTIFYHUB_SERVER", "http://localhost:3000")
CLI_BIN = os.environ.get(
    "NOTIFYHUB_CLI", str(REPO_ROOT / "crates/target/release/notifyhub-cli")
)
SERVER_BIN = os.environ.get(
    "NOTIFYHUB_SERVER_BIN", str(REPO_ROOT / "crates/target/release/notifyhub-server")
)
DB_PATH = os.environ.get(
    "NOTIFYHUB_DB", str(REPO_ROOT / "crates/data/notifyhub.db")
)
ADMIN_USER = os.environ.get("NOTIFYHUB_ADMIN_USER", "admin@notifyhub.local")
ADMIN_PASSWORD = os.environ.get("NOTIFYHUB_ADMIN_PASSWORD", "admin123")
