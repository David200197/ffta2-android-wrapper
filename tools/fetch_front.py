#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
fetch_front.py - descarga TODO el front publico de https://ffta2.dev

Solo usa la libreria estandar (Python 3.8+). Sin pip, sin Node.

Que hace
--------
1. Baja el HTML principal y unas pocas rutas "semilla" (manifest, sw, etc.).
2. Escanea cada archivo de texto (HTML / JS / CSS / JSON) buscando referencias
   a otros archivos y los baja tambien, recursivamente:
     - <script src>, <link href>, <img src>...
     - import / import() / "from" de los chunks de Vite
     - la tabla __vite__mapDeps (los chunks lazy: "assets/xxx.js")
     - new URL("/assets/x.worker.js", import.meta.url)  (workers)
     - url(...) y @import de los CSS (fuentes, imagenes, cursores)
     - cualquier string "ruta/archivo.ext" con extension conocida
3. Si un JS/CSS trae "//# sourceMappingURL=", baja el .map y (opcional) extrae
   el codigo fuente original (sourcesContent) a _sourcemaps/.
4. Guarda todo respetando la estructura de rutas y deja un _report.json.

Uso rapido
----------
    python fetch_front.py                      # -> carpeta ./screenshot/fetch_front
    python fetch_front.py -o screenshot --pretty
    python fetch_front.py --har sesion.har     # suma las URLs de un HAR
    python fetch_front.py --force              # re-descarga aunque exista

Limite conocido: si el juego arma una ruta en runtime (p. ej. `/assets/${n}.js`)
el escaner estatico no la ve. Para eso usa --har (ver --help) o --extra.
"""

import argparse
import gzip
import hashlib
import json
import mimetypes
import os
import re
import ssl
import sys
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from urllib.error import HTTPError, URLError
from urllib.parse import unquote, urldefrag, urljoin, urlparse
from urllib.request import Request, urlopen

DESKTOP_UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
)
MOBILE_UA = (
    "Mozilla/5.0 (Linux; Android 14; SM-A165F) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
)

DEFAULT_URL = "https://ffta2.dev/"
SEEDS = [
    "/", "/manifest.webmanifest", "/robots.txt", "/sitemap.xml",
    "/sw.js", "/registerSW.js", "/service-worker.js", "/favicon.ico",
]

EXTS = (
    "js|mjs|css|png|jpe?g|gif|webp|avif|svg|ico|woff2?|ttf|otf|eot|json|"
    "webmanifest|wasm|mp3|ogg|oga|wav|m4a|aac|webm|mp4|bin|txt|xml|map|"
    "glsl|frag|vert|atlas|pck|dat"
)
# Cualquier "token" entre dos comillas (sin consumir las comillas, para no
# desalinearse en JS minificado).
TOKEN_RE = re.compile(r'(?<=["\'`])([^"\'`\s\\<>{}()|*^]{2,300})(?=["\'`])')
PATH_RE = re.compile(r"^[A-Za-z0-9_@~\-./%+]+\.(?:" + EXTS + r")(?:\?[A-Za-z0-9_=&.\-%]*)?$", re.I)
ABS_RE = re.compile(r"^(?:https?:)?//", re.I)
CSS_URL_RE = re.compile(r"""url\(\s*("[^"]*"|'[^']*'|[^)\s'"]+)\s*\)""", re.I)
SOURCEMAP_RE = re.compile(r"sourceMappingURL=([^\s*'\"]+)")

TEXT_EXTS = {".html", ".htm", ".js", ".mjs", ".css", ".json", ".webmanifest", ".xml", ".svg"}
MAX_SCAN_BYTES = 8 * 1024 * 1024


class Crawler:
    def __init__(self, args):
        self.a = args
        start = urlparse(args.url)
        self.origin = "%s://%s" % (start.scheme, start.netloc)
        self.host = start.netloc.lower()
        self.out = os.path.abspath(args.out)
        self.ua = {"desktop": DESKTOP_UA, "mobile": MOBILE_UA}.get(args.ua, args.ua)
        self.ctx = ssl.create_default_context()
        self.lock = threading.Lock()
        self.seen = set()
        self.ok = []
        self.failed = []
        self.external = set()
        self.maps_extracted = 0
        self.beautify = None
        if args.pretty:
            try:
                import jsbeautifier  # type: ignore
                self.beautify = jsbeautifier.beautify
            except ImportError:
                print("[aviso] --pretty necesita:  pip install jsbeautifier   (se omite)")

    # ------------------------------------------------------------ utilidades
    def allowed(self, url):
        host = urlparse(url).netloc.lower()
        if host == self.host or host == "www." + self.host:
            return True
        if self.a.include_subdomains and host.endswith("." + self.host):
            return True
        return False

    @staticmethod
    def norm(url):
        url, _ = urldefrag(url.strip())
        return url

    def local_path(self, url):
        u = urlparse(url)
        p = unquote(u.path) or "/"
        if p.endswith("/"):
            p += "index.html"
        p = p.lstrip("/")
        if u.query:
            root, ext = os.path.splitext(p)
            p = "%s__q%s%s" % (root, hashlib.md5(u.query.encode()).hexdigest()[:8], ext)
        p = re.sub(r'[<>:"|?*\x00-\x1f]', "_", p)
        parts = [x for x in p.split("/") if x not in ("", ".", "..")]
        if u.netloc.lower() == self.host:
            base = self.out
        else:
            base = os.path.join(self.out, "_hosts", u.netloc.replace(":", "_"))
        return os.path.join(base, *parts) if parts else os.path.join(base, "index.html")

    def candidates(self, token, base):
        """Devuelve una tupla de URLs candidatas (se prueban en orden) o None."""
        token = token.strip()
        low = token.lower()
        if low.startswith(("data:", "blob:", "javascript:", "mailto:", "#")):
            return None
        if ABS_RE.match(token):
            return (self.norm(urljoin(base, token)),)
        if token.startswith("/"):
            return (self.norm(urljoin(self.origin + "/", token)),)
        rel = self.norm(urljoin(base, token))
        if token.startswith(".") or "/" not in token:
            return (rel,)
        root = self.norm(urljoin(self.origin + "/", token))  # p. ej. "assets/x.js" de mapDeps
        return (root, rel) if root != rel else (rel,)

    # ----------------------------------------------------------------- red
    def http_get(self, url):
        last = "?"
        for attempt in range(self.a.retries + 1):
            try:
                req = Request(url, headers={
                    "User-Agent": self.ua,
                    "Accept": "*/*",
                    "Accept-Language": "en-US,en;q=0.9",
                })
                with urlopen(req, timeout=self.a.timeout, context=self.ctx) as r:
                    data = r.read()
                    if (r.headers.get("Content-Encoding") or "").lower() == "gzip":
                        data = gzip.decompress(data)
                    return r.status, r.headers.get("Content-Type", "") or "", data
            except HTTPError as e:
                last = "HTTP %d" % e.code
                if e.code < 500:
                    return e.code, "", b""
            except (URLError, TimeoutError, ConnectionError, ssl.SSLError, OSError) as e:
                last = str(e)
            time.sleep(0.6 * (attempt + 1))
        return 0, last, b""

    @staticmethod
    def soft_404(url, ctype):
        """Los SPA devuelven index.html (200) para rutas que no existen."""
        ext = os.path.splitext(urlparse(url).path)[1].lower()
        return ext not in ("", ".html", ".htm") and ctype.lower().startswith("text/html")

    # ------------------------------------------------------------- proceso
    def process(self, group):
        got = None
        for url in group:
            path = self.local_path(url)
            if os.path.isfile(path) and not self.a.force:
                with open(path, "rb") as f:
                    data = f.read()
                got = (url, path, 200, mimetypes.guess_type(path)[0] or "", data, True)
                break
            status, ctype, data = self.http_get(url)
            if status == 200 and not self.soft_404(url, ctype):
                got = (url, path, status, ctype, data, False)
                break
            last = (url, status, ctype)
        if got is None:
            with self.lock:
                self.failed.append({"url": group[0], "tried": list(group), "status": last[1]})
            if self.a.verbose:
                print("[--] %s (%s)" % (group[0], last[1] or last[2]))
            return []

        url, path, status, ctype, data, cached = got
        if not cached:
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(path, "wb") as f:
                f.write(data)
        with self.lock:
            self.ok.append({"url": url, "file": os.path.relpath(path, self.out),
                            "bytes": len(data), "type": ctype})
        if not self.a.quiet:
            print("[ok] %s  (%s bytes%s)" % (url, "{:,}".format(len(data)), ", cache" if cached else ""))

        ext = os.path.splitext(urlparse(url).path)[1].lower()
        if not ext:  # "/" u otras rutas sin extension -> se guardaron como index.html
            ext = os.path.splitext(path)[1].lower()
        if self.beautify and ext in (".js", ".mjs") and not path.endswith(".pretty.js"):
            pp = path + ".pretty.js"
            if not os.path.isfile(pp):
                try:
                    with open(pp, "w", encoding="utf-8") as f:
                        f.write(self.beautify(data.decode("utf-8", "ignore")))
                except Exception as e:  # noqa
                    print("[aviso] no se pudo embellecer %s: %s" % (path, e))
        if ext == ".map" and self.a.extract_maps:
            self.extract_map(path, data)

        if ext not in TEXT_EXTS or len(data) > MAX_SCAN_BYTES:
            return []
        return self.discover(data.decode("utf-8", "ignore"), url, ext)

    def discover(self, text, base, ext):
        found = []
        for m in TOKEN_RE.finditer(text):
            t = m.group(1)
            if ABS_RE.match(t):
                if not PATH_RE.match(urlparse(t if not t.startswith("//") else "https:" + t).path.lstrip("/") or "x"):
                    continue
            elif not PATH_RE.match(t):
                continue
            found.append(t)
        if ext in (".css", ".html", ".htm", ".svg"):
            for m in CSS_URL_RE.finditer(text):
                found.append(m.group(1).strip("'\""))
        for m in SOURCEMAP_RE.finditer(text[-2000:]):
            found.append(m.group(1))

        groups = []
        for t in found:
            g = self.candidates(t, base)
            if not g:
                continue
            first = g[0]
            if not self.allowed(first):
                with self.lock:
                    self.external.add(first)
                continue
            groups.append(g)
        return self.fresh(groups)

    def fresh(self, groups):
        out = []
        with self.lock:
            for g in groups:
                if g[0] in self.seen:
                    continue
                self.seen.update(g)
                out.append(g)
        return out

    def extract_map(self, map_path, data):
        try:
            m = json.loads(data.decode("utf-8", "ignore"))
        except ValueError:
            return
        srcs, contents = m.get("sources") or [], m.get("sourcesContent") or []
        name = re.sub(r"[^A-Za-z0-9_.-]", "_", os.path.basename(map_path))
        base = os.path.join(self.out, "_sourcemaps", name)
        for i, s in enumerate(srcs):
            if i >= len(contents) or contents[i] is None:
                continue
            rel = re.sub(r"^[a-zA-Z0-9+.-]+://", "", s)
            parts = [re.sub(r'[<>:"|?*\x00-\x1f]', "_", x) for x in rel.split("/") if x not in ("", ".", "..")]
            if not parts:
                continue
            dest = os.path.join(base, *parts)
            os.makedirs(os.path.dirname(dest), exist_ok=True)
            with open(dest, "w", encoding="utf-8") as f:
                f.write(contents[i])
            self.maps_extracted += 1

    # ----------------------------------------------------------------- run
    def run(self):
        os.makedirs(self.out, exist_ok=True)
        seeds = [urljoin(self.origin + "/", s) for s in SEEDS]
        seeds[0] = self.norm(self.a.url)
        for e in self.a.extra or []:
            seeds.append(self.norm(urljoin(self.origin + "/", e)))
        if self.a.har:
            seeds += self.from_har(self.a.har)
        pending = self.fresh([(self.norm(s),) for s in seeds if self.allowed(self.norm(s))])

        print("Destino : %s" % self.out)
        print("UA      : %s" % ("mobile" if self.ua == MOBILE_UA else "desktop" if self.ua == DESKTOP_UA else "custom"))
        t0 = time.time()
        with ThreadPoolExecutor(max_workers=self.a.workers) as ex:
            while pending:
                results = list(ex.map(self.process, pending))
                pending = [g for r in results for g in r]
        self.report(time.time() - t0)

    def from_har(self, path):
        try:
            with open(path, "r", encoding="utf-8") as f:
                har = json.load(f)
            urls = [e["request"]["url"] for e in har["log"]["entries"]]
        except Exception as e:  # noqa
            print("[aviso] HAR ilegible (%s): %s" % (path, e))
            return []
        print("HAR     : %d URLs" % len(urls))
        return urls

    def report(self, secs):
        rep = {
            "start": self.a.url, "seconds": round(secs, 1),
            "downloaded": len(self.ok), "failed": len(self.failed),
            "external": sorted(self.external),
            "sourcemap_files_extracted": self.maps_extracted,
            "files": sorted(self.ok, key=lambda x: x["file"]),
            "misses": self.failed,
        }
        with open(os.path.join(self.out, "_report.json"), "w", encoding="utf-8") as f:
            json.dump(rep, f, indent=2, ensure_ascii=False)
        total = sum(x["bytes"] for x in self.ok)
        print("")
        print("Listo en %.1fs: %d archivos (%.2f MB), %d no encontrados, %d externos omitidos."
              % (secs, len(self.ok), total / 1048576.0, len(self.failed), len(self.external)))
        if self.maps_extracted:
            print("Source maps: %d archivos de codigo fuente en _sourcemaps/" % self.maps_extracted)
        print("Reporte : %s" % os.path.join(self.out, "_report.json"))
        if not self.ok:
            print("\nNo se bajo nada. Revisa la conexion / URL (usa -v para ver los fallos).")


def main():
    p = argparse.ArgumentParser(description="Descarga el front publico de ffta2.dev (HTML/JS/CSS/assets).")
    p.add_argument("url", nargs="?", default=DEFAULT_URL, help="URL de partida (def: %s)" % DEFAULT_URL)
    p.add_argument("-o", "--out", default="screenshot/fetch_front", help="carpeta de salida (def: screenshot/fetch_front)")
    p.add_argument("-j", "--workers", type=int, default=8, help="descargas en paralelo (def: 8)")
    p.add_argument("--ua", default="desktop", help="desktop | mobile | <cadena UA propia> (def: desktop)")
    p.add_argument("--force", action="store_true", help="re-descarga aunque el archivo ya exista")
    p.add_argument("--include-subdomains", action="store_true", help="tambien *.ffta2.dev (p. ej. server.ffta2.dev)")
    p.add_argument("--har", help="archivo .har de Chrome: suma sus URLs (cubre rutas armadas en runtime)")
    p.add_argument("--extra", action="append", help="URL/ruta adicional (repetible), p. ej. --extra /assets/foo.js")
    p.add_argument("--no-extract-maps", dest="extract_maps", action="store_false",
                   help="no extraer sourcesContent de los .map")
    p.add_argument("--pretty", action="store_true", help="crea copias .pretty.js legibles (pip install jsbeautifier)")
    p.add_argument("--timeout", type=int, default=30)
    p.add_argument("--retries", type=int, default=2)
    p.add_argument("-q", "--quiet", action="store_true", help="no listar cada archivo")
    p.add_argument("-v", "--verbose", action="store_true", help="mostrar tambien los 404")
    args = p.parse_args()
    try:
        Crawler(args).run()
    except KeyboardInterrupt:
        print("\nCancelado.")
        sys.exit(130)


if __name__ == "__main__":
    main()