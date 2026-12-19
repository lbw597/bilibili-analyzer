"""Small JSON persistence helpers used for crash-safe local result files."""
import json
import os
import tempfile
from typing import Any


def atomic_write_json(path: str, data: Any, *, indent: int | None = 2) -> None:
    """Write JSON through a same-directory temporary file and replace atomically."""
    directory = os.path.dirname(os.path.abspath(path))
    os.makedirs(directory, exist_ok=True)
    fd, tmp_path = tempfile.mkstemp(
        prefix=f".{os.path.basename(path)}.", suffix=".tmp", dir=directory,
    )
    try:
        with os.fdopen(fd, "w", encoding="utf-8", newline="") as handle:
            json.dump(data, handle, ensure_ascii=False, indent=indent)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(tmp_path, path)
    finally:
        try:
            os.unlink(tmp_path)
        except FileNotFoundError:
            pass


def load_json(path: str, default: Any = None) -> Any:
    """Load JSON and return default when a file is absent, corrupt, or unreadable."""
    try:
        with open(path, "r", encoding="utf-8") as handle:
            return json.load(handle)
    except (OSError, json.JSONDecodeError):
        return default
