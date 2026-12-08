"""aevora-hub serve [--no-auth] | off | on | status | revoke | export FILE | import FILE [--replace]
| handoff-log list|clear | pair NAME [--kind phone|tablet|laptop] [--local] [--replace]

serve runs three loopback listeners in one process: MCP over streamable HTTP at /mcp (Funnel
publishes it with the OAuth paths), the device WebSocket and the read-only admin page (tailnet
only via `tailscale serve`). Pairing codes come only from `pair`, run in the Hub host's shell.
"""
import argparse
import asyncio
import contextlib
import getpass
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


def ask_passphrase(prompt=None):
    """Ask twice, never echoed; never taken from the command line."""
    from .move import MIN_PASSPHRASE
    prompt = prompt or getpass.getpass
    first = prompt("Bundle passphrase: ")
    if len(first) < MIN_PASSPHRASE:
        raise SystemExit(f"The passphrase must be at least {MIN_PASSPHRASE} characters.")
    if prompt("Same passphrase again: ") != first:
        raise SystemExit("The two passphrases differ; nothing was done.")
    return first


def tailscale_name(cfg):
    """The fixed machine name: the first label of public_base_url's host."""
    return (cfg.public_host.split(".")[0] if cfg.public_host else "") or "aevora-hub"


def import_steps(cfg):
    name = tailscale_name(cfg)
    return f"""
Next steps on this host:
  1. Copy config.toml here too ({cfgmod.config_path()}) and the same GitHub OAuth app
     credentials (AEVORA_HUB_GITHUB_CLIENT_ID / _SECRET, or the oauth_secret_file); the
     sign-in state in the bundle only opens with the same client secret.
  2. In the Tailscale admin console remove or rename the old machine, then give this one the
     fixed name {name!r} (Machines > Edit machine name, or: tailscale set --hostname={name}).
  3. Publish the listeners:
       tailscale funnel --bg {cfg.mcp_port}
       tailscale serve --bg --https={cfg.device_port} http://127.0.0.1:{cfg.device_port}
       tailscale serve --bg --https={cfg.admin_port} http://127.0.0.1:{cfg.admin_port}
  4. The Hub is switched off. When the old host is stopped, run: aevora-hub on
     then: aevora-hub serve
"""


def cmd_export(cfg, file, prompt=None):
    from .audit import Audit
    from .move import BundleError, export_bundle
    passphrase = ask_passphrase(prompt)
    audit = Audit(cfg.state_dir)
    try:
        out = export_bundle(cfg.state_dir, file, passphrase, audit)
    except BundleError as exc:
        raise SystemExit(str(exc)) from None
    finally:
        audit.close()
    print(f"Bundle written to {out} (owner-only). This Hub is now switched off (moved): it "
          "refuses every tool and has cancelled waiting requests.\n"
          "Stop its `aevora-hub serve` process, copy the bundle to the new host and run "
          "`aevora-hub import <file>` there. Keep the passphrase; it is not stored anywhere.")


def cmd_import(cfg, file, replace, prompt=None):
    from .move import BundleError, import_bundle
    passphrase = (prompt or getpass.getpass)("Bundle passphrase: ")
    try:
        aside = import_bundle(open(file, "rb").read(), passphrase, cfg.state_dir, replace)
    except BundleError as exc:
        raise SystemExit(str(exc)) from None
    print(f"Hub state loaded into {cfg.state_dir}." +
          (f" The earlier state was moved aside to {aside}." if aside else ""))
    print(import_steps(cfg))


def cmd_handoff_log(cfg, action):
    """List (decrypted here, on the Hub host) or clear the Send to ChatGPT log."""
    from datetime import datetime

    from .handoff import DAY_ZONE, HandoffLog
    log = HandoffLog(cfg.state_dir)
    try:
        if action == "clear":
            print(f"Cleared {log.clear()} hand-off log row(s).")
            return
        rows = log.rows()
        if not rows:
            print("The hand-off log is empty.")
        for r in rows:
            when = datetime.fromtimestamp(r["ts"], DAY_ZONE).strftime("%Y-%m-%d %H:%M")
            outcome = (f"reply: {r['reply']}" if r["reply"] is not None else
                       f"fell back: {r['fallback_reason']}" if r["fallback_reason"] else
                       "no reply")
            print(f"#{r['id']} {when} {r['device']} {r['mode']}"
                  + (f" grant {r['grant_id']}" if r["grant_id"] else "")
                  + f"\n  prompt: {r['prompt']}\n  {outcome}")
    finally:
        log.close_db()


def cmd_pair(cfg, name, kind=None, local=False, replace=False, out=None):
    """Print a one-time pairing payload (JSON line and a terminal QR) for `name`."""
    import json

    from .keys import load_or_create
    from .pairing import PAIRING_SECONDS, PairingRefused, issue
    out = out or sys.stdout
    try:
        payload = issue(cfg.state_dir, load_or_create(cfg.state_dir), name,
                        device_url=cfg.device_url, port=cfg.device_port, kind=kind, local=local,
                        replace=replace)
    except PairingRefused as exc:
        raise SystemExit(str(exc)) from None
    text = json.dumps(payload, separators=(",", ":"))
    try:
        import qrcode
        qr = qrcode.QRCode(border=1)
        qr.add_data(text)
        qr.print_ascii(out=out, invert=True)
    except ImportError:
        pass
    print(f"Pairing code for the {name}, works once within {PAIRING_SECONDS // 60} minutes"
          + (" (replaces the device paired under that name when it completes)" if replace else "")
          + ". Scan the QR in the Aevora Agent, or paste this line:", file=out)
    print(text, file=out, flush=True)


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


def uvicorn_config(app, port):
    """No access log and warnings only: an access line would put the OAuth callback's ?code=
    (and the rest of every request line) into the Termux log."""
    import uvicorn
    return uvicorn.Config(app, host=cfgmod.LOOPBACK, port=port, log_level="warning",
                          access_log=False)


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
    servers = [_Server(uvicorn_config(app, port))
               for app, port in ((mcp_app, cfg.mcp_port), (admin_app, cfg.admin_port))]
    await hub.link.start()
    from .handoff import purge_daily
    purge = asyncio.create_task(purge_daily(hub.handoff.log))
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGINT, signal.SIGTERM):
        loop.add_signal_handler(sig, lambda: [setattr(s, "should_exit", True) for s in servers])
    print(f"Aevora Hub: MCP 127.0.0.1:{cfg.mcp_port}/mcp, devices 127.0.0.1:{hub.link.port}, "
          f"admin 127.0.0.1:{cfg.admin_port}; state in {cfg.state_dir}", flush=True)
    try:
        await asyncio.gather(*(s.serve() for s in servers))
    finally:
        purge.cancel()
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
    exp = sub.add_parser("export", help="switch this Hub off and write an encrypted bundle of "
                                        "its state, to move it to another host")
    exp.add_argument("file")
    imp = sub.add_parser("import", help="load a bundle made by export (the Hub stays off)")
    imp.add_argument("file")
    imp.add_argument("--replace", action="store_true",
                     help="the state folder is not empty: move it aside and load the bundle")
    hlog = sub.add_parser("handoff-log", help="list (decrypted) or clear the Send to ChatGPT log")
    hlog.add_argument("action", choices=["list", "clear"])
    pair = sub.add_parser("pair", help="print a one-time pairing code (QR and JSON) for a device")
    pair.add_argument("name", help="the name for the device, e.g. phone, tablet or laptop")
    pair.add_argument("--kind", choices=["phone", "tablet", "laptop"],
                      help="only a device of this kind may use the code")
    pair.add_argument("--local", action="store_true",
                      help="for the Aevora Agent on this Hub host: ws://127.0.0.1, not the "
                           "tailnet address")
    pair.add_argument("--replace", action="store_true",
                      help="the name is already paired: replace that device once this one pairs")
    args = parser.parse_args(argv)

    cfg = cfgmod.load()
    if args.cmd == "import":  # before anything writes into the state folder
        cmd_import(cfg, args.file, args.replace)
        return 0
    cfg.state_dir.mkdir(parents=True, exist_ok=True, mode=0o700)
    if args.cmd == "export":
        cmd_export(cfg, args.file)
        return 0
    if args.cmd == "handoff-log":
        cmd_handoff_log(cfg, args.action)
        return 0
    if args.cmd == "pair":
        cmd_pair(cfg, args.name, args.kind, args.local, args.replace)
        return 0
    if args.cmd == "serve":
        if args.no_auth:
            check_no_auth(cfgmod.LOOPBACK, os.environ)
            print(NO_AUTH_WARNING, file=sys.stderr, flush=True)
        asyncio.run(serve(cfg, args.no_auth))
        return 0
    from .audit import Audit
    from .handoff import void_grant
    audit = Audit(cfg.state_dir)
    if args.cmd in ("off", "on"):
        state.set_off(cfg.state_dir, args.cmd == "off")
        audit.log("kill", status=args.cmd)
        if args.cmd == "off" and void_grant(cfg.state_dir):
            audit.log("handoff_grant", status="ended", reason="hub_off")
        print(f"Aevora Hub is switched {args.cmd}")
    elif args.cmd == "status":
        reason = state.off_reason(cfg.state_dir)
        print(f"Aevora Hub is switched {'off' if state.is_off(cfg.state_dir) else 'on'}"
              + (f" ({reason})" if reason else ""))
    elif args.cmd == "revoke":
        state.revoke_all(cfg.state_dir)
        audit.log("revoke", status="done")
        if void_grant(cfg.state_dir):
            audit.log("handoff_grant", status="ended", reason="revoked")
        print("Every connector token and session issued so far is void; sign in again in Claude.")
    audit.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
