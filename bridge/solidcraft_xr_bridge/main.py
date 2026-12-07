from __future__ import annotations

import argparse
import asyncio
import json
import logging
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any

import uvicorn
from fastapi import FastAPI, HTTPException, Query, WebSocket, WebSocketDisconnect
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, Response
from watchfiles import awatch

from .discovery import APP_RON_PATH, ProjectEntry, discover_projects, project_id_for_path
from .exporter import ExportResult, SolidCraftExporter
from .mdns import BonjourAdvertiser, get_lan_ip, get_local_hostname

logger = logging.getLogger("solidcraft_xr_bridge")


class BridgeState:
    def __init__(self, port: int, extra_roots: list[Path]) -> None:
        self.port = port
        self.extra_roots = extra_roots
        self.exporter = SolidCraftExporter()
        self.advertiser = BonjourAdvertiser(port=port)
        self.projects: dict[str, ProjectEntry] = {}
        self.clients: set[WebSocket] = set()
        self.client_subscriptions: dict[WebSocket, str | None] = {}
        self._watch_task: asyncio.Task[None] | None = None
        self._watch_restart = asyncio.Event()
        self.refresh_projects()

    def refresh_projects(self) -> list[ProjectEntry]:
        entries = discover_projects(extra_roots=self.extra_roots)
        self.projects = {e.id: e for e in entries}
        return entries

    def _serialize_project(self, e: ProjectEntry) -> dict[str, Any]:
        cached = self.exporter.get_cached_meta(e.id, e.path)
        return {
            "id": e.id,
            "name": e.name,
            "display_path": e.display_path,
            "folder": e.folder,
            "modified_ms": e.modified_ms,
            "size_bytes": e.size_bytes,
            "source": e.source,
            "has_thumbnail": e.has_embedded_thumbnail or (self.exporter.cli_path is not None),
            "thumbnail_url": f"/api/projects/{e.id}/thumbnail",
            "meta_url": f"/api/projects/{e.id}/meta",
            "glb_url": f"/api/projects/{e.id}/model.glb",
            "cached_body_count": cached.body_count if cached else None,
            "cached_bbox_mm": cached.bbox_mm if cached else None,
        }

    def _serialize_export(self, e: ProjectEntry, r: ExportResult) -> dict[str, Any]:
        return {
            "id": e.id,
            "name": e.name,
            "display_path": e.display_path,
            "version": r.version,
            "quality": r.quality,
            "glb_url": f"/api/projects/{e.id}/model.glb?quality={r.quality}&v={r.version}",
            "glb_size_bytes": r.glb_size_bytes,
            "body_count": r.body_count,
            "bodies": r.bodies,
            "bbox_mm": r.bbox_mm,
            "total_mass_g": r.total_mass_g,
            "export_ms": r.export_ms,
        }

    async def broadcast(self, payload: dict[str, Any], project_id: str | None = None) -> None:
        if not self.clients:
            return
        text = json.dumps(payload)
        dead: list[WebSocket] = []
        for ws in list(self.clients):
            sub = self.client_subscriptions.get(ws)
            if project_id is not None and sub is not None and sub != project_id:
                continue
            try:
                await ws.send_text(text)
            except Exception:
                dead.append(ws)
        for ws in dead:
            self.clients.discard(ws)
            self.client_subscriptions.pop(ws, None)

    def _watched_dirs(self) -> list[Path]:
        dirs: set[Path] = set()
        for e in self.projects.values():
            if e.path.parent.is_dir():
                dirs.add(e.path.parent)
        if APP_RON_PATH.parent.is_dir():
            dirs.add(APP_RON_PATH.parent)
        for r in self.extra_roots:
            if r.is_dir():
                dirs.add(r)
        return sorted(dirs)

    async def _watch_loop(self) -> None:
        while True:
            watch_dirs = self._watched_dirs()
            if not watch_dirs:
                await asyncio.sleep(2.0)
                self.refresh_projects()
                continue
            self._watch_restart.clear()
            logger.info("Watching %d director(y/ies) for SolidCraft changes", len(watch_dirs))
            try:
                async for changes in awatch(*watch_dirs, debounce=300, stop_event=self._watch_restart):
                    sc_changed: set[Path] = set()
                    ron_changed = False
                    for _, raw_path in changes:
                        p = Path(raw_path)
                        if p.name == "app.ron":
                            ron_changed = True
                        elif p.suffix == ".sc":
                            sc_changed.add(p.resolve())

                    if ron_changed or sc_changed:
                        self.refresh_projects()
                        await self.broadcast({"type": "projects_changed"})

                    for sc_path in sc_changed:
                        if not sc_path.is_file():
                            continue
                        pid = project_id_for_path(sc_path)
                        entry = self.projects.get(pid)
                        if entry is None:
                            continue
                        # If any client is currently viewing this model (or subscribed globally), pre-export & push!
                        if any(sub in (None, pid) for sub in self.client_subscriptions.values()):
                            try:
                                result = await self.exporter.export_glb(pid, entry.path, quality="standard")
                                logger.info("Hot-reloaded %s (%d ms)", entry.name, result.export_ms)
                                await self.broadcast(
                                    {
                                        "type": "model_updated",
                                        "project_id": pid,
                                        "meta": self._serialize_export(entry, result),
                                    },
                                    project_id=pid,
                                )
                            except Exception as exc:
                                logger.warning("Auto-export failed for %s: %s", entry.name, exc)
                                await self.broadcast(
                                    {
                                        "type": "export_error",
                                        "project_id": pid,
                                        "error": str(exc),
                                    },
                                    project_id=pid,
                                )
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                logger.warning("Watcher error: %s; retrying in 2s", exc)
                await asyncio.sleep(2.0)

    def start_background(self) -> None:
        self.advertiser.start()
        self._watch_task = asyncio.create_task(self._watch_loop())

    async def stop_background(self) -> None:
        self.advertiser.stop()
        if self._watch_task is not None:
            self._watch_restart.set()
            self._watch_task.cancel()
            try:
                await self._watch_task
            except asyncio.CancelledError:
                pass
            self._watch_task = None


def create_app(port: int = 8765, extra_roots: list[Path] | None = None) -> FastAPI:
    state = BridgeState(port=port, extra_roots=extra_roots or [])

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        state.start_background()
        logger.info(
            "SolidCraft XR Bridge listening on http://%s:%d (Bonjour: %s)",
            get_lan_ip(),
            port,
            state.advertiser.instance_name,
        )
        try:
            yield
        finally:
            await state.stop_background()

    app = FastAPI(title="SolidCraft XR Bridge", version="0.1.0", lifespan=lifespan)
    app.add_middleware(
        CORSMiddleware,
        allow_origins=["*"],
        allow_methods=["*"],
        allow_headers=["*"],
    )
    app.state.bridge = state

    @app.get("/api/info")
    async def get_info() -> dict[str, Any]:
        return {
            "name": get_local_hostname(),
            "service_name": state.advertiser.instance_name,
            "version": "0.1.0",
            "ip": get_lan_ip(),
            "port": state.port,
            "solidcraft_cli": state.exporter.cli_path is not None,
            "project_count": len(state.projects),
        }

    @app.get("/api/projects")
    async def list_projects(refresh: bool = Query(default=True)) -> dict[str, Any]:
        entries = state.refresh_projects() if refresh else list(state.projects.values())
        return {
            "host": get_local_hostname(),
            "projects": [state._serialize_project(e) for e in entries],
        }

    @app.get("/api/projects/{project_id}/thumbnail")
    async def get_thumbnail(project_id: str) -> Response:
        entry = state.projects.get(project_id)
        if entry is None:
            state.refresh_projects()
            entry = state.projects.get(project_id)
        if entry is None:
            raise HTTPException(status_code=404, detail="Project not found")
        png = await state.exporter.get_thumbnail_png(project_id, entry.path)
        if png is None:
            raise HTTPException(status_code=404, detail="Thumbnail unavailable")
        return Response(
            content=png,
            media_type="image/png",
            headers={"Cache-Control": "public, max-age=30"},
        )

    @app.get("/api/projects/{project_id}/meta")
    async def get_project_meta(
        project_id: str,
        quality: str = Query(default="standard"),
        force: bool = Query(default=False),
    ) -> dict[str, Any]:
        entry = state.projects.get(project_id)
        if entry is None:
            state.refresh_projects()
            entry = state.projects.get(project_id)
        if entry is None:
            raise HTTPException(status_code=404, detail="Project not found")
        try:
            res = await state.exporter.export_glb(project_id, entry.path, quality=quality, force=force)
        except Exception as exc:
            raise HTTPException(status_code=500, detail=str(exc)) from exc
        return state._serialize_export(entry, res)

    @app.get("/api/projects/{project_id}/model.glb")
    async def get_project_glb(
        project_id: str,
        quality: str = Query(default="standard"),
    ) -> FileResponse:
        entry = state.projects.get(project_id)
        if entry is None:
            state.refresh_projects()
            entry = state.projects.get(project_id)
        if entry is None:
            raise HTTPException(status_code=404, detail="Project not found")
        try:
            res = await state.exporter.export_glb(project_id, entry.path, quality=quality)
        except Exception as exc:
            raise HTTPException(status_code=500, detail=str(exc)) from exc
        return FileResponse(
            path=res.glb_path,
            media_type="model/gltf-binary",
            filename=f"{entry.name}.glb",
            headers={
                "X-Model-Version": res.version,
                "ETag": f'"{res.version}-{res.quality}"',
            },
        )

    @app.websocket("/ws")
    async def websocket_endpoint(ws: WebSocket) -> None:
        await ws.accept()
        state.clients.add(ws)
        state.client_subscriptions[ws] = None
        await ws.send_text(
            json.dumps(
                {
                    "type": "hello",
                    "host": get_local_hostname(),
                    "ip": get_lan_ip(),
                    "port": state.port,
                }
            )
        )
        try:
            while True:
                msg = await ws.receive_text()
                try:
                    data = json.loads(msg)
                except Exception:
                    continue
                mtype = data.get("type")
                if mtype == "subscribe":
                    pid = data.get("project_id")
                    state.client_subscriptions[ws] = pid if isinstance(pid, str) and pid else None
                elif mtype == "ping":
                    await ws.send_text(json.dumps({"type": "pong"}))
        except WebSocketDisconnect:
            pass
        finally:
            state.clients.discard(ws)
            state.client_subscriptions.pop(ws, None)

    return app


def cli() -> None:
    logging.basicConfig(
        level=logging.INFO,
        format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
    )
    parser = argparse.ArgumentParser(description="SolidCraft XR Mac Companion Bridge")
    parser.add_argument("--host", default="0.0.0.0", help="Bind address (default 0.0.0.0)")
    parser.add_argument("--port", type=int, default=8765, help="Port (default 8765)")
    parser.add_argument(
        "--watch",
        action="append",
        default=[],
        help="Additional directory to scan/watch for .sc files (repeatable)",
    )
    args = parser.parse_args()
    extra_roots = [Path(p).expanduser().resolve() for p in args.watch]
    app = create_app(port=args.port, extra_roots=extra_roots)
    uvicorn.run(app, host=args.host, port=args.port, log_level="info")


if __name__ == "__main__":
    cli()
