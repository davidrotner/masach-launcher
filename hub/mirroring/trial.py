"""Explicit opt-in registration of the 3.0 mirroring trial on the real hub.

Nothing here runs by default.  A caller must either set
``HubConfig.mirroring_trial_enabled = True`` explicitly or call
``install_mirroring_trial(...)`` on the real hub network application.  The
installer composes the existing authenticated control/signaling routes with a
fixed, narrow same-origin static allowlist for the Safari sender trial files.

Only the six files required by ``sender.html`` are served, from fixed literal
routes under ``/mirroring-trial/safari/``.  No directories, listings, tests,
docs, source trees, or arbitrary files are exposed.  The sender document keeps
the normal hub security headers and adds only the same-origin
``display-capture=(self)`` permission plus the blob media source already
declared by its own CSP meta tag.  No media capture, relay, recording, logging,
or persistence lives here.
"""

from __future__ import annotations

import os
import stat
from pathlib import Path
from typing import Any, Callable

from aiohttp import web

from ..config import HubConfig
from ..util import ApiError
from ..web import apply_security_headers
from .coordinator import MirroringCoordinator
from .routes import (
    MIRRORING_MONITOR_INTERVAL_SECONDS,
    MirroringRouteService,
    install_mirroring_routes,
)

SAFARI_TRIAL_PREFIX = "/mirroring-trial/safari/"
SAFARI_TRIAL_DOCUMENT = "sender.html"
SAFARI_TRIAL_FILES: dict[str, str] = {
    "sender.html": "text/html; charset=utf-8",
    "styles.css": "text/css; charset=utf-8",
    "sender.mjs": "text/javascript; charset=utf-8",
    "sender-api.mjs": "text/javascript; charset=utf-8",
    "sender-core.mjs": "text/javascript; charset=utf-8",
    "core.mjs": "text/javascript; charset=utf-8",
}

# Keeps every normal hub CSP directive and adds only the media source required
# by the sender's own HTML meta policy (local <video> / blob preview); scripts,
# styles, and network connections remain same-origin only.
TRIAL_SENDER_CSP = (
    "default-src 'self'; script-src 'self'; style-src 'self'; "
    "img-src 'self' data:; media-src 'self' blob:; font-src 'self'; "
    "connect-src 'self'; object-src 'none'; base-uri 'none'; "
    "frame-ancestors 'none'; form-action 'none'"
)
TRIAL_SENDER_PERMISSIONS_POLICY = (
    "camera=(), microphone=(), geolocation=(), display-capture=(self)"
)

_TRIAL_APP_KEY: web.AppKey[MirroringRouteService] = web.AppKey(
    "masach_mirroring_trial_service", MirroringRouteService
)


def _read_allowlisted_file(root: Path, name: str) -> bytes | None:
    if name not in SAFARI_TRIAL_FILES:
        return None
    try:
        root_stat = os.lstat(root)
    except OSError:
        return None
    if stat.S_ISLNK(root_stat.st_mode) or not stat.S_ISDIR(root_stat.st_mode):
        return None
    target = root / name
    try:
        entry = os.lstat(target)
    except OSError:
        return None
    if stat.S_ISLNK(entry.st_mode) or not stat.S_ISREG(entry.st_mode):
        return None
    try:
        base = root.resolve(strict=True)
        resolved = target.resolve(strict=True)
        if resolved.parent != base:
            return None
    except OSError:
        return None
    try:
        with open(resolved, "rb") as handle:
            return handle.read()
    except OSError:
        return None


def _register_safari_files(
    app: web.Application,
    config: HubConfig,
    safari_dir: Path,
) -> None:
    root = Path(safari_dir)
    for name in SAFARI_TRIAL_FILES:
        mime_type = SAFARI_TRIAL_FILES[name]
        is_document = name == SAFARI_TRIAL_DOCUMENT

        async def handle(
            request: web.Request,
            *,
            _name: str = name,
            _mime: str = mime_type,
            _document: bool = is_document,
        ) -> web.Response:
            # The real NetworkWeb middleware already enforces these; repeat
            # them fail-closed in case this installer is mounted elsewhere.
            if not request.secure:
                raise ApiError("forbidden", status=403)
            host = request.headers.get("Host")
            if not host or host != config.expected_host:
                raise ApiError("host_not_allowed")
            origin = request.headers.get("Origin")
            if origin is not None and origin != config.public_origin:
                raise ApiError("origin_not_allowed")
            data = _read_allowlisted_file(root, _name)
            if data is None:
                raise ApiError("not_found")
            body = data if request.method != "HEAD" else b""
            resp = web.Response(
                body=body,
                headers={
                    "Content-Type": _mime,
                    "Content-Length": str(len(data)),
                },
            )
            if _document:
                resp.headers["Content-Security-Policy"] = TRIAL_SENDER_CSP
                resp.headers["Permissions-Policy"] = (
                    TRIAL_SENDER_PERMISSIONS_POLICY
                )
            apply_security_headers(resp)
            return resp

        app.router.add_get(
            SAFARI_TRIAL_PREFIX + name,
            handle,
            allow_head=True,
        )


def install_mirroring_trial(
    app: web.Application,
    hub: Any,
    config: HubConfig,
    *,
    coordinator: MirroringCoordinator | None = None,
    clock: Callable[[], float] | None = None,
    monitor_interval_seconds: float = MIRRORING_MONITOR_INTERVAL_SECONDS,
    safari_dir: Path | None = None,
) -> MirroringRouteService:
    """Explicitly install the 3.0 mirroring trial on a real hub network app.

    Installs the existing authenticated phone/TV control and signaling routes
    plus fixed same-origin routes for the required Safari sender files only.
    ``app`` must be the real ``NetworkWeb(...).app()`` application and the call
    must happen before ``HubServer.start()``.  This is disabled by default and
    raises ``RuntimeError`` if the trial is already installed on ``app``.
    """
    if not isinstance(app, web.Application):
        raise TypeError("app must be an aiohttp.web.Application")
    if not isinstance(config, HubConfig):
        raise TypeError("config must be a HubConfig")
    if _TRIAL_APP_KEY in app:
        raise RuntimeError("mirroring trial is already installed on this app")
    if safari_dir is not None and not isinstance(safari_dir, (str, os.PathLike)):
        raise TypeError("safari_dir must be a path")
    root = (
        Path(safari_dir)
        if safari_dir is not None
        else Path(config.mirroring_trial_safari_dir)
    )
    service = install_mirroring_routes(
        app,
        hub,
        config,
        coordinator=coordinator,
        clock=clock,
        monitor_interval_seconds=monitor_interval_seconds,
    )
    _register_safari_files(app, config, root)
    app[_TRIAL_APP_KEY] = service
    return service
