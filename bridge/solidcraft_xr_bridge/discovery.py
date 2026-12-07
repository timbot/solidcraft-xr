from __future__ import annotations

import hashlib
import os
import re
import zipfile
from dataclasses import dataclass
from pathlib import Path
from typing import Iterable

APP_RON_PATH = Path.home() / "Library" / "Application Support" / "SolidCraft" / "app.ron"

DEFAULT_SCAN_ROOTS = [
    Path.home() / "repos",
    Path.home() / "scratch",
    Path.home() / "Documents",
    Path.home() / "Desktop",
]

SKIP_DIR_NAMES = {
    ".git",
    ".gradle",
    ".venv",
    "venv",
    "node_modules",
    "build",
    "target",
    "dist",
    "__pycache__",
    "Library",
    "miniconda3",
    ".cache",
}

RECENT_SC_RE = re.compile(r'\\?"(/[^"\\]+?\.sc)\\?"')


@dataclass(frozen=True)
class ProjectEntry:
    id: str
    name: str
    path: Path
    display_path: str
    folder: str
    modified_ms: int
    size_bytes: int
    source: str  # "recent" or "scan"
    has_embedded_thumbnail: bool


def project_id_for_path(path: Path) -> str:
    return hashlib.sha1(str(path.resolve()).encode("utf-8")).hexdigest()[:12]


def _display_path(path: Path) -> str:
    home = str(Path.home())
    s = str(path)
    if s.startswith(home):
        return "~" + s[len(home):]
    return s


def _has_embedded_thumbnail(path: Path) -> bool:
    try:
        with zipfile.ZipFile(path, "r") as zf:
            return "cache/thumbnail.png" in zf.namelist()
    except Exception:
        return False


def read_recent_sc_paths(app_ron: Path = APP_RON_PATH) -> list[Path]:
    if not app_ron.is_file():
        return []
    try:
        text = app_ron.read_text(encoding="utf-8", errors="ignore")
    except OSError:
        return []
    seen: set[Path] = set()
    results: list[Path] = []
    for match in RECENT_SC_RE.finditer(text):
        p = Path(match.group(1))
        try:
            resolved = p.resolve()
        except OSError:
            continue
        if resolved not in seen and resolved.is_file():
            seen.add(resolved)
            results.append(resolved)
    return results


def scan_sc_paths(roots: Iterable[Path], max_depth: int = 6) -> list[Path]:
    found: list[Path] = []
    for root in roots:
        if not root.is_dir():
            continue
        root_depth = len(root.parts)
        for dirpath, dirnames, filenames in os.walk(root):
            cur = Path(dirpath)
            depth = len(cur.parts) - root_depth
            # Prune unwanted dirs and excessive depth in-place
            dirnames[:] = [
                d for d in dirnames
                if d not in SKIP_DIR_NAMES and not d.startswith(".") and depth < max_depth
            ]
            for fn in filenames:
                if fn.endswith(".sc"):
                    p = (cur / fn).resolve()
                    if p.is_file():
                        found.append(p)
    return found


def discover_projects(
    extra_roots: Iterable[Path] = (),
    include_defaults: bool = True,
) -> list[ProjectEntry]:
    roots: list[Path] = []
    if include_defaults:
        roots.extend(DEFAULT_SCAN_ROOTS)
    roots.extend(extra_roots)

    by_path: dict[Path, str] = {}
    recent_order: dict[Path, int] = {}

    for idx, p in enumerate(read_recent_sc_paths()):
        by_path[p] = "recent"
        recent_order[p] = idx

    for p in scan_sc_paths(roots):
        by_path.setdefault(p, "scan")

    entries: list[ProjectEntry] = []
    for path, source in by_path.items():
        try:
            st = path.stat()
        except OSError:
            continue
        entries.append(
            ProjectEntry(
                id=project_id_for_path(path),
                name=path.stem,
                path=path,
                display_path=_display_path(path),
                folder=_display_path(path.parent),
                modified_ms=int(st.st_mtime * 1000),
                size_bytes=st.st_size,
                source=source,
                has_embedded_thumbnail=_has_embedded_thumbnail(path),
            )
        )

    # Sort recent files first (in recency order), then scanned files by modified_ms desc
    entries.sort(
        key=lambda e: (
            0 if e.source == "recent" else 1,
            recent_order.get(e.path, 999999),
            -e.modified_ms,
            e.name.lower(),
        )
    )
    return entries
