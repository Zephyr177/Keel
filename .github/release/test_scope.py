"""Selections, impact advice and the handoff from Gradle to the release jobs."""

from contextlib import chdir, redirect_stdout
from io import StringIO
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from plan import configured_selection, select
import release
import scope


def node(controller, source, batches=False, wrapper=False):
    return dict(controller=controller, source=source, chunkBatches=batches, launchWrapper=wrapper,
                script=f"build.{source}.gradle.kts" if controller == "modern" else "build.gradle.kts")


CATALOG = {
    "1.7.10-forge": node("legacy", "forge", wrapper=True),
    "1.16.5-fabric": node("legacy", "fabric"),
    "1.20.1-neoforge": node("modern", "forge"),
    "1.21.1-fabric": node("modern", "fabric", True),
    "1.21.1-forge": node("modern", "forge", True),
    "1.21.1-neoforge": node("modern", "neoforge", True),
}
NAMES = "\n".join(CATALOG)


class Selection(unittest.TestCase):
    def test_selectors_are_a_stable_union(self):
        self.assertEqual(select(NAMES, "all"), list(CATALOG))
        self.assertEqual(select(NAMES, "1.21.1"), select(NAMES, "1.21.1-*"))
        self.assertEqual(select(NAMES, "1.21.1-*, *-forge,1.21.1-fabric"),
                         ["1.7.10-forge", "1.21.1-fabric", "1.21.1-forge", "1.21.1-neoforge"])
        for bad in ["*", "*-*", "all,*-fabric", "1.21.*", "1.21.1,1.7.10-fabric", "1.21.1,", " "]:
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                select(NAMES, bad)

    def test_stale_invalid_and_empty_release_config_fail_closed(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "release.toml"
            for targets in ['[]', '[""]', '[" "]', '["all", ""]', '"all"', '[123]']:
                path.write_text(f'version = "1.0.0"\ntargets = {targets}')
                with self.assertRaises(ValueError):
                    configured_selection("1.0.0", path)
            path.write_text('version = "1.0.0"\ntargets = ["all"]')
            with self.assertRaisesRegex(ValueError, "review targets"):
                configured_selection("1.0.1", path)

    def test_frozen_manifest_rejects_extra_jar_before_upload(self):
        with tempfile.TemporaryDirectory() as tmp, chdir(tmp), redirect_stdout(StringIO()), \
                patch.dict(os.environ, GITHUB_STEP_SUMMARY="summary"):
            Path("CHANGELOG.md").write_text("## 1.0.0\nChanges")
            Path("targets.txt").write_text("1.7.10-forge")
            Path("stale.jar").touch()
            with patch("sys.argv", ["release", "github", "--tag", "v1.0.0", "--targets", "targets.txt",
                                    "--directory", "."]), patch("plan.verify_jar"), patch("release.live_config") as live:
                self.assertEqual(release.main(), 1)
                live.assert_not_called()
            self.assertIn("Bundle files do not match", Path("summary").read_text())

    def test_manifest_survives_changes_to_local_configuration(self):
        with tempfile.TemporaryDirectory() as tmp, chdir(tmp), redirect_stdout(StringIO()), \
                patch.dict(os.environ, KEEL_TARGETS="all", GITHUB_STEP_SUMMARY="summary"):
            scope.OUTPUT.mkdir(parents=True)
            (scope.OUTPUT / "catalog.json").write_text(json.dumps(CATALOG))
            (scope.OUTPUT / "targets.txt").write_text(NAMES)
            manifest = scope.OUTPUT / "selected.txt"
            Path("CHANGELOG.md").write_text("## 1.0.0\nChanges")
            Path("release.toml").write_text('version = "1.0.0"\ntargets = ["*-fabric"]')
            with patch("sys.argv", ["scope", "--version", "1.0.0"]), \
                    patch("scope.recommend", return_value=(set(CATALOG), [])):
                scope.main()
            expected = ["1.16.5-fabric", "1.21.1-fabric"]
            self.assertEqual(manifest.read_text().splitlines(), expected)
            self.assertIn("outside this build", Path("summary").read_text())
            Path("release.toml").unlink()
            with patch("sys.argv", ["release", "preview", "--tag", "v1.0.0", "--targets", str(manifest)]):
                self.assertEqual(release.main(), 0)
            plan = json.loads((scope.OUTPUT / "plan.json").read_text())
            self.assertEqual([a["github"]["name"] for a in plan["artifacts"]],
                             [f"keel-1.0.0+{target}.jar" for target in expected])


class Advice(unittest.TestCase):
    def test_capabilities_and_shared_sources(self):
        def affected(path):
            return scope.impact(path, CATALOG)[1]

        self.assertEqual(affected("platform/modern/src/forge/java/Keel.java"),
                         {"1.20.1-neoforge", "1.21.1-forge"})
        self.assertEqual(affected("platform/legacy/src/main/java/dev/keel/legacy/launchwrapper/Hook.java"),
                         {"1.7.10-forge"})
        self.assertEqual(affected("platform/modern/build.fabric.gradle.kts"), {"1.21.1-fabric"})
        self.assertEqual(affected("java/core/src/main/java/dev/keel/core/chunk/BatchFeedback.java"),
                         set(select(NAMES, "1.21.1-*")))
        for path in ("native/crates/keel-jni/src/lib.rs", "docs/keel.svg", "unknown",
                     "platform/modern/src/main/resources/assets/keel/lang/en_us.json"):
            self.assertEqual(affected(path), set(CATALOG))
        for path in ("README.md", "docs/guide.md", "native/crates/keel-tools/src/main.rs",
                     "platform/modern/src/test/java/Test.java", ".github/workflows/ci.yml"):
            self.assertFalse(affected(path))

    def test_paper_targets_impact_and_selectors(self):
        catalog = dict(CATALOG)
        catalog["1.21.1-paper"] = node("paper", "paper")
        catalog["1.21.11-paper"] = node("paper", "paper")
        names = "\n".join(catalog)

        self.assertEqual(select(names, "*-paper"), ["1.21.1-paper", "1.21.11-paper"])
        self.assertIn("1.21.1-paper", select(names, "1.21.1-*"))
        self.assertIn("*-paper", scope.selectors({"1.21.1-paper", "1.21.11-paper"}, catalog))

        def affected(path):
            return scope.impact(path, catalog)[1]

        expected_paper = {"1.21.1-paper", "1.21.11-paper"}
        self.assertEqual(affected("platform/paper/src/main/java/dev/keel/paper/PaperNetwork.java"), expected_paper)
        self.assertEqual(affected("platform/paper/build.gradle.kts"), expected_paper)
        self.assertEqual(affected("platform/paper/versions/1.21.1-paper/gradle.properties"), {"1.21.1-paper"})
        self.assertEqual(affected("platform/modern/src/main/java/dev/keel/mc/mixin/ConnectionEncryptionMixin.java"),
                         {"1.20.1-neoforge", "1.21.1-fabric", "1.21.1-forge", "1.21.1-neoforge"})

    def test_git_diff_from_previous_tag(self):
        with tempfile.TemporaryDirectory() as tmp, chdir(tmp):
            def git(*args):
                subprocess.run(["git", "-c", "user.name=Test", "-c", "user.email=test@example.org",
                                "-c", "commit.gpgSign=false", "-c", "tag.gpgSign=false", *args],
                               check=True, capture_output=True)

            git("init")
            registry = Path(scope.REGISTRY)
            registry.parent.mkdir(parents=True)
            registry.write_text('val games = listOf(\n    Game("1.7.10", forge),\n)\n')
            git("add", ".")
            git("commit", "-m", "initial")
            self.assertEqual(scope.recommend(CATALOG, None)[0], set(CATALOG))
            git("tag", "v1.0.0")
            registry.write_text(registry.read_text()[:-2] + '    Game("1.21.1", allLoaders,\n        fml = 52),\n)\n')
            path = Path("platform/legacy/versions/1.16.5-fabric/gradle.properties")
            path.parent.mkdir(parents=True)
            path.touch()
            git("add", ".")
            git("commit", "-m", "new version and one loader fix")
            git("tag", "v1.0.1")
            names, _ = scope.recommend(CATALOG, None)
            self.assertEqual(names, set(select(NAMES, "1.21.1-*,1.16.5-fabric")))
            self.assertEqual(set(select(NAMES, ",".join(scope.selectors(names, CATALOG)))), names)
            registry.write_text("fun shared() = true\n" + registry.read_text())
            git("commit", "-am", "change shared logic")
            names, reasons = scope.recommend(CATALOG, "v1.0.0")
            self.assertEqual(names, set(CATALOG))
            self.assertIn("- Version project files — 1.16.5-fabric", reasons)
