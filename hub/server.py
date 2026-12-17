from __future__ import annotations

import os
import socket
import stat
from pathlib import Path

from aiohttp import web

from .config import HubConfig
from .console_web import ConsoleWeb
from .contracts import Contracts
from .crypto import build_server_ssl_context
from .service import Hub
from .store import Store
from .web import NetworkWeb


class HubServer:
    def __init__(self, config: HubConfig) -> None:
        self.config = config
        if not config.tls_cert or not config.tls_key:
            raise RuntimeError("tls_cert and tls_key are required; refusing to start without HTTPS")
        for required in (config.tls_cert, config.tls_key):
            if not Path(required).is_file():
                raise RuntimeError(f"required TLS file missing: {required}")
        if config.client_ca_cert is not None and not Path(config.client_ca_cert).is_file():
            raise RuntimeError(f"required client CA cert missing: {config.client_ca_cert}")
        if config.client_ca_key is not None and not Path(config.client_ca_key).is_file():
            raise RuntimeError(f"required client CA key missing: {config.client_ca_key}")
        if (config.client_ca_cert is None) != (config.client_ca_key is None):
            raise RuntimeError("client CA cert/key must both be configured or both be omitted")
        self.contracts = Contracts(config.contracts_dir)
        config.data_dir.mkdir(parents=True, exist_ok=True)
        try:
            os.chmod(config.data_dir, 0o700)
        except Exception:
            pass
        self.store = Store(config.data_dir / "hub.sqlite3")
        self.hub = Hub(config, self.store, self.contracts)
        self.ssl_context = build_server_ssl_context(
            config.tls_cert, config.tls_key, self.hub.client_ca_cert_path
        )
        self.network_app = NetworkWeb(self.hub, config).app()
        self.console_app = ConsoleWeb(self.hub).app()
        self.network_runner: web.AppRunner | None = None
        self.console_runner: web.AppRunner | None = None
        self.sites: list[web.BaseSite] = []

    async def start(self) -> None:
        await self.hub.start()
        self.network_runner = web.AppRunner(self.network_app, access_log=None, shutdown_timeout=5)
        await self.network_runner.setup()
        try:
            for host in self.config.bind_hosts:
                site = web.TCPSite(
                    self.network_runner,
                    host=host,
                    port=self.config.bind_port,
                    ssl_context=self.ssl_context,
                )
                await site.start()
                self.sites.append(site)
        except Exception:
            await self.stop()
            raise
        # Local console is bound only on a Unix domain socket, never TCP.
        sock_path = self.config.effective_console_socket
        sock_path.parent.mkdir(parents=True, exist_ok=True)
        if sock_path.exists():
            st = sock_path.lstat()
            if not stat.S_ISSOCK(st.st_mode):
                raise RuntimeError(f"refusing to remove non-socket console path: {sock_path}")
            sock_path.unlink()
        self.console_runner = web.AppRunner(self.console_app, access_log=None, shutdown_timeout=5)
        await self.console_runner.setup()
        console_site = web.UnixSite(self.console_runner, path=str(sock_path))
        await console_site.start()
        self.sites.append(console_site)
        try:
            os.chmod(sock_path, 0o600)
        except Exception:
            pass

    async def stop(self) -> None:
        await self.hub.close()
        if self.console_runner is not None:
            await self.console_runner.cleanup()
            self.console_runner = None
        if self.network_runner is not None:
            await self.network_runner.cleanup()
            self.network_runner = None
        sock_path = self.config.effective_console_socket
        try:
            if sock_path.exists() and stat.S_ISSOCK(sock_path.lstat().st_mode):
                sock_path.unlink()
        except Exception:
            pass
        try:
            self.store.close()
        except Exception:
            pass

    def bound_tcp_addresses(self) -> list[tuple[str, int]]:
        out: list[tuple[str, int]] = []
        if self.network_runner is None:
            return out
        for site in self.sites:
            server = getattr(site, "_server", None)
            if server is None:
                continue
            for sock in server.sockets or []:
                try:
                    if sock.family in (socket.AF_INET, socket.AF_INET6):
                        addr = sock.getsockname()
                        out.append((str(addr[0]), int(addr[1])))
                except Exception:
                    continue
        return out
