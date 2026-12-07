from __future__ import annotations

import asyncio
import json
import os
import shutil
import zipfile
from dataclasses import dataclass
from pathlib import Path
from typing import Any

DEFAULT_CLI_PATHS = [
    Path("/Applications/SolidCraft.app/Contents/MacOS/solidcraft-cli"),
    Path("/opt/homebrew/bin/solidcraft-cli"),
]

VALID_QUALITIES = {"standard", "fine", "finest"}


def find_solidcraft_cli() -> Path | None:
    env = os.environ.get("SOLIDCRAFT_CLI")
    if env:
        p = Path(env)
        if p.is_file():
            return p
    for p in DEFAULT_CLI_PATHS:
        if p.is_file():
            return p
    which = shutil.which("solidcraft-cli")
    return Path(which) if which else None


@dataclass
class ExportResult:
    project_id: str
    version: str
    quality: str
    glb_path: Path
    glb_size_bytes: int
    body_count: int
    bodies: list[dict[str, Any]]
    bbox_mm: dict[str, list[float]] | None
    total_mass_g: float | None
    export_ms: int


def _compute_overall_bbox(bodies: list[dict[str, Any]]) -> dict[str, list[float]] | None:
    mins = [float("inf"), float("inf"), float("inf")]
    maxs = [float("-inf"), float("-inf"), float("-inf")]
    found = False
    for b in bodies:
        bbox = b.get("bbox")
        if not isinstance(bbox, dict):
            continue
        bmin = bbox.get("min")
        bmax = bbox.get("max")
        if not (isinstance(bmin, list) and isinstance(bmax, list) and len(bmin) == 3 and len(bmax) == 3):
            continue
        found = True
        for i in range(3):
            mins[i] = min(mins[i], float(bmin[i]))
            maxs[i] = max(maxs[i], float(bmax[i]))
    if not found:
        return None
    size = [maxs[i] - mins[i] for i in range(3)]
    center = [(mins[i] + maxs[i]) * 0.5 for i in range(3)]
    return {
        "min": [round(v, 3) for v in mins],
        "max": [round(v, 3) for v in maxs],
        "size": [round(v, 3) for v in size],
        "center": [round(v, 3) for v in center],
    }


class SolidCraftExporter:
    def __init__(self, cache_dir: Path | None = None) -> None:
        self.cli_path = find_solidcraft_cli()
        self.cache_dir = cache_dir or (Path.home() / ".cache" / "solidcraft-xr")
        self.cache_dir.mkdir(parents=True, exist_ok=True)
        self._locks: dict[str, asyncio.Lock] = {}

    def _lock_for(self, key: str) -> asyncio.Lock:
        lock = self._locks.get(key)
        if lock is None:
            lock = asyncio.Lock()
            self._locks[key] = lock
        return lock

    def _version_for_file(self, sc_path: Path) -> str:
        st = sc_path.stat()
        return f"{st.st_mtime_ns}-{st.st_size}"

    async def get_thumbnail_png(self, project_id: str, sc_path: Path) -> bytes | None:
        # Fast path: extract embedded cache/thumbnail.png from the .sc ZIP archive
        try:
            with zipfile.ZipFile(sc_path, "r") as zf:
                if "cache/thumbnail.png" in zf.namelist():
                    return zf.read("cache/thumbnail.png")
        except Exception:
            pass

        # Fallback: render via solidcraft-cli snapshot
        if self.cli_path is None:
            return None
        version = self._version_for_file(sc_path)
        thumb_path = self.cache_dir / f"{project_id}_{version}_thumb.png"
        if thumb_path.is_file():
            return thumb_path.read_bytes()

        lock = self._lock_for(f"thumb:{project_id}")
        async with lock:
            if thumb_path.is_file():
                return thumb_path.read_bytes()
            proc = await asyncio.create_subprocess_exec(
                str(self.cli_path),
                "snapshot",
                "--in",
                str(sc_path),
                "--out",
                str(thumb_path),
                "--view",
                "iso",
                "--width",
                "512",
                "--height",
                "384",
                "--no-grid",
                "--no-axes",
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE,
            )
            await proc.communicate()
            if proc.returncode == 0 and thumb_path.is_file():
                return thumb_path.read_bytes()
        return None

    def get_cached_meta(self, project_id: str, sc_path: Path, quality: str = "standard") -> ExportResult | None:
        if not sc_path.is_file():
            return None
        version = self._version_for_file(sc_path)
        glb_path = self.cache_dir / f"{project_id}_{version}_{quality}.glb"
        meta_path = self.cache_dir / f"{project_id}_{version}_{quality}.meta.json"
        if not (glb_path.is_file() and meta_path.is_file()):
            return None
        try:
            data = json.loads(meta_path.read_text(encoding="utf-8"))
            return ExportResult(
                project_id=project_id,
                version=version,
                quality=quality,
                glb_path=glb_path,
                glb_size_bytes=glb_path.stat().st_size,
                body_count=int(data.get("body_count", 0)),
                bodies=data.get("bodies", []),
                bbox_mm=data.get("bbox_mm"),
                total_mass_g=data.get("total_mass_g"),
                export_ms=int(data.get("export_ms", 0)),
            )
        except Exception:
            return None

    async def export_glb(
        self,
        project_id: str,
        sc_path: Path,
        quality: str = "standard",
        force: bool = False,
    ) -> ExportResult:
        if quality not in VALID_QUALITIES:
            quality = "standard"
        if self.cli_path is None:
            raise RuntimeError("solidcraft-cli not found on this machine")
        if not sc_path.is_file():
            raise FileNotFoundError(f"Design not found: {sc_path}")

        if not force:
            cached = self.get_cached_meta(project_id, sc_path, quality)
            if cached is not None:
                return cached

        lock = self._lock_for(f"export:{project_id}:{quality}")
        async with lock:
            if not force:
                cached = self.get_cached_meta(project_id, sc_path, quality)
                if cached is not None:
                    return cached

            version = self._version_for_file(sc_path)
            glb_path = self.cache_dir / f"{project_id}_{version}_{quality}.glb"
            meta_path = self.cache_dir / f"{project_id}_{version}_{quality}.meta.json"
            tmp_glb = self.cache_dir / f".tmp_{project_id}_{version}_{quality}.glb"

            loop = asyncio.get_running_loop()
            t0 = loop.time()
            proc = await asyncio.create_subprocess_exec(
                str(self.cli_path),
                "run",
                "--in",
                str(sc_path),
                "--out",
                str(tmp_glb),
                "--quality",
                quality,
                "--allow-errors",
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE,
            )
            stdout, stderr = await proc.communicate()
            elapsed_ms = int((loop.time() - t0) * 1000)

            if proc.returncode != 0 or not tmp_glb.is_file():
                tmp_glb.unlink(missing_ok=True)
                err_text = stderr.decode("utf-8", errors="replace").strip()
                raise RuntimeError(f"solidcraft-cli export failed (rc={proc.returncode}): {err_text}")

            tmp_glb.replace(glb_path)

            raw_measure: dict[str, Any] = {}
            try:
                raw_measure = json.loads(stdout.decode("utf-8", errors="replace"))
            except Exception:
                raw_measure = {}

            raw_bodies = raw_measure.get("bodies", [])
            compact_bodies = [
                {
                    "name": b.get("name", "Body"),
                    "material": b.get("material", "Default"),
                    "mass_g": round(float(b["mass_g"]), 2) if "mass_g" in b else None,
                    "bbox": b.get("bbox"),
                }
                for b in raw_bodies
                if isinstance(b, dict)
            ]
            bbox_mm = _compute_overall_bbox(raw_bodies)
            total = raw_measure.get("total", {})
            total_mass_g = round(float(total["mass_g"]), 2) if isinstance(total, dict) and "mass_g" in total else None

            meta_payload = {
                "project_id": project_id,
                "version": version,
                "quality": quality,
                "body_count": int(raw_measure.get("body_count", len(compact_bodies))),
                "bodies": compact_bodies,
                "bbox_mm": bbox_mm,
                "total_mass_g": total_mass_g,
                "export_ms": elapsed_ms,
            }
            meta_path.write_text(json.dumps(meta_payload), encoding="utf-8")

            # Prune older cached versions of the same project/quality
            for old in self.cache_dir.glob(f"{project_id}_*_{quality}.*"):
                if old not in (glb_path, meta_path):
                    old.unlink(missing_ok=True)

            return ExportResult(
                project_id=project_id,
                version=version,
                quality=quality,
                glb_path=glb_path,
                glb_size_bytes=glb_path.stat().st_size,
                body_count=meta_payload["body_count"],
                bodies=compact_bodies,
                bbox_mm=bbox_mm,
                total_mass_g=total_mass_g,
                export_ms=elapsed_ms,
            )
