"""O "mundo" do simulador: a terra que seca, a água que a bomba joga, a luz do dia e o Wi-Fi.

O ESP32 virtual pergunta aqui o que os sensores estão medindo e avisa o que ligou. Uma página em
http://localhost:8090 deixa provocar problemas. Só biblioteca padrão.
"""
import json
import math
import os
import random
import threading
import time
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

BACKEND = os.environ.get("BACKEND_URL", "http://backend:3000")
PORT = int(os.environ.get("PORT", "8090"))
DEVICE_ID = "esp32-virtual"
DAY_SECONDS = 240

# mesma fiação de firmware/plant-node/main/plant_config.example.h
PLANTS = [
    {"name": "Manjericão (virtual)", "pump": 25, "lamp": 18, "soil_adc": 0, "light_adc": 6, "soil": 45.0},
    {"name": "Alface (virtual)", "pump": 26, "lamp": 19, "soil_adc": 3, "light_adc": 7, "soil": 36.0},
]

lock = threading.Lock()
world = {"wifi": True, "tank_empty": False, "light": "ciclo", "outputs": 0, "ap": False, "seen": 0.0}
started = time.time()


def on(gpio):
    return bool(world["outputs"] >> gpio & 1)


def natural_light():
    if world["light"] == "dia":
        return 80.0
    if world["light"] == "noite":
        return 3.0
    return max(3.0, 80 * math.sin((time.time() - started) * 2 * math.pi / DAY_SECONDS + 1))


def evolve():
    last = time.time()
    while True:
        time.sleep(0.2)
        now = time.time()
        dt, last = now - last, now
        with lock:
            for p in PLANTS:
                p["soil"] -= 0.25 * dt
                if on(p["pump"]) and not world["tank_empty"]:
                    p["soil"] += 3.0 * dt
                p["soil"] = min(95.0, max(5.0, p["soil"]))


def sensors_line():
    """Formato que o sim.c lê: "wifi temp umidade adc0 ... adc7"."""
    adc = [0] * 8
    natural = natural_light()
    for p in PLANTS:
        light = min(100.0, natural + (50 if on(p["lamp"]) else 0))
        adc[p["soil_adc"]] = int(2800 - 16 * p["soil"])  # seco 2800, na água 1200
        adc[p["light_adc"]] = int(light * 40.95)
    temp = 23 + random.uniform(-0.5, 0.5)
    hum = 55 + random.uniform(-2, 2)
    return f"{int(world['wifi'])} {temp:.1f} {hum:.0f} " + " ".join(map(str, adc))


def state():
    return {
        "wifi": world["wifi"], "tank_empty": world["tank_empty"], "light": world["light"],
        "natural_light": round(natural_light()), "emergency": world["ap"],
        "esp_online": time.time() - world["seen"] < 5,
        "plants": [{"name": p["name"], "soil": round(p["soil"], 1), "pump": on(p["pump"]), "lamp": on(p["lamp"])}
                   for p in PLANTS],
    }


def action(form):
    do = form.get("do")
    if do == "wifi":
        world["wifi"] = not world["wifi"]
    elif do == "tank":
        world["tank_empty"] = not world["tank_empty"]
    elif do in ("ciclo", "dia", "noite"):
        world["light"] = do
    elif do == "dry" and form.get("plant") in ("0", "1"):
        PLANTS[int(form["plant"])]["soil"] = 15.0
    else:
        return False
    return True


class Handler(BaseHTTPRequestHandler):
    def reply(self, code, body, kind="text/plain; charset=utf-8"):
        data = body.encode()
        self.send_response(code)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        url = urllib.parse.urlparse(self.path)
        with lock:
            if url.path == "/esp":
                query = dict(urllib.parse.parse_qsl(url.query))
                world["outputs"] = int(query.get("on", 0))
                world["ap"] = query.get("ap") == "1"
                world["seen"] = time.time()
                self.reply(200, sensors_line())
            elif url.path == "/estado":
                self.reply(200, json.dumps(state()), "application/json")
            elif url.path == "/":
                with open(os.path.join(os.path.dirname(__file__), "index.html"), encoding="utf-8") as page:
                    self.reply(200, page.read(), "text/html; charset=utf-8")
            else:
                self.reply(404, "")

    def do_POST(self):
        length = int(self.headers.get("Content-Length", 0))
        form = dict(urllib.parse.parse_qsl(self.rfile.read(length).decode()))
        with lock:
            ok = self.path == "/acao" and action(form)
        self.reply(204 if ok else 400, "")

    def log_message(self, *args):
        pass


def api(path, body=None):
    data = None if body is None else json.dumps(body).encode()
    request = urllib.request.Request(BACKEND + path, data, {"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=5) as response:
        return json.load(response)


def register_plants():
    """Cadastra os vasos virtuais no painel, uma vez."""
    while True:
        try:
            existing = {p["channel"] for p in api("/api/plants") if p["device_id"] == DEVICE_ID}
            for channel, plant in enumerate(PLANTS):
                if channel not in existing:
                    api("/api/plants", {
                        "name": plant["name"], "device_id": DEVICE_ID, "channel": channel,
                        "moisture_min": 30, "moisture_max": 60, "has_pump": True, "has_lamp": True,
                        "has_camera": False, "lamp_mode": "auto",
                        "light_start_min": 0, "light_end_min": 1439,  # testar a qualquer hora
                    })
            return
        except OSError:
            time.sleep(3)  # o servidor ainda está subindo


if __name__ == "__main__":
    threading.Thread(target=evolve, daemon=True).start()
    threading.Thread(target=register_plants, daemon=True).start()
    print(f"Mundo simulado em http://localhost:{PORT}", flush=True)
    ThreadingHTTPServer(("", PORT), Handler).serve_forever()
