"""Exercise the updater with real Git clones and an allowlisted fake Docker CLI."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time
import unittest
from concurrent.futures import ThreadPoolExecutor


ROOT = Path(__file__).resolve().parents[2]
UPDATER = Path("deploy/docker/update.sh")
if os.name == "nt":
    BASH = next((str(p) for p in (Path("C:/msys64/usr/bin/bash.exe"),
                                  Path("C:/Program Files/Git/bin/bash.exe")) if p.exists()), None)
else:
    BASH = shutil.which("bash")
GIT = shutil.which("git")
ID = "a" * 64
TARGET = "/opt/crawler/backend/data"
ENV_BYTES = b"MYSQL_PASSWORD=fixture-db\nMYSQL_ROOT_PASSWORD=fixture-root\nRABBITMQ_PASSWORD=fixture-mq\n"
CRAWLER_ENV = {"TZ": "Asia/Shanghai", "CRAWLER_STACK_CONFIG": "1", "MYSQL_DATABASE": "crawler",
               "MYSQL_USER": "crawler", "MYSQL_PASSWORD": "fixture-db", "RABBITMQ_USER": "crawler",
               "RABBITMQ_PASSWORD": "fixture-mq", "RABBITMQ_VHOST": "crawler"}


def shell_path(path):
    path = Path(path).resolve()
    if os.name == "nt":
        return "/" + path.drive[0].lower() + path.as_posix()[2:]
    return str(path)


def native_path(path):
    if os.name == "nt" and len(path) > 3 and path[0] == "/" and path[2] == "/":
        return path[1].upper() + ":" + path[2:]
    return path


def fake_docker(args):
    folder = Path(os.environ["UPDATE_FIXTURE"])
    with (folder / "calls.jsonl").open("a", encoding="utf-8") as log:
        log.write(json.dumps(args) + "\n")
    state = json.loads((folder / "state.json").read_text(encoding="utf-8"))
    project = state["project"]
    volume = project + "_crawler-data"
    workdir = Path(state["workdir"])
    if args[0] == "ps":
        assert "label=com.docker.compose.project=" + project in args
        assert "label=com.docker.compose.service=crawler" in args
        if state.get("count", 1) >= 1:
            print(ID)
        if state.get("count", 1) == 2:
            print("b" * 64)
        return 0
    if args[0] == "inspect":
        assert ID in args
        template = args[args.index("--format") + 1]
        if ".State.Health.Status" in template:
            print(state.get("health", "healthy"))
            return 0
        if template == "{{json .}}":
            mounts = [dict(Type="volume", Name=state.get("mounted", volume), Destination=TARGET, RW=True)]
            env = {**CRAWLER_ENV, **state.get("extra_env", {})}
            ports = {f"{port}/tcp": [dict(HostIp="0.0.0.0", HostPort=str(port))] for port in (8080, 8081)}
            print(json.dumps({"Mounts": mounts, "Config": {"Env": [f"{k}={v}" for k, v in env.items()]},
                              "HostConfig": {"PortBindings": ports}}))
            return 0
        labels = {"working_dir": shell_path(workdir),
                  "config_files": ",".join(shell_path(p) for p in state["files"]),
                  "environment_file": ",".join(shell_path(p) for p in state["envfiles"])}
        for label, value in labels.items():
            if f'com.docker.compose.project.{label}' in template:
                print(value)
                return 0
    if args[0] == "compose":
        for action in ("version", "config", "build", "up", "ps"):
            if action not in args:
                continue
            i = args.index(action)
            flags = args[1:i]
            if action == "version":
                print("v2.35.0")
                return 0
            project_flag = "-p" if "-p" in flags else "--project-name"
            assert flags[flags.index(project_flag) + 1] == project, flags
            for flag, paths in (("-f", state["files"]), ("--env-file", state["envfiles"])):
                supplied = [Path(native_path(flags[j + 1])).resolve() for j, k in enumerate(flags) if k == flag]
                assert supplied == [Path(p) for p in paths], (flag, supplied)
            if action == "config":
                standalone = os.environ.get("UPDATE_TEST_COMPOSE")
                if standalone:
                    # Only the offline config command can reach the real plugin.
                    return subprocess.run([standalone, *map(native_path, args[1:])]).returncode
                print(json.dumps({"name": project, "services": {"crawler": {
                    "build": {"context": state["repo"], "dockerfile": "deploy/docker/Dockerfile"},
                    "volumes": [{"type": "volume", "source": "crawler-data", "target": TARGET}],
                    "environment": {**CRAWLER_ENV, **state.get("configured_env", {})},
                    "ports": [dict(target=p, published=str(p), protocol="tcp", host_ip="0.0.0.0") for p in (8080, 8081)]}},
                    "volumes": {"crawler-data": {"name": volume}}}))
                return 0
            options = args[i + 1:]
            if action in ("up", "build"):
                assert options[-1] == "crawler"
            if action == "build" and state.get("hold"):
                (folder / "building").touch()
                deadline = time.monotonic() + 15
                while not (folder / "release").exists() and time.monotonic() < deadline:
                    time.sleep(.05)
                assert (folder / "release").exists(), "Test build timed out"
            if action == "up":
                assert {"--no-build", "--no-deps", "--wait", "--remove-orphans=false", "-d"}.issubset(options)
            return 41 if state.get("failure") == action else 0
    raise AssertionError(f"Unexpected Docker operation {args!r}")


@unittest.skipUnless(BASH and GIT, "Git and Bash required")
class UpdateTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if subprocess.run([BASH, "-c", 'PATH="/usr/bin:$PATH"; command -v flock'],
                          stdout=subprocess.DEVNULL).returncode:
            raise unittest.SkipTest("util-linux flock required (MSYS2 on Windows)")

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.tmp = Path(temp.name).resolve()
        self.repo = self.tmp / "server checkout"
        self.writer = self.tmp / "release source"
        self.remote = self.tmp / "origin.git"
        self.bin = self.tmp / "fake-tools"
        self.bin.mkdir()
        self.env = {**os.environ, "GIT_CONFIG_NOSYSTEM": "1", "GIT_CONFIG_GLOBAL": os.devnull,
                    "GIT_AUTHOR_NAME": "Fixture", "GIT_COMMITTER_NAME": "Fixture",
                    "GIT_AUTHOR_EMAIL": "fixture@example.invalid", "GIT_COMMITTER_EMAIL": "fixture@example.invalid",
                    "GIT_TERMINAL_PROMPT": "0", "UPDATE_FIXTURE": str(self.tmp), "UPDATE_TEST_BIN": shell_path(self.bin),
                    "UPDATE_TEST_PYTHON": Path(sys.executable).as_posix(), "UPDATE_TEST_MODULE": Path(__file__).resolve().as_posix()}
        for key in list(self.env):
            if key.startswith(("COMPOSE_", "CRAWLER_", "MYSQL_", "RABBITMQ_")) or key == "UPDATE_TEST_COMPOSE":
                del self.env[key]
        self.git(self.tmp, "init", "--bare", "--initial-branch=main", str(self.remote))
        self.git(self.tmp, "clone", str(self.remote), str(self.writer))
        for target in (UPDATER, Path("compose.yaml"), Path("deploy/docker/Dockerfile")):
            (self.writer / target).parent.mkdir(exist_ok=True, parents=True)
            shutil.copyfile(ROOT / target, self.writer / target)
        (self.writer / ".gitignore").write_text(".env\n")
        self.git(self.writer, "add", ".")
        self.git(self.writer, "commit", "-m", "initial")
        self.git(self.writer, "push", "origin", "main")
        self.git(self.tmp, "clone", str(self.remote), str(self.repo))
        self.new_version()
        self.state = {"project": "crawler-platform", "repo": str(self.repo), "workdir": str(self.repo),
                      "files": [str(self.repo / "compose.yaml")], "envfiles": []}
        (self.repo / ".env").write_bytes(ENV_BYTES)
        self.tool("docker", 'export MSYS2_ARG_CONV_EXCL="*"\nexec "$UPDATE_TEST_PYTHON" "$UPDATE_TEST_MODULE" --fake-docker "$@"')
        if os.name == "nt":
            self.tool("python3", 'exec "$UPDATE_TEST_PYTHON" "$@"')

    def tool(self, name, body):
        file = self.bin / name
        file.write_bytes(("#!/bin/sh\n" + body + "\n").encode())
        file.chmod(0o755)

    def git(self, folder, *args):
        return subprocess.check_output([GIT, "-c", "core.autocrlf=false", *args], cwd=folder, env=self.env,
                                       stderr=subprocess.PIPE, text=True).strip()

    def new_version(self):
        (self.writer / "version").write_text("v2\n")
        self.git(self.writer, "add", ".")
        self.git(self.writer, "commit", "-m", "new version")
        self.git(self.writer, "push", "origin", "main")

    def invoke(self, ok=True):
        (self.tmp / "state.json").write_text(json.dumps(self.state))
        log = self.tmp / "calls.jsonl"
        log.write_text("")
        cmd = 'export PATH="$UPDATE_TEST_BIN:/usr/bin:$PATH"; exec bash "$1"'
        result = subprocess.run([BASH, "-c", cmd, "fixture", shell_path(self.repo / UPDATER)],
                                env=self.env, cwd=self.tmp, capture_output=True, timeout=30,
                                encoding="utf-8", errors="replace")
        if ok:
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        else:
            self.assertNotEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertNotIn("Traceback", result.stderr, result.stderr)
        calls = [json.loads(line) for line in log.read_text().splitlines()]
        self.assertNotIn("fixture-db", result.stdout + result.stderr)
        self.assertEqual((self.repo / ".env").read_bytes(), ENV_BYTES)
        return [arg for args in calls for arg in args if args[0] == "compose" and arg in ("build", "up")]

    def test_update_and_repeat(self):
        for _ in range(2):
            self.assertEqual(self.invoke(), ["build", "up"])
            self.assertEqual(self.git(self.repo, "rev-parse", "HEAD"), self.git(self.writer, "rev-parse", "HEAD"))

    def test_failures_and_retry(self):
        self.state["failure"] = "build"
        self.assertEqual(self.invoke(ok=False), ["build"])
        self.state["failure"] = "up"
        self.assertEqual(self.invoke(ok=False), ["build", "up"])
        del self.state["failure"]
        self.state["health"] = "unhealthy"
        self.assertEqual(self.invoke(ok=False), ["build", "up"])
        self.state["health"] = "healthy"
        self.assertEqual(self.invoke(), ["build", "up"])

    def test_only_update_existing_project_with_same_volume(self):
        for changes in ({"count": 0}, {"count": 2}, {"mounted": "unrelated-data"},
                        {"configured_env": {"MYSQL_PASSWORD": "different"}}):
            with self.subTest(changes=changes):
                self.state.update(changes)
                self.assertEqual(self.invoke(ok=False), [])
                for key in changes:
                    del self.state[key]

    def panel(self):
        panel = self.tmp / "bt panel"
        panel.mkdir()
        compose = panel / "compose with spaces.yml"
        template = (self.repo / "compose.yaml").read_text(encoding="utf-8")
        compose.write_text(template.replace("context: .", "context: " + self.repo.as_posix()), encoding="utf-8")
        override = panel / "extra.yml"
        override.write_text("services:\n  crawler:\n    environment:\n      LAYOUT: fixture\n")
        private = panel / "credentials.env"
        private.write_bytes(ENV_BYTES)
        self.state.update(project="panel-custom", workdir=str(panel), files=[str(compose), str(override)],
                          envfiles=[str(private)], extra_env={"LAYOUT": "fixture"}, configured_env={"LAYOUT": "fixture"})
        self.env["COMPOSE_PROJECT_NAME"] = "panel-custom"
        return private

    def test_panel_project_and_files_with_spaces(self):
        private = self.panel()
        self.assertEqual(self.invoke(), ["build", "up"])
        self.assertEqual(private.read_bytes(), ENV_BYTES)

    @unittest.skipUnless(os.environ.get("UPDATE_TEST_COMPOSE"), "set UPDATE_TEST_COMPOSE to an official standalone Compose CLI for offline config")
    def test_panel_with_real_compose_config(self):
        self.panel()
        self.env["UPDATE_TEST_COMPOSE"] = os.environ["UPDATE_TEST_COMPOSE"]
        self.assertEqual(self.invoke(), ["build", "up"])

    def test_wrong_branch(self):
        self.git(self.repo, "switch", "-c", "not-main")
        self.assertEqual(self.invoke(ok=False), [])
        self.assertFalse((self.repo / "version").exists())

    def test_remote_update_cannot_overwrite_an_ignored_local_environment(self):
        (self.writer / ".env").write_bytes(b"replacement\n")
        self.git(self.writer, "add", "-f", ".env")
        self.git(self.writer, "commit", "-m", "upstream accidentally tracks environment")
        self.git(self.writer, "push", "origin", "main")
        # invoke also checks .env is byte-identical after the failed merge.
        self.assertEqual(self.invoke(ok=False), [])

    def test_changes_to_updater_itself_apply_in_same_run(self):
        file = self.writer / UPDATER
        header, body = file.read_bytes().split(b"\n", 1)
        file.write_bytes(header + b'\nprintf "new version" > "$UPDATE_FIXTURE/loaded"\n' + body)
        self.git(self.writer, "add", str(UPDATER))
        self.git(self.writer, "commit", "-m", "new updater")
        self.git(self.writer, "push", "origin", "main")
        self.assertEqual(self.invoke(), ["build", "up"])
        self.assertEqual((self.tmp / "loaded").read_text(), "new version")

    def test_divergent_git_commits_leave_checkout_and_container_intact(self):
        (self.repo / "local").write_text("keep me")
        self.git(self.repo, "add", "local")
        self.git(self.repo, "commit", "-m", "local only")
        old_head = self.git(self.repo, "rev-parse", "HEAD")
        self.assertEqual(self.invoke(ok=False), [])
        self.assertEqual(self.git(self.repo, "rev-parse", "HEAD"), old_head)
        self.assertEqual((self.repo / "local").read_text(), "keep me")

    def test_concurrent_update_cannot_replace_a_build_in_progress(self):
        self.state["hold"] = True
        with ThreadPoolExecutor(max_workers=1) as pool:
            first = pool.submit(self.invoke)
            try:
                deadline = time.monotonic() + 12
                while not (self.tmp / "building").exists() and time.monotonic() < deadline:
                    if first.done():
                        first.result()
                    time.sleep(.05)
                self.assertTrue((self.tmp / "building").exists())
                self.assertEqual(self.invoke(ok=False), [])
            finally:
                (self.tmp / "release").touch()
            # Both invocations shared a trace. The second reset it after build.
            self.assertEqual(first.result(), ["up"])


if __name__ == "__main__":
    if sys.argv[1:2] == ["--fake-docker"]:
        sys.exit(fake_docker(sys.argv[2:]))
    unittest.main()
