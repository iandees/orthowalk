"""Line up an OrthoWalk GeoTIFF with aerial imagery by hand, and save corrected copies of it and its pins.

    uv run tools/align.py map.tif [pins.geojson]      (needs GDAL's command line tools)

Serves a page on this computer only. The originals are never changed.
"""
import argparse, http.server, json, math, re, subprocess, tempfile, webbrowser
from pathlib import Path

R = 6378137


def transform(t, gt, w, h):
    """The move chosen on the page, as a function on web-mercator metres: turn and scale about the centre, then shift."""
    cx, cy = gt[0] + w * gt[1] / 2, gt[3] + h * gt[5] / 2
    a = -math.radians(t["turn"])
    c, s = t["scale"] * math.cos(a), t["scale"] * math.sin(a)
    move = lambda x, y: (cx + t["dx"] + c * (x - cx) - s * (y - cy), cy + t["dy"] + s * (x - cx) + c * (y - cy))
    return move, c, s


def save(t, tif, pins, gt, w, h, tmp):
    t = {k: float(t[k]) for k in ("dx", "dy", "turn", "scale")}
    move, c, s = transform(t, gt, w, h)
    out = tif.with_name(tif.stem + "-aligned.tif")
    vrt = Path(tmp) / "moved.vrt"
    subprocess.run(["gdal_translate", "-q", "-of", "VRT", str(tif.resolve()), str(vrt)], check=True)
    x, y = move(gt[0], gt[3])
    new = ", ".join(repr(v) for v in (x, c * gt[1], -s * gt[5], y, s * gt[1], c * gt[5]))
    vrt.write_text(re.sub("<GeoTransform>.*?</GeoTransform>", f"<GeoTransform>{new}</GeoTransform>", vrt.read_text()))
    subprocess.run(["gdalwarp", "-q", "-overwrite", "-r", "bilinear", "-tr", str(gt[1]), str(gt[1]),
                    "-co", "COMPRESS=DEFLATE", "-co", "TILED=YES", str(vrt), str(out)], check=True)
    saved = [out]
    if pins:
        data = json.loads(pins.read_text())
        for f in data["features"]:
            lon, lat = f["geometry"]["coordinates"][:2]
            x, y = move(R * math.radians(lon), R * math.log(math.tan(math.pi / 4 + math.radians(lat) / 2)))
            f["geometry"]["coordinates"] = [math.degrees(x / R), math.degrees(2 * math.atan(math.exp(y / R)) - math.pi / 2)]
        saved.append(pins.with_name(pins.stem + "-aligned.geojson"))
        saved[-1].write_text(json.dumps(data, indent=1))
    return saved


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("tif", type=Path)
    p.add_argument("pins", type=Path, nargs="?")
    p.add_argument("--port", type=int, default=8766)
    a = p.parse_args()
    info = json.loads(subprocess.run(["gdalinfo", "-json", str(a.tif)], capture_output=True, text=True, check=True).stdout)
    (w, h), gt = info["size"], info["geoTransform"]
    with tempfile.TemporaryDirectory() as tmp:
        f = min(1, 4000 / max(w, h))
        pw, ph = round(w * f), round(h * f)
        subprocess.run(["gdal_translate", "-q", "-of", "PNG", "-r", "average", "-outsize", str(pw), str(ph), str(a.tif), f"{tmp}/preview.png"], check=True)
        features = json.loads(a.pins.read_text())["features"] if a.pins else []
        meta = {"gt": gt, "w": w, "h": h, "pw": pw, "ph": ph, "pins": [
            {"name": q["properties"].get("name", ""), "lon": q["geometry"]["coordinates"][0], "lat": q["geometry"]["coordinates"][1]} for q in features]}
        pages = {"/": ("text/html", Path(__file__).with_name("align.html").read_bytes()),
                 "/meta.json": ("application/json", json.dumps(meta).encode()),
                 "/preview.png": ("image/png", Path(tmp, "preview.png").read_bytes())}

        class Handler(http.server.BaseHTTPRequestHandler):
            def reply(self, code, kind, body):
                self.send_response(code)
                self.send_header("Content-Type", kind)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def do_GET(self):
                self.reply(200, *pages[self.path]) if self.path in pages else self.reply(404, "text/plain", b"Not found")

            def do_POST(self):
                # A JSON content type can't be sent by another website without a permission check, which fails here.
                if self.path != "/save" or self.headers.get("Content-Type") != "application/json":
                    return self.reply(404, "text/plain", b"Not found")
                try:
                    t = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                    done = save(t, a.tif, a.pins, gt, w, h, tmp)
                    self.reply(200, "text/plain; charset=utf-8", ("Saved " + " and ".join(str(f.resolve()) for f in done)).encode())
                except Exception as e:
                    self.reply(500, "text/plain; charset=utf-8", f"Could not save: {e}".encode())

            def log_message(self, *args): pass

        server = http.server.ThreadingHTTPServer(("127.0.0.1", a.port), Handler)
        url = f"http://127.0.0.1:{a.port}/"
        print(f"Open {url}   (Ctrl-C to stop)", flush=True)
        webbrowser.open(url)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    main()
