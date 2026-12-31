"""Release APIs. Keep retryable requests separate from ambiguous upload failures."""

import hashlib
import http.client
import json
import os
import re
import time
import uuid
from urllib.error import HTTPError
from urllib.parse import quote
from urllib.request import HTTPRedirectHandler, Request, build_opener

from plan import CURSEFORGE_ENVIRONMENTS, LOADERS, require

MODRINTH = "https://api.modrinth.com/v2"
CURSEFORGE = "https://minecraft.curseforge.com/api"


class NoRedirect(HTTPRedirectHandler):
    # Never forward a publishing credential to a redirect destination.
    def redirect_request(self, *args):
        return None


class Rejected(RuntimeError):
    """A server explicitly refused the upload, so it can safely be attempted again."""


def request(service, url, method="GET", data=None, content_type="application/json"):
    token = os.environ[service.upper() + "_TOKEN"]
    headers = {"User-Agent": "chaoji233/Keel release (https://github.com/chaoji233/Keel)"}
    if service == "curseforge":
        headers["X-Api-Token"] = token
    else:
        headers["Authorization"] = ("Bearer " if service == "github" else "") + token
    if data is not None:
        headers["Content-Type"] = content_type
        if not isinstance(data, bytes):
            data = json.dumps(data).encode()
    req = Request(url, data, headers, method=method)
    for attempt in range(4):
        delay = 2 ** (attempt + 1)
        try:
            with build_opener(NoRedirect()).open(req, timeout=120) as response:
                return json.load(response)
        except HTTPError as error:
            error.close()
            retry = error.headers.get("Retry-After", "")
            limited = error.code == 429 or (error.code == 403 and retry)
            if attempt == 3 or not (limited or (method != "POST" and error.code >= 500)):
                exc = Rejected if error.code in (400, 401, 403, 404, 413, 415, 422, 429) else RuntimeError
                raise exc(f"{service} {method} failed (HTTP {error.code})") from None
            if retry.isdigit():
                delay = max(delay, int(retry))
        except (OSError, http.client.HTTPException):
            if method == "POST" or attempt == 3:
                raise RuntimeError(f"{service} {method} connection failed") from None
        time.sleep(delay)


def multipart(field, metadata, filename, data):
    boundary = uuid.uuid4().hex
    start = (
        f'--{boundary}\r\nContent-Disposition: form-data; name="{field}"\r\n'
        'Content-Type: application/json\r\n\r\n'
        f'{json.dumps(metadata)}\r\n--{boundary}\r\n'
        f'Content-Disposition: form-data; name="file"; filename="{filename}"\r\n'
        'Content-Type: application/java-archive\r\n\r\n'
    )
    return start.encode() + data + f"\r\n--{boundary}--\r\n".encode(), f"multipart/form-data; boundary={boundary}"


def check_catalogs(jars, project):
    require(request("modrinth", MODRINTH + "/project/" + project)["id"] == project,
            "Use the Modrinth project ID, not its slug")
    request("modrinth", MODRINTH + "/user")
    games = {v["version"] for v in request("modrinth", MODRINTH + "/tag/game_version")}
    loaders = {v["name"] for v in request("modrinth", MODRINTH + "/tag/loader")
               if "mod" in v["supported_project_types"] or "plugin" in v["supported_project_types"]}
    versions = {v["name"] for v in request("curseforge", CURSEFORGE + "/game/versions")}
    missing = {"CurseForge " + name for name in CURSEFORGE_ENVIRONMENTS if name not in versions}
    for jar in jars:
        game, loader = jar.target.split("-")
        missing.update("Modrinth " + name for name, values in ((game, games), (loader, loaders))
                       if name not in values)
        missing.update("CurseForge " + name for name in (game, LOADERS[loader]) if name not in versions)
        if loader == "paper":
            # Modrinth versions list both Paper and Folia loader tags.
            for plugin_loader in ("paper", "folia"):
                if plugin_loader not in loaders:
                    missing.add("Modrinth " + plugin_loader)
    require(not missing, "Unsupported metadata: " + ", ".join(sorted(missing)))


def pages(url):
    page = 1
    while True:
        rows = request("github", f"{url}?per_page=100&page={page}")
        yield from rows
        if len(rows) < 100:
            return
        page += 1


class GitHub:
    def __init__(self, repo, release, jars, project, curse_id):
        self.api = f"https://api.github.com/repos/{repo}"
        self.release = release
        self.repo = repo
        self.jars = jars
        content = "\n".join(f"{jar.filename}:{jar.sha256}" for jar in jars)
        self.identity = {
            "sha": os.environ["GITHUB_SHA"], "files": hashlib.sha256(content.encode()).hexdigest(),
            "modrinth": project, "curseforge": curse_id,
        }
        self.state = {**self.identity, "receipts": {}}

    def body(self):
        return self.release.notes + "\n\n<!-- keel-release " + json.dumps(self.state, sort_keys=True) + " -->"

    def open(self, create=False):
        # The tag endpoint omits drafts. List releases with write access to resume partial uploads.
        tag = self.release.tag
        existing = next((r for r in pages(self.api + "/releases") if r["tag_name"] == tag), None)
        if existing:
            marker = re.search(r"<!-- keel-release (.+) -->\s*\Z", existing["body"] or "")
            require(marker, "Refusing to modify a release without Keel state")
            self.state = json.loads(marker[1])
            require(all(self.state.get(k) == v for k, v in self.identity.items()),
                    "Release inputs changed. Re-run the failed job with the original artifacts")
            require(existing["body"][:marker.start()].strip().replace("\r\n", "\n") == self.release.notes,
                    "Release notes changed since publication")
        else:
            require(create, "GitHub release not found")
            existing = request("github", self.api + "/releases", "POST", {
                "tag_name": tag, "name": f"Keel {self.release.version}", "body": self.body(),
                "draft": True, "prerelease": self.release.channel != "release",
            })
        self.url = self.api + f'/releases/{existing["id"]}'
        return existing

    def publish(self, directory, report):
        release = self.open(create=True)
        assets = {a["name"]: a for a in pages(self.url + "/assets")}
        for jar in self.jars:
            name = jar.filename
            report.current = name
            asset = assets.get(name)
            if asset:
                status = "skipped"
            else:
                require(release["draft"], f"Missing asset on published release: {name}")
                url = f'https://uploads.github.com/repos/{self.repo}/releases/{release["id"]}/assets'
                asset = request("github", url + "?name=" + quote(name), "POST",
                                (directory / name).read_bytes(), "application/java-archive")
                status = "uploaded"
                time.sleep(2)
            require(asset["state"] == "uploaded" and asset["digest"] == "sha256:" + jar.sha256,
                    f"Invalid or conflicting GitHub asset: {name}")
            report.record(name, status, asset["browser_download_url"])
        if release["draft"]:
            report.current = self.release.tag
            request("github", self.url, "PATCH", {"draft": False})

    def checkpoint(self):
        request("github", self.url, "PATCH", {"body": self.body()})

    def curseforge(self, directory, report):
        require(not self.open()["draft"], "GitHub publication is incomplete")
        project = self.identity["curseforge"]
        receipts = self.state["receipts"]
        pending = self.state.get("pending")
        require(not pending, f"Check the CurseForge dashboard for {pending} before retrying. See docs/releasing.md")
        for jar in self.jars:
            name = jar.filename
            report.current = name
            if name in receipts:
                status = "skipped"
            else:
                meta = jar.metadata(self.release, self.identity["modrinth"])["curseforge"]
                payload = multipart("metadata", meta, name, (directory / name).read_bytes())
                # The upload API has no file listing or idempotency key. Persist intent first.
                self.state["pending"] = name
                self.checkpoint()
                try:
                    result = request("curseforge", f"{CURSEFORGE}/projects/{project}/upload-file", "POST", *payload)
                except Rejected:
                    del self.state["pending"]
                    self.checkpoint()
                    raise
                require(isinstance(result["id"], int) and result["id"] > 0, "Invalid CurseForge receipt")
                receipts[name] = result["id"]
                del self.state["pending"]
                self.checkpoint()
                status = "uploaded"
                time.sleep(3)
            report.record(name, status, f"https://www.curseforge.com/projects/{project}/files/{receipts[name]}")


def modrinth(release, jars, directory, project, report):
    versions = request("modrinth", f"{MODRINTH}/project/{project}/version")
    for jar in jars:
        report.current = jar.filename
        meta = jar.metadata(release, project)["modrinth"]
        matches = [v for v in versions if v["version_number"] == meta["version_number"]]
        if matches:
            require(len(matches) == 1, "Ambiguous Modrinth version")
            version = matches[0]
            status = "skipped"
        else:
            payload = multipart("data", meta, jar.filename, (directory / jar.filename).read_bytes())
            version = request("modrinth", MODRINTH + "/version", "POST", *payload)
            status = "uploaded"
            time.sleep(2)
        require(all(version.get(key) == meta[key] for key in ("game_versions", "loaders", "version_type", "environment"))
                and any(f["hashes"]["sha512"] == jar.sha512 for f in version["files"]),
                f"Conflicting Modrinth version: {meta['version_number']}")
        report.record(jar.filename, status, f"https://modrinth.com/mod/{project}/version/{version['id']}")
