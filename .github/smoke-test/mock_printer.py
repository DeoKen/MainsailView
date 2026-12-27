"""A stand-in for a printer: serves the real Mainsail plus just enough of Moonraker for it to connect."""
import asyncio
import json
import pathlib
import threading

from aiohttp import WSMsgType, web

state = {"print": "standby", "connections": 0, "page_delay": 0, "webcams": [], "cam_works": True, "cam_loads": 0}

# Like camera-streamer's /webcam/webrtc page: one try at a picture when it loads, never again.
CAM_PAGE = """<!doctype html><body style="margin:0;background:#303030">
<video controls autoplay muted playsinline id="stream" style="width:100%%;height:100%%"></video>
<script>
if (%s) {
  var canvas = document.createElement('canvas');
  canvas.width = 320; canvas.height = 180;
  var g = canvas.getContext('2d'), n = 0;
  setInterval(function () { g.fillStyle = 'hsl(' + (n++ * 7 %% 360) + ',80%%,50%%)'; g.fillRect(0, 0, 320, 180); }, 50);
  document.getElementById('stream').srcObject = canvas.captureStream(20);
}
</script></body>"""


def answer(method, params):
    """Moonraker's answer, as far as Mainsail needs one to start up and show its dashboard.

    Only while a webcam is set: otherwise Mainsail stops at its "Initialization failed" dialog, a
    still page that the other steps rely on (a live dashboard keeps uiautomator from reading the tabs).
    """
    if not state["webcams"]:
        return {}
    if method == "server.database.get_item" and params.get("namespace") == "mainsail":
        # The phone layout hides the webcam unless told otherwise.
        panels = ["webcam", "toolhead-control", "extruder-control", "macros", "machine-settings", "miscellaneous", "temperature"]
        layout = [{"name": name, "visible": True} for name in panels]
        return {"namespace": "mainsail", "key": None, "value": {"dashboard": {"mobileLayout": layout}}}
    if method == "server.webcams.list":
        return {"webcams": state["webcams"]}
    if method == "machine.proc_stats":
        return {"moonraker_stats": [], "throttled_state": {"bits": 0, "flags": []}, "cpu_temp": None,
                "network": {}, "system_cpu_usage": {}, "system_uptime": 0}
    if method == "server.database.list":
        return {"namespaces": [], "backups": []}
    if method == "server.info":
        return {"klippy_connected": True, "klippy_state": "ready", "components": [], "failed_components": [],
                "registered_directories": [], "warnings": [], "moonraker_version": "mock", "api_version": [1, 5, 0]}
    if method == "server.gcode_store":
        return {"gcode_store": []}
    if method == "printer.info":
        return {"state": "ready", "state_message": "", "hostname": "mock", "software_version": "mock"}
    if method == "printer.objects.list":
        return {"objects": ["webhooks", "print_stats"]}
    if method in ("printer.objects.subscribe", "printer.objects.query"):
        return {"eventtime": 0, "status": {"webhooks": {"state": "ready"}, "print_stats": {"state": state["print"]}}}
    return {}


async def websocket(request):
    ws = web.WebSocketResponse()
    await ws.prepare(request)
    state["connections"] += 1

    async def notify():
        while True:
            await ws.send_json({"jsonrpc": "2.0", "method": "notify_proc_stat_update", "params": [{}]})
            await asyncio.sleep(1)

    task = asyncio.create_task(notify())
    async for message in ws:
        if message.type == WSMsgType.TEXT:
            calls = json.loads(message.data)
            for call in calls if isinstance(calls, list) else [calls]:
                result = answer(call.get("method"), call.get("params") or {})
                await ws.send_json({"jsonrpc": "2.0", "id": call["id"], "result": result})
    task.cancel()
    return ws


async def index(request):
    await asyncio.sleep(state["page_delay"])
    return web.FileResponse(request.app["mainsail"] / "index.html")


async def server_info(_):
    return web.json_response({"result": {"klippy_state": "ready", "moonraker_version": "mock"}})


async def objects(_):
    status = {"webhooks": {"state": "ready"}, "print_stats": {"state": state["print"]}}
    return web.json_response({"result": {"status": status}})


async def cam_page(_):
    state["cam_loads"] += 1
    return web.Response(text=CAM_PAGE % ("true" if state["cam_works"] else "false"), content_type="text/html")


def start(mainsail: pathlib.Path, port: int):
    app = web.Application()
    app["mainsail"] = mainsail
    app.router.add_get("/websocket", websocket)
    app.router.add_get("/server/info", server_info)
    app.router.add_get("/printer/objects/query", objects)
    app.router.add_get("/webcam/webrtc", cam_page)
    app.router.add_get("/", index)
    app.router.add_static("/", mainsail)

    def run():
        loop = asyncio.new_event_loop()
        asyncio.set_event_loop(loop)
        runner = web.AppRunner(app)
        loop.run_until_complete(runner.setup())
        loop.run_until_complete(web.TCPSite(runner, "0.0.0.0", port).start())
        loop.run_forever()

    threading.Thread(target=run, daemon=True).start()
