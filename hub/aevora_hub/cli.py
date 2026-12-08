"""aevora-hub serve [--no-auth] | off | on | status | revoke

serve runs three loopback listeners in one process: MCP over streamable HTTP at /mcp (Funnel
publishes it with the OAuth paths), the device WebSocket and the admin page (tailnet only via
`tailscale serve`).
"""
import argparse
import asyncio
import contextlib
import ipaddress
import os
import signal
import sys

from . import config as cfgmod
from . import state

DEV_ENV = "AEVORA_HUB_DEV"


def is_loopback(host):
    try:
        return ipaddress.ip_address(host).is_loopback
    except ValueError:
        return host == "localhost"


def check_no_auth(host, environ):
    """Raise SystemExit unless --no-auth is safe here: loopback bind and AEVORA_HUB_DEV=1."""
    if not is_loopback(host):
        raise SystemExit(f"--no-auth refused: {host} is not a loopback address")
    if environ.get(DEV_ENV) != "1":
        raise SystemExit(f"--no-auth refused: set {DEV_ENV}=1 to confirm this is a dev run")


NO_AUTH_WARNING = """
!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!
!!  AEVORA HUB IS RUNNING WITHOUT SIGN-IN (--no-auth, development only).      !!
!!  Anything that reaches the MCP port can act on your devices.              !!
!!  Do NOT publish it with Tailscale Funnel or serve while it runs like this. !!
!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!
"""


def build_hub(cfg):
    from .audit import Audit
    from .devices import Devices
    from .keys import load_or_create
    from .link import Link
    from .server import Hub

    cfg.state_dir.mkdir(parents=True, exist_ok=True, mode=0o700)
    audit = Audit(cfg.state_dir)
    devices = Devices(cfg.state_dir)
    link = Link(devices, load_or_create(cfg.state_dir), audit, device_url=cfg.device_url,
                port=cfg.device_port)
    return Hub(cfg.state_dir, devices, audit, link)


async def serve(cfg, no_auth):
    import uvicorn

    from .admin import build_admin
    from .server import build_server

    class _Server(uvicorn.Server):
        @contextlib.contextmanager
        def capture_signals(self):  # one handler below stops all three listeners
            yield

    auth = None
    if not no_auth:
        from .auth import build_auth
        if not cfg.public_base_url:
            raise SystemExit("public_base_url is not set in the config")
        auth = build_auth(cfg)
    hub = build_hub(cfg)
    mcp = build_server(hub, auth=auth)
    mcp_app = mcp.http_app(path="/mcp", allowed_hosts=[h for h in [cfg.public_host] if h])
    admin_app = build_admin(hub, ["127.0.0.1", "localhost"] + ([cfg.admin_host] if cfg.admin_host else []))
    servers = [_Server(uvicorn.Config(app, host=cfgmod.LOOPBACK, port=port, log_level="info"))
               for app, port in ((mcp_app, cfg.mcp_port), (admin_app, cfg.admin_port))]
    await hub.link.start()
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGINT, signal.SIGTERM):
        loop.add_signal_handler(sig, lambda: [setattr(s, "should_exit", True) for s in servers])
    print(f"Aevora Hub: MCP 127.0.0.1:{cfg.mcp_port}/mcp, devices 127.0.0.1:{hub.link.port}, "
          f"admin 127.0.0.1:{cfg.admin_port}; state in {cfg.state_dir}", flush=True)
    try:
        await asyncio.gather(*(s.serve() for s in servers))
    finally:
        await hub.link.stop()
        hub.audit.close()


def main(argv=None):
    parser = argparse.ArgumentParser(prog="aevora-hub", description="Aevora Hub")
    sub = parser.add_subparsers(dest="cmd", required=True)
    run = sub.add_parser("serve", help="run the Hub")
    run.add_argument("--no-auth", action="store_true",
                     help=f"development only: no sign-in; needs {DEV_ENV}=1 and loopback")
    sub.add_parser("off", help="switch the Hub off: every tool refuses")
    sub.add_parser("on", help="switch the Hub back on")
    sub.add_parser("status", help="show whether the Hub is on or off")
    sub.add_parser("revoke", help="void every OAuth token and session issued so far")
    args = parser.parse_args(argv)

    cfg = cfgmod.load()
    cfg.state_dir.mkdir(parents=True, exist_ok=True, mode=0o700)
    if args.cmd == "serve":
        if args.no_auth:
            check_no_auth(cfgmod.LOOPBACK, os.environ)
            print(NO_AUTH_WARNING, file=sys.stderr, flush=True)
        asyncio.run(serve(cfg, args.no_auth))
        return 0
    from .audit import Audit
    audit = Audit(cfg.state_dir)
    if args.cmd in ("off", "on"):
        state.set_off(cfg.state_dir, args.cmd == "off")
        audit.log("kill", status=args.cmd)
        print(f"Aevora Hub is switched {args.cmd}")
    elif args.cmd == "status":
        print(f"Aevora Hub is switched {'off' if state.is_off(cfg.state_dir) else 'on'}")
    elif args.cmd == "revoke":
        state.revoke_all(cfg.state_dir)
        audit.log("revoke", status="done")
        print("Every connector token and session issued so far is void; sign in again in Claude.")
    audit.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
