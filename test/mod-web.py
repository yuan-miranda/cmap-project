"""A small page on this PC: paste a Modrinth link, and its Fabric 26.3 version is put on the Minecraft server.

  python mod-web.py      then use http://127.0.0.1:8765 (it opens by itself); Ctrl+C stops it

Uses the FTP login in .env, like deploy-mods.py. Only this PC can open the page.
"""
import hashlib
import html
import importlib
import sys
sys.path.insert(0, str(__import__('pathlib').Path(__file__).resolve().parent.parent))
import json
import re
import secrets
import urllib.error
import urllib.parse
import urllib.request
import webbrowser
from http.server import BaseHTTPRequestHandler, HTTPServer

deploy = importlib.import_module("deploy-mods")
GAME, LOADER, PORT = "26.3", "fabric", 8765
API = "https://api.modrinth.com/v2/"
AGENT = {"User-Agent": "yuan-miranda/cmap mod-web"}
TOKEN = secrets.token_urlsafe(16)  # so that other websites cannot press the buttons
LINK = re.compile(r"modrinth\.com(?::\d+)?/(?:mod|plugin|datapack|project)/([\w!@$()`.+,\"\-']+)(?:/version/([^/?#\s]+))?")
plans = {}


def get(url):
    with urllib.request.urlopen(urllib.request.Request(url, headers=AGENT), timeout=60) as response:
        return response.read()


def api(path):
    return json.loads(get(API + path))


def main_file(version):
    files = version["files"]
    return next((f for f in files if f["primary"]), files[0])


def server_mods():
    env = deploy.settings()
    ftp = deploy.connect(env)
    ftp.cwd(env.get("FTP_MODS_DIR") or "mods")
    names = [name.rsplit("/", 1)[-1] for name in ftp.nlst()]
    ftp.voidcmd("TYPE I")
    return ftp, names


def add(plan, project_id, wanted, names, seen, required_by=None):
    """Adds a mod, and the mods it needs that the server does not have, to the plan."""
    project = api(f"project/{urllib.parse.quote(project_id)}")
    if project["id"] in seen:
        return
    seen.add(project["id"])
    title = project["title"]
    every = api(f"project/{project['id']}/version")
    ours = {f["filename"] for v in every for f in v["files"]}
    present = [n for n in names if n in ours]
    if required_by and present:
        return  # a needed mod that is already there is left as it is
    if project.get("server_side") == "unsupported":
        if required_by:
            return
        raise ValueError(f"{title} is a client-only mod, it does nothing on the server.")

    fits = [v for v in every if GAME in v["game_versions"] and LOADER in v["loaders"]]
    if wanted:
        fits = [v for v in fits if wanted in (v["id"], v["version_number"])]
    if not fits:
        needed = f" (needed by {required_by})" if required_by else ""
        raise ValueError(f"{title}{needed} has no {LOADER} version for {GAME}" + (" with that version number." if wanted else "."))
    version = next((v for v in fits if v["version_type"] == "release"), fits[0])
    file = main_file(version)
    name = file["filename"]
    if not name.endswith(".jar") or re.search(r"[/\\\r\n]", name):
        raise ValueError(f"{title}: unexpected file name {name!r}.")

    old = [n for n in present if n != name]
    if name not in names or old:
        plan["items"].append({"title": title, "number": version["version_number"], "type": version["version_type"],
                              "name": name, "url": file["url"], "sha512": file["hashes"]["sha512"],
                              "upload": name not in names, "old": old, "required_by": required_by})
    else:
        plan["notes"].append(f"{title} {version['version_number']} is already on the server.")

    if not present:
        plain = re.sub(r"[^a-z0-9]", "", project["slug"].lower())
        alike = [n for n in names if re.sub(r"[^a-z0-9]", "", n.lower()).startswith(plain)]
        if alike:
            plan["notes"].append(f"Check these, they look like {title} but are not removed: {', '.join(alike)}")

    for need in version["dependencies"]:
        if not need.get("project_id"):
            continue
        if need["dependency_type"] == "required":
            add(plan, need["project_id"], None, names, seen, title)
        elif need["dependency_type"] == "incompatible":
            clash = {f["filename"] for v in api(f"project/{need['project_id']}/version") for f in v["files"]}
            for n in sorted(clash.intersection(names)):
                plan["notes"].append(f"Warning: {title} says it does not work with {n}, which is on the server.")


def make_plan(link):
    found = LINK.search(link)
    if not found:
        raise ValueError("Paste a Modrinth link, like https://modrinth.com/mod/lithium")
    ftp, names = server_mods()
    ftp.quit()
    plan = {"items": [], "notes": []}
    add(plan, urllib.parse.unquote(found[1]), found[2] and urllib.parse.unquote(found[2]), names, set())
    return plan


def install(plan):
    log = []
    # download everything first, so a failed download changes nothing on the server
    for item in plan["items"]:
        if item["upload"]:
            item["data"] = get(item["url"])
            if hashlib.sha512(item["data"]).hexdigest() != item["sha512"]:
                raise ValueError(f"{item['name']} downloaded wrong, nothing was changed.")
    ftp, names = server_mods()
    for item in plan["items"]:
        if item["upload"]:
            deploy.upload(ftp, item["name"], item["data"], item["name"] in names)
            log.append(f"uploaded {item['name']}")
        for old in item["old"]:
            if old in names:
                ftp.delete(old)
                log.append(f"removed {old}")
    ftp.quit()
    return log


def page(body=""):
    return f"""<!doctype html><meta charset="utf-8"><title>Server mods</title>
<style>body{{font:16px system-ui;max-width:640px;margin:40px auto;padding:0 16px}}
input[name=link]{{width:100%;box-sizing:border-box;padding:8px;font:inherit;margin-bottom:8px}}
button{{padding:8px 16px;font:inherit}}li{{margin-bottom:6px}}</style>
<h1>Server mods</h1>
<form method="post" action="/check"><input type="hidden" name="token" value="{TOKEN}">
<input name="link" placeholder="https://modrinth.com/mod/..." required autofocus>
<button>Check</button></form>{body}"""


def show(plan):
    e = html.escape
    out = "".join(f"<p>{e(note)}</p>" for note in plan["notes"])
    if not plan["items"]:
        return out + "<p>Nothing to change.</p>"
    out += "<h2>This will change</h2><ul>"
    for item in plan["items"]:
        why = f" (needed by {e(item['required_by'])})" if item["required_by"] else ""
        beta = "" if item["type"] == "release" else f" <b>{e(item['type'])} version</b>"
        out += f"<li><b>{e(item['title'])}</b> {e(item['number'])}{beta}{why}<br>"
        out += f"add {e(item['name'])}" if item["upload"] else f"keep {e(item['name'])}"
        out += "".join(f"<br>remove {e(old)}" for old in item["old"]) + "</li>"
    key = secrets.token_urlsafe(8)
    plans[key] = plan
    return out + (f'</ul><form method="post" action="/install"><input type="hidden" name="token" value="{TOKEN}">'
                  f'<input type="hidden" name="plan" value="{key}"><button>Install</button></form>')


class Handler(BaseHTTPRequestHandler):
    def send(self, status, text):
        data = text.encode()
        self.send_response(status)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def local(self):
        return self.headers.get("Host") in (f"127.0.0.1:{PORT}", f"localhost:{PORT}")

    def do_GET(self):
        if not self.local() or self.path != "/":
            return self.send(404, "Not found")
        self.send(200, page())

    def do_POST(self):
        length = min(int(self.headers.get("Content-Length") or 0), 10000)
        form = dict(urllib.parse.parse_qsl(self.rfile.read(length).decode()))
        if not self.local() or not secrets.compare_digest(form.get("token", "").encode(), TOKEN.encode()):
            return self.send(403, page("<p>Reload the page and try again.</p>"))
        try:
            if self.path == "/check":
                body = show(make_plan(form.get("link", "")))
            elif self.path == "/install" and form.get("plan") in plans:
                done = install(plans.pop(form["plan"]))
                body = "".join(f"<p>{html.escape(line)}</p>" for line in done)
                body += "<p><b>Done. Restart the Minecraft server to load it.</b></p>"
            else:
                body = "<p>Check the link again.</p>"
        except urllib.error.HTTPError as error:
            body = "<p>Modrinth has no such mod.</p>" if error.code == 404 else f"<p>Modrinth error {error.code}.</p>"
        except (Exception, SystemExit) as error:  # deploy-mods stops with SystemExit
            body = f"<p>{html.escape(str(error))}</p>"
        self.send(200, page(body))

    def log_message(self, *args):
        pass


if __name__ == "__main__":
    server = HTTPServer(("127.0.0.1", PORT), Handler)
    print(f"Open http://127.0.0.1:{PORT}  (Ctrl+C to stop)")
    webbrowser.open(f"http://127.0.0.1:{PORT}")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
