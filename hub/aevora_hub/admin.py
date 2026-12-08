"""Admin page: read-only status. Paired devices (link, battery, preset, stopped on the device), the
Hub kill switch and the Full control grant. It changes nothing and issues no pairing code:
pairing is `aevora-hub pair` in the Hub host's shell (pairing.py), because on Android any app can
reach this loopback port.

`/health` is for the Aevora Agent's setup checklist on the Hub host: counts and flags only (version,
uptime, off, devices online and paired), never a device name, key or grant detail, because any app
on the Hub host can read it.

No sign-in on purpose: it listens on loopback only and Tailscale serve publishes it on the
tailnet only (never through Funnel), and it shows only what list_devices shows Claude. The Host
check below refuses DNS-rebinding pages in a browser on the Hub host itself.
"""
import html
import time
from importlib import metadata

from starlette.applications import Starlette
from starlette.middleware import Middleware
from starlette.middleware.trustedhost import TrustedHostMiddleware
from starlette.responses import HTMLResponse, JSONResponse
from starlette.routing import Route

from . import state

PAGE = """<!doctype html><html><head><meta charset="utf-8"><title>Aevora Hub</title>
<meta name="viewport" content="width=device-width,initial-scale=1"></head>
<body style="font-family:sans-serif;max-width:40em;margin:1em auto">
<h1>Aevora Hub</h1>{body}</body></html>"""


def _grant_line(status):
    grant = status["grant"]
    if grant is None:
        return "<p>Full control: no grant active.</p>"
    return (f"<p>Full control: grant for the <b>{html.escape(grant['device'])}</b>, scope "
            f"{html.escape(grant['scope'])}, {status['used_today']} of {grant['daily_limit']} "
            "auto-sends used today.</p>")


def _version():
    try:
        return metadata.version("aevora-hub-shared")
    except metadata.PackageNotFoundError:
        return "unknown"


def build_admin(hub, allowed_hosts, clock=time.monotonic):
    started = clock()
    version = _version()

    def health(request):
        devices = hub.list_devices()
        return JSONResponse({
            "version": version,
            "uptime_s": int(clock() - started),
            "off": state.is_off(hub.state_dir),
            "devices_online": sum(1 for d in devices if d["online"]),
            "devices_total": len(devices),
        }, headers={"Cache-Control": "no-store"})

    def index(request):
        off = state.is_off(hub.state_dir)
        rows = "".join(
            f"<tr><td>{html.escape(d['device'])}</td><td>{html.escape(d['kind'])}</td>"
            f"<td>{'online' if d['online'] else 'offline'}</td><td>{d['battery']}</td>"
            f"<td>{html.escape(str(d['preset']))}</td>"
            f"<td>{'stopped' if d['device_stopped'] else ''}</td></tr>"
            for d in hub.list_devices())
        body = (f"<p>Hub is <b>{'OFF' if off else 'on'}</b> "
                "(<code>aevora-hub off|on</code> on the Hub host).</p>"
                "<table border=1 cellpadding=4><tr><th>Device</th><th>Kind</th><th>Link</th>"
                f"<th>Battery</th><th>Preset</th><th>On device</th></tr>{rows}</table>"
                f"{_grant_line(hub.handoff.status())}"
                "<p>To pair a device, run <code>aevora-hub pair NAME</code> in the Hub host's "
                "Termux (see docs/SETUP-HUB.md).</p>")
        return HTMLResponse(PAGE.format(body=body), headers={"Cache-Control": "no-store"})

    return Starlette(routes=[Route("/", index, methods=["GET"]),
                             Route("/health", health, methods=["GET"])],
                     middleware=[Middleware(TrustedHostMiddleware, allowed_hosts=allowed_hosts)])
