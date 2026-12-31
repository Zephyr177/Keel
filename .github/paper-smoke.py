#!/usr/bin/env python3
"""Start real Paper and Folia servers with the Keel plugin and verify vanilla, Keel TCP and QUIC clients.

Usage: python3 -B .github/paper-smoke.py --keel-jar path/to/keel-...-paper.jar --test-classes dir
"""

import argparse
import json
from pathlib import Path
import shutil
import socket
import subprocess
import sys
import time
import urllib.request
import zipfile

REPO_ROOT = Path(__file__).resolve().parent.parent


def fetch(url, destination=None):
    req = urllib.request.Request(url, headers={"User-Agent": "keel-ci-smoke"})
    if destination is None:
        with urllib.request.urlopen(req, timeout=60) as response:
            return response.read()
    with urllib.request.urlopen(req, timeout=300) as response, open(destination, "wb") as out:
        shutil.copyfileobj(response, out)
    return destination


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def latest_server(project, version):
    if version is None:
        project_info = json.loads(fetch(f"https://fill.papermc.io/v3/projects/{project}"))
        for group in reversed(list(project_info["versions"].values())):
            stable = [v for v in group if "pre" not in v and "rc" not in v]
            if stable:
                version = stable[-1]
                break
    info = json.loads(fetch(f"https://fill.papermc.io/v3/projects/{project}/versions/{version}/builds/latest"))
    return version, info["downloads"]["server:default"]["url"]


def wait_for_log(log_path, needle, proc, timeout=240):
    deadline = time.time() + timeout
    while time.time() < deadline:
        if proc.poll() is not None:
            text = log_path.read_text(errors="replace") if log_path.exists() else ""
            raise RuntimeError(f"Server exited early ({proc.returncode}):\n{text[-8000:]}")
        if log_path.exists():
            text = log_path.read_text(errors="replace")
            if needle in text:
                return text
            for marker in ("OutOfMemoryError", "ServerHangWatchdog detected"):
                if marker in text:
                    raise RuntimeError(f"Server failed with {marker}:\n{text[-8000:]}")
        time.sleep(2)
    text = log_path.read_text(errors="replace") if log_path.exists() else ""
    raise RuntimeError(f"Timed out waiting for {needle!r}:\n{text[-8000:]}")


def build_agent(workdir):
    classes = workdir / "agent-classes"
    classes.mkdir(parents=True, exist_ok=True)
    sources = [REPO_ROOT / ".github" / "PaperSmokeAgent.java", REPO_ROOT / ".github" / "PaperSmokeAttach.java"]
    subprocess.run(["javac", "--add-modules", "jdk.attach", "-encoding", "UTF-8", "-d", str(classes),
                    *[str(p) for p in sources]], check=True)
    agent_jar = workdir / "keel-paper-smoke-agent.jar"
    with zipfile.ZipFile(agent_jar, "w", zipfile.ZIP_DEFLATED) as jar:
        jar.writestr("META-INF/MANIFEST.MF",
                     "Manifest-Version: 1.0\r\nAgent-Class: PaperSmokeAgent\r\n\r\n")
        jar.write(classes / "PaperSmokeAgent.class", "PaperSmokeAgent.class")
    return classes, agent_jar


def run_case(project, version, plugin_jar, test_classes, workdir, modes):
    mc_version, download_url = latest_server(project, version)
    label = f"{project}-{mc_version}"
    run_dir = workdir / label
    if run_dir.exists():
        shutil.rmtree(run_dir)
    run_dir.mkdir(parents=True)

    bootstrap_jar = run_dir / "server-bootstrap.jar"
    fetch(download_url, bootstrap_jar)
    subprocess.run(["java", "-Dpaperclip.patchonly=true", "-jar", str(bootstrap_jar), "--nogui"],
                   cwd=run_dir, check=True, timeout=300, stdout=subprocess.DEVNULL, stderr=subprocess.STDOUT)
    patched = list((run_dir / "versions").rglob("*.jar"))
    if not patched:
        raise RuntimeError(f"No patched server jar for {label}")

    plugins = run_dir / "plugins"
    plugins.mkdir()
    shutil.copy2(plugin_jar, plugins / "keel.jar")
    (run_dir / "eula.txt").write_text("eula=true\n")
    port = free_port()
    (run_dir / "server.properties").write_text(
        f"online-mode=false\nwhite-list=false\nserver-port={port}\nserver-ip=127.0.0.1\n"
        "view-distance=4\nsimulation-distance=4\nspawn-protection=0\nmax-players=8\n"
        "generate-structures=false\nmotd=Keel CI smoke\n"
    )

    log_path = run_dir / "logs" / "latest.log"
    console_log = open(run_dir / "console.log", "w")
    proc = subprocess.Popen(["java", "-XX:+EnableDynamicAgentLoading", "-Xms1G", "-Xmx2G",
                             "-jar", str(bootstrap_jar), "--nogui"],
                            cwd=run_dir, stdout=console_log, stderr=subprocess.STDOUT)
    try:
        boot_log = wait_for_log(log_path, "Keel Paper plugin enabled", proc)
        wait_for_log(log_path, "Done (", proc, timeout=180)
        print(f"[{label}] started with {plugin_jar.name}", flush=True)
        if "NoClassDefFoundError" in boot_log or "Could not start:" in boot_log:
            raise RuntimeError(f"Plugin startup error in {label}")

        results = {}
        for mode in modes:
            out_file = run_dir / f"smoke-{mode}.txt"
            test_dir_posix = Path(test_classes).resolve().as_posix()
            agent_args = "|".join([
                str(out_file.resolve()).replace("\\", "/"), test_dir_posix,
                "127.0.0.1", str(port), mode, f"K{mode}{int(time.time()) % 10000}", "25", "4", mc_version,
            ])
            subprocess.run(["java", "--add-modules", "jdk.attach", "-cp", str(workdir / "agent-classes"),
                            "PaperSmokeAttach", str(proc.pid), str(workdir / "keel-paper-smoke-agent.jar"), agent_args],
                           check=True, timeout=60, stdout=subprocess.DEVNULL)
            deadline = time.time() + 60
            text = ""
            while time.time() < deadline:
                if out_file.exists():
                    text = out_file.read_text(errors="replace")
                    if "RESULT:" in text:
                        break
                time.sleep(1)
            if "RESULT: PASS" not in text:
                raise RuntimeError(f"{label} mode={mode} failed:\n{text}\n--- server log ---\n"
                                   + log_path.read_text(errors="replace")[-6000:])
            summary = next((line for line in text.splitlines() if line.startswith("SMOKE_OK")), text)
            print(f"[{label}] {mode}: {summary}", flush=True)
            results[mode] = summary
        return label, results
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=45)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait(timeout=10)
        console_log.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--target", action="append", default=[], help="project[:version], repeatable")
    parser.add_argument("--plugin-jar", type=Path, help="Plugin JAR to install (default: look up per target in build/libs)")
    parser.add_argument("--version", type=Path, default="1.21.1-paper",
                        help="Gradle target whose test classes hold PaperSmokeClient")
    parser.add_argument("--test-classes", type=Path, help="Override PaperSmokeClient classes directory")
    parser.add_argument("--workdir", type=Path, default=Path("build/paper-smoke"))
    parser.add_argument("--modes", default="vanilla,tcp,quic")
    args = parser.parse_args()

    workdir = args.workdir.resolve()
    workdir.mkdir(parents=True, exist_ok=True)
    test_classes = args.test_classes
    if test_classes is None:
        name = args.version
        candidate = REPO_ROOT / "platform" / "paper" / "versions" / name / "build" / "classes" / "java" / "test"
        test_classes = candidate
    if not (Path(test_classes) / "dev" / "keel" / "paper" / "PaperSmokeClient.class").exists():
        raise SystemExit(f"PaperSmokeClient.class not found in {test_classes}")

    build_agent(workdir)
    targets = args.target or ["paper:1.21.1", "paper:26.4.1", "folia:1.21.11"]
    modes = args.modes.split(",")
    for spec in targets:
        project, _, version = spec.partition(":")
        version = version or None
        plugin_jar = args.plugin_jar
        if plugin_jar is None:
            resolved_version = version
            if resolved_version is None:
                resolved_version, _ = latest_server(project, None)
            target_name = f"{resolved_version}-paper"
            libs = REPO_ROOT / "platform" / "paper" / "versions" / target_name / "build" / "libs"
            matches = list(libs.glob(f"*{target_name}.jar")) if libs.exists() else []
            if not matches:
                raise SystemExit(f"Plugin JAR not found for {target_name}; pass --plugin-jar")
            plugin_jar = matches[0]
        run_case(project, version, plugin_jar, test_classes, workdir, modes)
    print("All Paper/Folia smoke checks passed.")


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        print(f"SMOKE FAILED: {error}", file=sys.stderr)
        raise SystemExit(1)
