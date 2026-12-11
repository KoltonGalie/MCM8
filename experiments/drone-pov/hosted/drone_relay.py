"""On-demand, same-origin relay for the dedicated Minecraft client."""
import asyncio
import json
import math
import re
import time
import uuid

import httpx
from fastapi.responses import Response

from collections import OrderedDict
from fastapi import HTTPException

_lock = asyncio.Lock()
_viewers = OrderedDict()
_driver = None
_until = 0.0

def reply(status, message):
    return Response(message, status_code=status, media_type="text/plain",
                    headers={"Cache-Control":"no-store"})

async def frame(request, upstream, sharing):
    global _driver, _until
    raw = request.headers.get("X-MCM8-View", "")
    if len(raw)>220 or not sharing or request.headers.get("Sec-Fetch-Site","same-origin") not in ("same-origin","none"):
        return reply(403,"Footage unavailable")
    try:
        dim,cx,cz,bearing,pitch,x,y,z,key = raw.split(",")
        if not re.fullmatch(r"[a-z0-9_.-]+:[a-z0-9_./-]+",dim):raise ValueError
        pose=tuple(map(float,(x,y,z)))
        if not all(map(math.isfinite,pose)) or abs(pose[1])>8192:raise ValueError
        if max(abs(int(cx)),abs(int(cz)),abs(pose[0]),abs(pose[2]))>29999984 or not (0<=int(bearing)<=360 and 15<=int(pitch)<=90):raise ValueError
        key=str(uuid.UUID(key))
    except (TypeError,ValueError):return reply(400,"Invalid camera view")
    now=time.monotonic()
    for expired in [k for k,v in _viewers.items() if now-v["seen"]>8]:
        del _viewers[expired]
    if key not in _viewers and len(_viewers)>=8:
        return reply(429,"All eight camera slots are in use")
    viewer=_viewers.setdefault(key,{})
    if viewer.get("pose")!=raw:
        viewer.clear()
        viewer["pose"]=raw
    viewer["seen"]=now
    if _lock.locked():return reply(202,"Waiting for your camera frame")
    async with _lock:
        try:
            online,visible=await asyncio.gather(upstream("/map/online"),upstream("/map/players"))
            count=json.loads(online.body);players=json.loads(visible.body)
            if count.get("positions") is not True or count["online"]!=len(players):
                for state in _viewers.values():state.pop("frame",None)
                return reply(403,"Live footage paused for player privacy")
            cam=next((p for p in players if p["name"]=="DroneCam5555"),None)
            if not cam:return reply(503,"Camera account is offline")
            if _driver not in _viewers or now>=_until:
                if _driver in _viewers:_viewers.move_to_end(_driver)
                _driver=next(iter(_viewers))
                _until=now+4
            if key!=_driver:
                return reply(202,"Waiting for your camera turn")
            await upstream("/map/renderer-flight",{"X-MCM8-Camera":",".join((key,dim,cx,cz,bearing,pitch,x,y,z))})
            if cam["dimension"]!=dim or math.hypot(cam["x"]-pose[0],cam["z"]-pose[2])>4:
                return reply(202,"Moving camera to your view; the terrain must already be loaded")
            async with httpx.AsyncClient(timeout=1.5,trust_env=False) as client:
                res=await client.get("http://127.0.0.1:18963/frame?"+raw,headers={"X-MCM8-Drone":"1"})
            if res.status_code==204:return reply(202,"Rendering your view")
            if (res.status_code!=200 or res.headers.get("X-Drone-Mode")!="game"
                  or res.headers.get("content-type")!="image/jpeg" or not res.content.startswith(b"\xff\xd8")
                  or len(res.content)>2000000):
                return reply(503,"Minecraft camera is unavailable")
            if len(_viewers)>1:_until=0
            return Response(res.content,media_type="image/jpeg",headers={"Cache-Control":"no-store"})
        except (ValueError,KeyError,TypeError,httpx.HTTPError,HTTPException):
            return reply(503,"Minecraft camera is unavailable")
