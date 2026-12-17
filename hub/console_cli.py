from __future__ import annotations

import argparse
import asyncio
import json
import sys
from pathlib import Path
from typing import Any

import aiohttp

from .config import HubConfig


async def _console_request(config: HubConfig, method: str, path: str, body: dict[str, Any] | None = None) -> tuple[int, dict[str, Any]]:
    token_file = config.effective_console_token_file
    if not token_file.is_file():
        raise RuntimeError(f"console token file missing: {token_file}")
    token = token_file.read_text(encoding="utf-8").strip()
    sock = config.effective_console_socket
    connector = aiohttp.UnixConnector(path=str(sock))
    headers = {"X-Masach-Console-Session": token}
    timeout = aiohttp.ClientTimeout(total=15)
    async with aiohttp.ClientSession(connector=connector, timeout=timeout) as session:
        kwargs: dict[str, Any] = {"headers": headers}
        if body is not None:
            kwargs["json"] = body
        async with session.request(method, f"http://localhost{path}", **kwargs) as resp:
            try:
                data = await resp.json(content_type=None)
            except Exception:
                data = {"error": {"code": "invalid_response", "message": "תשובה לא תקינה"}}
            return resp.status, data


def _build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(prog="python3 -m hub", description="Masach local hub 2.0 (local reference implementation)")
    sub = p.add_subparsers(dest="command", required=True)
    serve = sub.add_parser("serve", help="run HTTPS network listener and local-only Unix console")
    serve.add_argument("--config", required=True)
    gen = sub.add_parser("gen-test-certs", help="generate ephemeral loopback TLS test material (tests only)")
    gen.add_argument("--dir", required=True)
    gen.add_argument("--hostname", default="localhost")
    gen.add_argument("--ip", default="127.0.0.1")
    con = sub.add_parser("console", help="talk to the local Unix-socket console")
    con.add_argument("--config", required=True)
    csub = con.add_subparsers(dest="action", required=True)
    inv = csub.add_parser("invitation")
    inv.add_argument("--room-name", required=True)
    csub.add_parser("pending")
    dec = csub.add_parser("decision")
    dec.add_argument("--claim-id", required=True)
    dec.add_argument("--verification-number", required=True)
    dec.add_argument("--decision", choices=["approve", "reject"], required=True)
    rdev = csub.add_parser("revoke-device")
    rdev.add_argument("--device-id", required=True)
    rg = csub.add_parser("revoke-grant")
    rg.add_argument("--device-id", required=True)
    rg.add_argument("--grant-id", required=True)
    return p


async def _serve(config: HubConfig) -> int:
    import signal
    from .server import HubServer

    server = HubServer(config)
    await server.start()
    stop = asyncio.Event()
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            loop.add_signal_handler(sig, stop.set)
        except NotImplementedError:
            pass
    try:
        await stop.wait()
    finally:
        await server.stop()
    return 0


async def _console_cli(config: HubConfig, args: argparse.Namespace) -> int:
    if args.action == "invitation":
        status, data = await _console_request(config, "POST", "/v1/console/invitations", {
            "protocolVersion": "1.0", "roomName": args.room_name,
        })
    elif args.action == "pending":
        status, data = await _console_request(config, "GET", "/v1/console/pairing-claims")
    elif args.action == "decision":
        status, data = await _console_request(config, "POST", f"/v1/console/pairing-claims/{args.claim_id}/decision", {
            "protocolVersion": "1.0",
            "decision": args.decision,
            "verificationNumber": args.verification_number,
        })
    elif args.action == "revoke-device":
        status, data = await _console_request(config, "POST", f"/v1/console/devices/{args.device_id}/revoke")
    else:
        status, data = await _console_request(config, "DELETE", f"/v1/devices/{args.device_id}/grants/{args.grant_id}")
    print(json.dumps(data, ensure_ascii=False, indent=2))
    return 0 if 200 <= status < 300 else 1


def main(argv: list[str] | None = None) -> int:
    parser = _build_parser()
    args = parser.parse_args(argv)
    if args.command == "gen-test-certs":
        from .tls_dev import generate_test_pki
        paths = generate_test_pki(Path(args.dir), hostname=args.hostname, ip=args.ip)
        print(json.dumps({k: str(v) for k, v in paths.items()}, ensure_ascii=False, indent=2))
        return 0
    from .config import load_config
    config = load_config(args.config)
    if args.command == "serve":
        return asyncio.run(_serve(config))
    if args.command == "console":
        return asyncio.run(_console_cli(config, args))
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
