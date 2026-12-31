"""Resolve a release manifest and explain likely impact without changing the selection."""

import argparse
from collections import defaultdict
import json
import os
from pathlib import Path
import re
import subprocess

from plan import TAG, configured_selection, require, select

OUTPUT = Path("build/release")
REGISTRY = "build-logic/src/main/kotlin/keel/Targets.kt"
BATCH_CLASSES = {"BatchFeedback", "ChunkMotion", "ChunkPacer", "FlightDeferral", "TcpChunkPacer", "TerrainBudget"}


def git(*args):
    return subprocess.check_output(["git", *args], text=True)


def changed_games(before, after):
    # Only narrow edits confined to literal Game rows. Changes to shared
    # constants or selection logic require review of every target.
    row = re.compile(r'^    Game\("([\d.]+)",.*?(?:\n        .*)*\),\n', re.M)
    if row.sub("", before) != row.sub("", after):
        return None
    old, new = ({m[1]: m[0] for m in row.finditer(source)} for source in (before, after))
    return {game for game in old.keys() | new.keys() if old.get(game) != new.get(game)}


def impact(path, catalog, games=None):
    def matching(**fields):
        return {name for name, info in catalog.items() if all(info[k] == v for k, v in fields.items())}

    if path == REGISTRY:
        if games is None:
            return "Shared target registry logic", set(catalog)
        return "Minecraft registry rows", {name for name in catalog if name.split("-")[0] in games}
    if path.startswith("platform/modern/src/main/resources/assets/keel/lang/") or path == "docs/keel.svg":
        return "Shared assets", set(catalog)
    if (path.startswith(("docs/", ".github/", "native/crates/keel-tools/")) or path.endswith(".md")
            or path == "release.toml" or re.search(r"/(?:src/(?:test|legacyTest)|tests|launchwrapper/test)/", path)):
        return "Documentation, automation, tools or tests", set()
    if (path.startswith("java/core/src/main/java/dev/keel/core/chunk/") and Path(path).stem in BATCH_CLASSES
            or path.endswith(("/PlayerChunkSenderMixin.java", "/ChunkMapMixin.java"))):
        return "Chunk batch scheduling", matching(chunkBatches=True)
    if path.startswith("platform/") and path.count("/") >= 2:
        _, controller, relative = path.split("/", 2)
        if relative.startswith("versions/"):
            name = relative.split("/")[1]
            return "Version project files", {name} & set(catalog)
        if relative in {info["script"] for info in catalog.values()}:
            return relative, matching(controller=controller, script=relative)
        if relative.startswith("src/"):
            source = relative.split("/")[1]
            if relative == "src/forge/resources/pack.mcmeta":
                return "Forge and NeoForge pack metadata", matching(controller=controller) - matching(source="fabric")
            if source in ("fabric", "forge", "neoforge", "paper"):
                return f"{controller} {source} sources", matching(controller=controller, source=source)
            if "/launchwrapper/" in relative:
                return "LaunchWrapper", matching(launchWrapper=True)
            if relative.endswith("/TrackingOrderMixin.java"):
                return "Modern tracking without batch acknowledgements", matching(controller=controller, chunkBatches=False)
        if controller in ("modern", "legacy", "paper"):
            return f"Shared {controller} platform", matching(controller=controller)
    return "Shared runtime, build logic or unclassified changes", set(catalog)


def recommend(catalog, base):
    if not base:
        result = subprocess.run(["git", "describe", "--tags", "--abbrev=0", "--match", "v[0-9]*", "HEAD^"],
                                capture_output=True, text=True)
        base = result.stdout.strip()
        if not TAG.fullmatch(base):
            return set(catalog), ["No prior release tag found. Review the full matrix."]
    commit = git("rev-parse", "--verify", "--end-of-options", base + "^{commit}").strip()
    paths = git("diff", "--no-renames", "--name-only", "-z", commit, "HEAD", "--").split("\0")
    games = None
    if REGISTRY in paths:
        games = changed_games(git("show", f"{commit}:{REGISTRY}"), git("show", f"HEAD:{REGISTRY}"))
    groups = defaultdict(set)
    for path in filter(None, paths):
        reason, affected = impact(path, catalog, games)
        groups[reason].update(affected)
    reasons = [f"Compared {commit[:12]} to HEAD."]
    for reason, affected in groups.items():
        choices = selectors(affected, catalog)
        label = ", ".join(choices) if len(choices) <= 4 else f"{len(affected)} targets"
        reasons.append(f"- {reason} — {label or 'no current targets'}")
    return set().union(*groups.values()), reasons


def selectors(names, catalog):
    if names == set(catalog):
        return ["all"]
    result = []
    names = set(names)
    for loader in sorted({name.split("-")[1] for name in names}):
        group = {name for name in catalog if name.endswith("-" + loader)}
        if len(group) > 1 and group <= names:
            result.append("*-" + loader)
            names -= group
    for game in sorted({name.split("-")[0] for name in names}):
        group = {name for name in catalog if name.startswith(game + "-")}
        result.extend([game + "-*"] if len(group) > 1 and group <= names else sorted(group & names))
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--version", help="Exact mod version for release.toml")
    parser.add_argument("--only", default="", help="Override for offline builds and simulations")
    parser.add_argument("--base", help="Compare this commit with HEAD instead of the previous tag")
    parser.add_argument("--recommend", action="store_true", help="Only show advice, without creating a manifest")
    args = parser.parse_args()
    catalog = json.loads((OUTPUT / "catalog.json").read_text())
    names = (OUTPUT / "targets.txt").read_text()
    require(list(catalog) == select(names, "all"), "Regenerate :releaseTargets before planning")
    lines = ["## Keel release scope"]
    chosen = None
    if not args.recommend:
        manifest = OUTPUT / "selected.txt"
        manifest.unlink(missing_ok=True)
        selection = args.only or (configured_selection(args.version) if args.version else "all")
        chosen = select(names, selection)
        manifest.write_text("".join(name + "\n" for name in chosen))
        lines.extend([f"Selected {len(chosen)} of {len(catalog)} targets.", "", ", ".join(chosen),
                      "", "Skipped: " + (", ".join(sorted(set(catalog) - set(chosen))) or "none"), ""])
    try:
        suggested, reasons = recommend(catalog, args.base)
    except subprocess.CalledProcessError:
        suggested, reasons = set(catalog), ["Git baseline unavailable. Review the full matrix."]
    lines.extend([f"### Recommendation only ({len(suggested)} targets)", *reasons, ""])
    if suggested:
        lines.append("`targets = " + json.dumps(selectors(suggested, catalog)) + "`")
    else:
        lines.append("No mod release suggested.")
    if chosen and suggested.difference(chosen):
        lines.append("\nReview suggested targets outside this build: " + ", ".join(sorted(suggested.difference(chosen))))
    print("\n".join(lines))
    if os.getenv("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as out:
            print("\n".join(lines), file=out)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError) as error:
        raise SystemExit(str(error))
