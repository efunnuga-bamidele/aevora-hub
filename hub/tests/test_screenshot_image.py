import asyncio
import base64

from fastmcp import Client
from mcp.types import ImageContent, TextContent

from conftest import paired

JPEG = b"\xff\xd8\xff\xe0" + b"\x00" * 64
PNG = b"\x89PNG\r\n\x1a\n" + b"\x00" * 64


async def _shot(hub, mcp, result):
    device = await paired(hub)
    try:
        async with Client(mcp) as client:
            call = asyncio.create_task(client.call_tool("screenshot", {"device": "phone"}, raise_on_error=False))
            await device.answer_one(result=result)
            return await call
    finally:
        await device.ws.close()


def _b64(data):
    return base64.b64encode(data).decode()


async def test_jpeg_screenshot_is_an_image_not_text(hub, mcp):
    b64 = _b64(JPEG)
    out = await _shot(hub, mcp, {"package": "org.example.chat", "width": 486, "height": 1080,
                                 "format": "jpeg", "image_base64": b64})
    assert not out.is_error
    images = [c for c in out.content if isinstance(c, ImageContent)]
    texts = [c.text for c in out.content if isinstance(c, TextContent)]
    assert len(images) == 1 and images[0].mime_type == "image/jpeg"
    assert base64.b64decode(images[0].data) == JPEG
    assert texts == ["phone screenshot of org.example.chat, 486x1080"]
    assert all(b64 not in t and "image_base64" not in t for t in texts)


async def test_legacy_png_base64_still_works(hub, mcp):
    out = await _shot(hub, mcp, {"package": "org.example.chat", "width": 1, "height": 2,
                                 "png_base64": _b64(PNG)})
    images = [c for c in out.content if isinstance(c, ImageContent)]
    assert len(images) == 1 and images[0].mime_type == "image/png"
    assert not any("png_base64" in c.text for c in out.content if isinstance(c, TextContent))


async def test_oversize_screenshot_is_an_error_without_the_data(hub, mcp):
    big = b"\x00" * (901 * 1024)
    out = await _shot(hub, mcp, {"package": "p", "width": 1, "height": 1, "format": "jpeg",
                                 "image_base64": _b64(big)})
    assert out.is_error
    text = out.content[0].text
    assert "screenshot too large (901 KB); update Aevora Agent on the device" in text
    assert len(text) < 500 and not any(isinstance(c, ImageContent) for c in out.content)


async def test_non_done_results_are_unchanged(hub, mcp):
    device = await paired(hub)
    try:
        async with Client(mcp) as client:
            call = asyncio.create_task(client.call_tool("screenshot", {"device": "phone"}))
            await device.answer_one(status="error", result={"reason": "the app in front does not allow screenshots"})
            out = await call
    finally:
        await device.ws.close()
    assert "does not allow screenshots" in out.content[0].text
    assert not any(isinstance(c, ImageContent) for c in out.content)
