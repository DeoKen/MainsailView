"""A stand-in for a printer: serves the real Mainsail plus just enough of Moonraker for it to connect."""
import asyncio
import json
import pathlib
import threading

from aiohttp import WSMsgType, web

state = {"print": "standby", "connections": 0, "page_delay": 0}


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
                await ws.send_json({"jsonrpc": "2.0", "id": call["id"], "result": {}})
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


def start(mainsail: pathlib.Path, port: int):
    app = web.Application()
    app["mainsail"] = mainsail
    app.router.add_get("/websocket", websocket)
    app.router.add_get("/server/info", server_info)
    app.router.add_get("/printer/objects/query", objects)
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
