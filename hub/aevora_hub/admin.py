"""Admin page: pairing QR for a chosen device name, the device list, the kill state.

No sign-in on purpose: it listens on loopback only and Tailscale serve publishes it on the
tailnet only (never through Funnel), so only the owner's own devices can reach it. The Host
check below refuses DNS-rebinding pages in a browser on the Hub host itself.
"""
import html
import json
from urllib.parse import parse_qs

from starlette.applications import Starlette
from starlette.middleware import Middleware
from starlette.middleware.trustedhost import TrustedHostMiddleware
from starlette.responses import HTMLResponse
from starlette.routing import Route

from . import state
from .devices import NAME

PAGE = """<!doctype html><html><head><meta charset="utf-8"><title>Aevora Hub</title>
<meta name="viewport" content="width=device-width,initial-scale=1"></head>
<body style="font-family:sans-serif;max-width:40em;margin:1em auto">
<h1>Aevora Hub</h1>{body}</body></html>"""


def _qr_svg(text):
    try:
        import qrcode
        import qrcode.image.svg
    except ImportError:
        return ""
    return qrcode.make(text, image_factory=qrcode.image.svg.SvgPathImage).to_string(
        encoding="unicode")


def build_admin(hub, allowed_hosts):
    def index(request):
        off = state.is_off(hub.state_dir)
        rows = "".join(
            f"<tr><td>{html.escape(d['device'])}</td><td>{html.escape(d['kind'])}</td>"
            f"<td>{'online' if d['online'] else 'offline'}</td><td>{d['battery']}</td>"
            f"<td>{html.escape(str(d['preset']))}</td></tr>" for d in hub.list_devices())
        body = (f"<p>Hub is <b>{'OFF' if off else 'on'}</b> "
                "(<code>aevora-hub off|on</code> on the Hub host).</p>"
                "<table border=1 cellpadding=4><tr><th>Device</th><th>Kind</th><th>Link</th>"
                f"<th>Battery</th><th>Preset</th></tr>{rows}</table>"
                "<h2>Pair a device</h2><form method=post action=pair>"
                "<input name=name value=phone pattern='[a-z][a-z0-9-]{0,31}' required> "
                "<button>Show pairing code</button></form>"
                "<h2>Pair this device (the Hub host itself)</h2>"
                "<p>For the Aevora Agent on the device running this Hub: it connects over "
                "127.0.0.1, not the tailnet address.</p><form method=post action=pair>"
                "<input type=hidden name=loopback value=1>"
                "<input name=name value=tablet pattern='[a-z][a-z0-9-]{0,31}' required> "
                "<button>Show pairing code for this device</button></form>")
        return HTMLResponse(PAGE.format(body=body))

    async def pair(request):
        form = parse_qs((await request.body()).decode("utf-8", "replace"))
        name = (form.get("name") or [""])[0].strip()
        if not NAME.match(name):
            return HTMLResponse(PAGE.format(body="<p>Use a short lower-case name, like "
                                                 "phone or tablet.</p>"), status_code=400)
        loopback = (form.get("loopback") or [""])[0] == "1"
        payload = json.dumps(hub.link.new_pairing(name, loopback=loopback),
                             separators=(",", ":"))
        body = (f"<p>Scan with the Aevora Agent on the <b>{html.escape(name)}</b> within "
                f"10 minutes. The code works once.</p>{_qr_svg(payload)}"
                f"<pre style='white-space:pre-wrap'>{html.escape(payload)}</pre>"
                "<p><a href='./'>Back</a></p>")
        return HTMLResponse(PAGE.format(body=body), headers={"Cache-Control": "no-store"})

    return Starlette(routes=[Route("/", index), Route("/pair", pair, methods=["POST"])],
                     middleware=[Middleware(TrustedHostMiddleware, allowed_hosts=allowed_hosts)])
