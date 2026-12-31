"""Offline checks for the tag gate, archive checks and publisher recovery."""

import hashlib
import json
import os
from email import policy
from email.parser import BytesParser
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, patch
from urllib.error import HTTPError
from urllib.parse import parse_qs, urlsplit
import zipfile

from plan import NATIVES, Jar, Release, plan
import release
import services


NOTES = "## 1.0.0 — Unreleased\n\nSee [guide](docs/guide.md).\n## 0.9.0\nold"
REPO = "example/keel"
VERSION = Release.read("v1.0.0-rc.2", NOTES, REPO)


class Planning(unittest.TestCase):
    def test_tags_and_notes(self):
        for suffix, channel in [("", "release"), ("-alpha.1", "alpha"), ("-beta.2", "beta"), ("-rc.2", "beta")]:
            tag = "v1.0.0" + suffix
            result = Release.read(tag, NOTES, REPO)
            self.assertEqual(result.channel, channel)
            self.assertEqual(result.notes, f"See [guide](https://github.com/{REPO}/blob/{tag}/docs/guide.md).")
        for bad in ("v1.2", "v01.0.0", "1.0.0", "v1.0.0;exit", "v1.0.0-rc", "v1.0.1", "v1.0.0\n"):
            with self.assertRaises(ValueError):
                Release.read(bad, NOTES, REPO)

    def test_whitelist(self):
        targets = "1.17-fabric\n1.20.1-neoforge\n"
        jars = plan(VERSION, targets, "1.20.1-neoforge")
        self.assertEqual(len(jars), 1)
        meta = jars[0].metadata(VERSION, "test")
        self.assertEqual(meta["modrinth"]["loaders"], ["neoforge"])
        self.assertEqual(meta["modrinth"]["environment"], "client_or_server_prefers_both")
        self.assertEqual(meta["curseforge"]["gameVersionNames"], ["1.20.1", "NeoForge", "Client", "Server"])
        self.assertEqual(meta["modrinth"]["version_type"], "beta")
        for selection in ("1.17-forge", "../bad", ","):
            with self.assertRaises(ValueError):
                plan(VERSION, targets, selection)

    def test_paper_targets_plan_and_metadata(self):
        targets = "1.20.6-paper\n1.21.1-paper\n26.4.1-paper\n"
        jars = plan(VERSION, targets, "*-paper")
        self.assertEqual(len(jars), 3)
        meta = jars[0].metadata(VERSION, "test")
        self.assertEqual(meta["modrinth"]["loaders"], ["paper", "folia"])
        self.assertEqual(meta["modrinth"]["environment"], "server_only")
        self.assertEqual(meta["curseforge"]["gameVersionNames"], ["1.20.6", "Paper", "Server"])
        with self.assertRaises(ValueError):
            plan(VERSION, targets, "*-spigot")

    def test_paper_archive_gate(self):
        target = "1.21.1-paper"
        version = VERSION.version + "+" + target
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            path = root / f"keel-{version}.jar"
            for supported in (True, False):
                with zipfile.ZipFile(path, "w") as jar:
                    jar.writestr("META-INF/MANIFEST.MF", "Stonecutter-Node-Project: " + target)
                    plugin = f"name: Keel\nversion: '{version}'\nmain: dev.keel.paper.KeelPaperPlugin\n"
                    if supported:
                        plugin += "folia-supported: true\n"
                    jar.writestr("plugin.yml", plugin)
                    jar.writestr("dev/keel/paper/KeelPaperPlugin.class", b"\xca\xfe\xba\xbe")
                    jar.writestr("natives/keel/index.properties",
                                 "\n".join(f"{n}=0 1 " + "a" * 64 for n in NATIVES))
                    for cpu in {name.split("-")[1] for name in NATIVES}:
                        jar.writestr(f"natives/keel/{cpu}.xz", b"x")
                if supported:
                    self.assertEqual(plan(VERSION, target, "", root)[0].target, target)
                else:
                    with self.assertRaisesRegex(ValueError, "Folia"):
                        plan(VERSION, target, "", root)

    def test_archive_gate_and_offline_simulation(self):
        with tempfile.TemporaryDirectory() as tmp, patch("services.build_opener") as network:
            root = Path(tmp)
            target = "1.17-fabric"
            version = VERSION.version + "+" + target
            path = root / f"keel-{version}.jar"
            with self.assertRaises(ValueError):
                plan(VERSION, target, "", root)
            with zipfile.ZipFile(path, "w") as jar:
                jar.writestr("META-INF/MANIFEST.MF", "Stonecutter-Node-Project: " + target)
                jar.writestr("fabric.mod.json", json.dumps({"id": "keel", "version": version}))
                jar.writestr("natives/keel/index.properties", "macos-aarch64=0 1 hash")
            with self.assertRaisesRegex(ValueError, "12 native"):
                plan(VERSION, target, "", root)
            with zipfile.ZipFile(path, "w") as jar:
                jar.writestr("META-INF/MANIFEST.MF", "Stonecutter-Node-Project: " + target)
                jar.writestr("fabric.mod.json", json.dumps({"id": "keel", "version": version}))
                jar.writestr("natives/keel/index.properties", "\n".join(f"{n}=0 1 " + "a" * 64 for n in NATIVES))
                for cpu in {name.split("-")[1] for name in NATIVES}:
                    jar.writestr(f"natives/keel/{cpu}.xz", b"x")
            jars = plan(VERSION, target, "", root)
            release.simulate("dry-run", VERSION, jars, root, root / "out.json", Mock())
            self.assertEqual(json.loads((root / "out.json").read_text())["published"], 0)
            network.assert_not_called()

    def test_no_manual_or_disabled_publication(self):
        for event, enabled, ref in [("workflow_dispatch", "true", "refs/tags/" + VERSION.tag),
                                    ("push", "false", "refs/tags/" + VERSION.tag),
                                    ("push", "true", "refs/heads/main")]:
            with patch.dict(os.environ, GITHUB_EVENT_NAME=event, KEEL_PUBLISH=enabled,
                            GITHUB_REF=ref, GITHUB_ACTIONS="true"), self.assertRaisesRegex(ValueError, "tag push"):
                release.live_config("github", VERSION.tag)

    def test_curseforge_catalog(self):
        jars = plan(VERSION, "1.17-fabric", "")
        for missing in (None, "1.17", "Fabric", "Client", "Server"):
            versions = [{"name": name} for name in ("1.17", "Fabric", "Client", "Server") if name != missing]
            responses = [{"id": "test"}, {}, [{"version": "1.17"}],
                         [{"name": "fabric", "supported_project_types": ["mod"]}], versions]
            with self.subTest(missing=missing), patch("services.request", side_effect=responses):
                if missing is None:
                    services.check_catalogs(jars, "test")
                else:
                    with self.assertRaisesRegex(ValueError, "CurseForge " + missing):
                        services.check_catalogs(jars, "test")

    def test_retry_only_safe_requests(self):
        with patch.dict(os.environ, MODRINTH_TOKEN="test"), patch("services.build_opener") as opener, \
                patch("services.time.sleep") as wait:
            send = opener.return_value.open
            send.side_effect = HTTPError("url", 429, "slow", {"Retry-After": "6"}, None)
            with self.assertRaises(services.Rejected):
                services.request("modrinth", services.MODRINTH, "POST")
            self.assertEqual(send.call_count, 4)
            wait.assert_any_call(6)
            send.reset_mock()
            send.side_effect = TimeoutError()
            with self.assertRaises(RuntimeError):
                services.request("modrinth", services.MODRINTH, "POST")
            send.assert_called_once()


class FakeServices:
    """Parse actual multipart bodies, recording only in-memory receipts."""

    def __init__(self):
        self.releases = []
        self.assets = []
        self.versions = []
        self.files = []
        self.fail = None

    def __call__(self, service, url, method="GET", data=None, content_type=None):
        if service == "github":
            if method == "GET":
                return self.assets if urlsplit(url).path.endswith("/assets") else self.releases
            if method == "PATCH":
                self.releases[0].update(data)
                return self.releases[0]
            if url.endswith("/releases"):
                self.releases.append(dict(data, id=1))
                return self.releases[0]
            name = parse_qs(urlsplit(url).query)["name"][0]
            self.assets.append(dict(name=name, state="uploaded", browser_download_url=url,
                                    digest="sha256:" + hashlib.sha256(data).hexdigest()))
            return self.assets[-1]
        if service == "modrinth" and method == "GET":
            return self.versions
        message = BytesParser(policy=policy.default).parsebytes(b"Content-Type: " + content_type.encode() + b"\r\n\r\n" + data)
        field, file = message.iter_parts()
        meta = json.loads(field.get_payload(decode=True))
        assert file.get_param("name", header="content-disposition") == "file"
        if service == "modrinth":
            assert field.get_param("name", header="content-disposition") == "data"
            assert meta["environment"] == "client_or_server_prefers_both"
            digest = hashlib.sha512(file.get_payload(decode=True)).hexdigest()
            self.versions.append(dict(meta, id=str(len(self.versions)), files=[{"hashes": {"sha512": digest}}]))
            return self.versions[-1]
        assert field.get_param("name", header="content-disposition") == "metadata"
        assert {"Client", "Server"}.issubset(meta["gameVersionNames"])
        if self.fail:
            raise self.fail
        self.files.append(file.get_filename())
        return {"id": len(self.files)}


class Recovery(unittest.TestCase):
    def setUp(self):
        self.fake = FakeServices()
        self.enterContext(patch("services.request", side_effect=self.fake))
        self.enterContext(patch("services.time.sleep"))
        self.enterContext(patch.dict(os.environ, GITHUB_SHA="abc"))
        self.directory = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.jars = []
        targets = Path(os.environ["KEEL_TEST_TARGETS"]).read_text() if "KEEL_TEST_TARGETS" in os.environ else (
            "1.17-fabric 1.18-forge 1.21.1-neoforge")
        for jar in plan(VERSION, targets, ""):
            b = jar.filename.encode()
            (self.directory / jar.filename).write_bytes(b)
            self.jars.append(Jar(jar.target, jar.filename, hashlib.sha256(b).hexdigest(), hashlib.sha512(b).hexdigest()))
        self.report = Mock()

    def github(self):
        return services.GitHub(REPO, VERSION, self.jars, "mod", "123")

    def test_resume_all_three_and_reject_conflicts(self):
        for _ in range(2):
            self.github().publish(self.directory, self.report)
            services.modrinth(VERSION, self.jars, self.directory, "mod", self.report)
            self.github().curseforge(self.directory, self.report)
        self.assertFalse(self.fake.releases[0]["draft"])
        self.assertTrue(self.fake.releases[0]["prerelease"])
        self.assertEqual([len(x) for x in (self.fake.assets, self.fake.versions, self.fake.files)], [len(self.jars)] * 3)
        self.fake.versions[0]["files"][0]["hashes"]["sha512"] = "different"
        with self.assertRaisesRegex(ValueError, "Conflicting"):
            services.modrinth(VERSION, self.jars, self.directory, "mod", self.report)
        self.jars.pop()
        with self.assertRaisesRegex(ValueError, "inputs changed"):
            self.github().publish(self.directory, self.report)

    def test_modrinth_environment_conflict(self):
        services.modrinth(VERSION, self.jars, self.directory, "mod", self.report)
        self.fake.versions[0]["environment"] = "unknown"
        with self.assertRaisesRegex(ValueError, "Conflicting Modrinth version"):
            services.modrinth(VERSION, self.jars, self.directory, "mod", self.report)
        self.assertEqual(len(self.fake.versions), len(self.jars))

    def test_uncertain_upload_must_not_repeat(self):
        self.github().publish(self.directory, self.report)
        self.fake.fail = TimeoutError()
        with self.assertRaises(TimeoutError):
            self.github().curseforge(self.directory, self.report)
        self.fake.fail = None
        with self.assertRaisesRegex(ValueError, "dashboard"):
            self.github().curseforge(self.directory, self.report)
        self.assertEqual(self.fake.files, [])

    def test_rejected_upload_can_retry(self):
        self.github().publish(self.directory, self.report)
        self.fake.fail = services.Rejected()
        with self.assertRaises(services.Rejected):
            self.github().curseforge(self.directory, self.report)
        self.fake.fail = None
        self.github().curseforge(self.directory, self.report)
        self.assertEqual(len(self.fake.files), len(self.jars))
