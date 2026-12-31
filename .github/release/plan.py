"""Offline release planning. Never reads credentials or contacts a service."""

import hashlib
import json
import re
import tomllib
import zipfile
from dataclasses import dataclass
from pathlib import Path

NUMBER = r"(?:0|[1-9][0-9]*)"
TAG = re.compile(rf"v({NUMBER}\.{NUMBER}\.{NUMBER})(?:-(alpha|beta|rc)\.({NUMBER}))?")
LOADERS = {"fabric": "Fabric", "forge": "Forge", "neoforge": "NeoForge", "paper": "Paper"}
CURSEFORGE_ENVIRONMENTS = ("Client", "Server")
NATIVES = set("""
macos-aarch64 macos-x86_64 windows-x86_64 windows-aarch64 linux-x86_64 linux-aarch64
linux-x86_64-musl linux-aarch64-musl linux-riscv64 linux-loongarch64 android-aarch64 freebsd-x86_64
""".split())


def require(condition, message):
    if not condition:
        raise ValueError(message)


@dataclass(frozen=True)
class Release:
    tag: str
    channel: str
    notes: str

    @property
    def version(self):
        return self.tag[1:]

    @classmethod
    def read(cls, tag, changelog, repository):
        match = TAG.fullmatch(tag)
        require(match, "Expected vX.Y.Z or vX.Y.Z-{alpha,beta,rc}.N")
        channel = {None: "release", "alpha": "alpha", "beta": "beta", "rc": "beta"}[match[2]]
        sections = re.split(r"^## +", changelog, flags=re.M)[1:]
        for version in dict.fromkeys([tag[1:], match[1], "Unreleased"]):
            for section in sections:
                heading, _, body = section.partition("\n")
                if re.fullmatch(rf"\[?v?{re.escape(version)}\]?(?:\s+.*)?", heading):
                    require(body.strip(), f"Empty changelog for {version}")
                    base = f"https://github.com/{repository}/blob/{tag}/"
                    notes = re.sub(r"\]\((?![a-z]+:|#|/)", "](" + base, body.strip())
                    return cls(tag, channel, notes)
        raise ValueError(f"No CHANGELOG.md section for {tag} or {match[1]}")


@dataclass(frozen=True)
class Jar:
    target: str
    filename: str
    sha256: str = ""
    sha512: str = ""

    def metadata(self, release, project_id):
        game, loader = self.target.rsplit("-", 1)
        name = f"Keel {release.version} | {game} {LOADERS[loader]}"
        paper = loader == "paper"
        return {
            "github": {"name": self.filename, "sha256": self.sha256},
            "modrinth": {
                "project_id": project_id, "name": name,
                "version_number": f"{release.version}+{self.target}",
                "version_type": release.channel, "changelog": release.notes,
                "game_versions": [game], "loaders": ["paper", "folia"] if paper else [loader],
                "dependencies": [],
                "environment": "server_only" if paper else "client_or_server_prefers_both",
                "featured": False, "file_parts": ["file"], "primary_file": "file",
            },
            "curseforge": {
                "displayName": name, "releaseType": release.channel,
                "gameVersionNames": ([game, LOADERS[loader], "Server"] if paper
                                     else [game, LOADERS[loader], *CURSEFORGE_ENVIRONMENTS]),
                "changelog": release.notes, "changelogType": "markdown",
            },
        }


def verify_jar(path, target, version):
    game, loader = target.rsplit("-", 1)
    with zipfile.ZipFile(path) as jar:
        require(jar.testzip() is None, "Corrupt JAR")
        require(len(set(jar.namelist())) == len(jar.namelist()), "Duplicate JAR entries")
        manifest = jar.read("META-INF/MANIFEST.MF").decode().splitlines()
        require(f"Stonecutter-Node-Project: {target}" in manifest, "Wrong Stonecutter target")
        if loader == "paper":
            plugin = jar.read("plugin.yml").decode()
            lines = {line.strip() for line in plugin.splitlines() if line.strip()}
            require("name: Keel" in lines, "Incorrect plugin name")
            require(f"version: '{version}+{target}'" in lines or f"version: {version}+{target}" in lines,
                    "Incorrect plugin version")
            require("folia-supported: true" in lines, "Plugin must declare Folia support")
            require("dev/keel/paper/KeelPaperPlugin.class" in jar.namelist(), "Missing plugin main class")
            correct = True
        elif loader == "fabric":
            mod = json.loads(jar.read("fabric.mod.json"))
            correct = mod["id"] == "keel" and mod["version"] == f"{version}+{target}"
        elif "mcmod.info" in jar.namelist():
            mod = json.loads(jar.read("mcmod.info"))[0]
            correct = mod["modid"] == "keel" and mod["version"] == version and mod["mcversion"] == game
        else:
            name = "META-INF/neoforge.mods.toml"
            if name not in jar.namelist():
                name = "META-INF/mods.toml"
            mod = tomllib.loads(jar.read(name).decode())["mods"][0]
            correct = mod["modId"] == "keel" and mod["version"] == version
        require(correct, "Incorrect mod ID or version")
        prefix = "natives/keel/"
        index = jar.read(prefix + "index.properties").decode().splitlines()
        require({line.partition("=")[0] for line in index} == NATIVES, "Expected all 12 native targets")
        require(len(index) == len(NATIVES), "Duplicate native targets")
        for entry in index:
            require(re.fullmatch(r"[a-z0-9_-]+=\d+ [1-9]\d* [a-f0-9]{64}", entry), "Invalid native index")
        for cpu in {platform.split("-")[1] for platform in NATIVES}:
            require(jar.getinfo(prefix + cpu + ".xz").file_size > 0, "Empty native archive")
    data = path.read_bytes()
    return Jar(target, path.name, hashlib.sha256(data).hexdigest(), hashlib.sha512(data).hexdigest())


def configured_selection(version, path=Path("release.toml")):
    config = tomllib.loads(path.read_text())
    require(set(config) == {"version", "targets"}, "Expected version and targets in release.toml")
    require(config["version"] == version, f"Set release.toml version to {version} and review targets")
    items = config["targets"]
    require(isinstance(items, list) and items, "Expected a nonempty list of target selectors")
    for item in items:
        require(isinstance(item, str) and re.fullmatch(r"[^,\s]+", item), f"Invalid target selector: {item!r}")
    return ",".join(items)


def select(targets, selection):
    names = targets.split()
    require(names and len(set(names)) == len(names), "Empty or duplicate build targets")
    for name in names:
        require(re.fullmatch(r"\d+(?:\.\d+){1,2}-(fabric|forge|neoforge|paper)", name), f"Invalid target {name}")
    if selection in ("", "all"):
        return names
    selected = set()
    for selector in re.split(r"[,\s]+", selection.strip()):
        matches = set()
        for name in names:
            game, loader = name.split("-")
            if selector in (game, name, game + "-*", "*-" + loader):
                matches.add(name)
        require(matches, f"Unknown release target selector: {selector!r}")
        selected.update(matches)
    return [name for name in names if name in selected]


def plan(release, targets, selection, directory=None):
    jars = []
    for name in select(targets, selection):
        filename = f"keel-{release.version}+{name}.jar"
        if directory is None:
            jars.append(Jar(name, filename))
        else:
            try:
                jars.append(verify_jar(Path(directory) / filename, name, release.version))
            except (OSError, KeyError, ValueError, zipfile.BadZipFile) as error:
                raise ValueError(f"{filename}: {error}") from error
    return jars
