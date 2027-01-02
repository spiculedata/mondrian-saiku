"""Rules for the workflows of this repository, which publish the library.

Run: python3 -m unittest discover -s .github/scripts -p 'test_*.py' -v
"""
import json
import os
import re
import subprocess
import tempfile
import unittest
from pathlib import Path

import yaml

GITHUB = Path(__file__).resolve().parent.parent
WORKFLOWS = sorted((GITHUB / "workflows").glob("*.y*ml"))


def load(path):
    return yaml.safe_load(path.read_text(encoding="utf-8"))


def steps(workflow):
    for name, job in workflow["jobs"].items():
        for step in job.get("steps", []):
            yield name, job, step


def can_write_packages(permissions):
    return permissions == "write-all" or (
        isinstance(permissions, dict) and permissions.get("packages") == "write")


class AllWorkflowsTest(unittest.TestCase):
    def test_there_are_workflows(self):
        self.assertGreater(len(WORKFLOWS), 5)

    def test_actions_are_pinned(self):
        for path in WORKFLOWS:
            for name, _, step in steps(load(path)):
                if "uses" in step:
                    with self.subTest(path.name, job=name, uses=step["uses"]):
                        self.assertRegex(step["uses"], r"@[0-9a-f]{40}$")

    def test_default_permissions_are_read_only(self):
        for path in WORKFLOWS:
            with self.subTest(path.name):
                self.assertEqual(load(path).get("permissions"), {"contents": "read"})

    def test_checkout_does_not_keep_the_token(self):
        for path in WORKFLOWS:
            for name, _, step in steps(load(path)):
                if step.get("uses", "").startswith("actions/checkout@"):
                    with self.subTest(path.name, job=name):
                        self.assertIs(step.get("with", {}).get("persist-credentials"), False)

    def test_scripts_contain_no_input(self):
        for path in WORKFLOWS:
            for name, _, step in steps(load(path)):
                with self.subTest(path.name, job=name):
                    self.assertNotRegex(step.get("run", ""), r"\$\{\{")

    def test_jobs_that_write_packages(self):
        found = []
        for path in WORKFLOWS:
            for name, job in load(path)["jobs"].items():
                if not can_write_packages(job.get("permissions")):
                    continue
                found.append(path.name)
                with self.subTest(path.name, job=name):
                    self.assertEqual(job.get("environment"), "release")
                    for step in job["steps"]:
                        self.assertNotIn("cache", step.get("with", {}))
                        for goal in re.findall(r"\bmvn\b(.*)", step.get("run", "")):
                            self.assertRegex(goal, r"maven-deploy-plugin:[\d.]+:deploy-file")
        self.assertEqual(found, ["publish-deps.yml", "publish.yml"])


class PublishTest(unittest.TestCase):
    def setUp(self):
        self.jobs = load(GITHUB / "workflows" / "publish.yml")["jobs"]

    def test_publish_job_has_no_repository(self):
        publish = self.jobs["publish"]
        self.assertEqual(set(publish["needs"]), {"check", "build"})
        self.assertEqual(publish["permissions"], {"packages": "write"})
        uses = [s["uses"].split("@")[0] for s in publish["steps"] if "uses" in s]
        self.assertEqual(uses, ["actions/download-artifact", "actions/setup-java"])
        self.assertEqual(self.jobs["build"]["needs"], "check")
        self.assertNotIn("cache", str(self.jobs["build"]["steps"]))

    def check(self, event, ref, commit="main", version=""):
        """Runs the script of the job `check` in a small repository."""
        script = next(s["run"] for s in self.jobs["check"]["steps"] if s.get("id") == "check")
        with tempfile.TemporaryDirectory() as tmp:
            env = dict(
                os.environ, HOME=tmp, GIT_CONFIG_NOSYSTEM="1",
                GIT_AUTHOR_NAME="t", GIT_AUTHOR_EMAIL="t@example.com",
                GIT_COMMITTER_NAME="t", GIT_COMMITTER_EMAIL="t@example.com")

            def git(*args, cwd="origin"):
                return subprocess.run(
                    ["git", *args], cwd=Path(tmp, cwd), env=env, check=True,
                    capture_output=True, text=True).stdout.strip()

            origin = Path(tmp, "origin")
            origin.mkdir()
            git("init", "-q", "-b", "main")
            (origin / "pom.xml").write_text(
                '<project xmlns="http://maven.apache.org/POM/4.0.0">'
                "<version>1.2.3</version></project>")
            git("add", ".")
            git("commit", "-qm", "1")
            git("checkout", "-qb", "other")
            git("commit", "-qm", "2", "--allow-empty")
            shas = {"main": git("rev-parse", "main"), "other": git("rev-parse", "other")}
            git("checkout", "-q", "main")
            git("commit", "-qm", "3", "--allow-empty")
            git("clone", "-q", "origin", "work", cwd=".")
            git("checkout", "-q", shas[commit], cwd="work")
            output = Path(tmp, "output")
            output.touch()
            result = subprocess.run(
                ["bash", "-c", script], cwd=Path(tmp, "work"), capture_output=True, text=True,
                env=dict(env, GITHUB_SHA=shas[commit], GITHUB_EVENT_NAME=event,
                         GITHUB_REF_NAME=ref, GITHUB_OUTPUT=str(output), VERSION=version))
            return result.returncode, output.read_text().strip(), result.stdout + result.stderr

    def test_release_from_main(self):
        code, output, log = self.check("push", "v1.2.3")
        self.assertEqual((code, output), (0, "version=1.2.3"), log)

    def test_tag_elsewhere_is_refused(self):
        code, output, log = self.check("push", "v1.2.3", commit="other")
        self.assertEqual((code, output), (1, ""))
        self.assertIn("is not on main", log)

    def test_other_version_is_refused(self):
        code, output, log = self.check("push", "v1.2.4")
        self.assertEqual((code, output), (1, ""))
        self.assertIn("does not match version 1.2.3", log)

    def test_manual_run(self):
        code, output, log = self.check("workflow_dispatch", "main", version="2.0-SNAPSHOT")
        self.assertEqual((code, output), (0, "version=2.0-SNAPSHOT"), log)
        for version in ("", "1.2.3", "$(id)-SNAPSHOT", "1 -Dx-SNAPSHOT", "1\nversion=9-SNAPSHOT",
                        "-Dx-SNAPSHOT"):
            with self.subTest(version):
                self.assertEqual(
                    self.check("workflow_dispatch", "main", version=version)[:2], (1, ""))
        self.assertEqual(
            self.check("workflow_dispatch", "other", "other", "2.0-SNAPSHOT")[:2], (1, ""))


class RenovateTest(unittest.TestCase):
    def setUp(self):
        self.config = json.loads((GITHUB / "renovate.json").read_text(encoding="utf-8"))

    def test_new_releases_wait(self):
        days = re.fullmatch(r"(\d+) days", self.config["minimumReleaseAge"])
        self.assertGreaterEqual(int(days[1]), 7)
        self.assertEqual(self.config["internalChecksFilter"], "strict")
        for rule in self.config["packageRules"]:
            self.assertNotIn("minimumReleaseAge", rule)

    def automerge(self, manager, dep_type, package, update):
        """The last rule that matches decides."""
        result = self.config.get("automerge", False)
        for rule in self.config["packageRules"]:
            if (manager in rule.get("matchManagers", [manager])
                    and dep_type in rule.get("matchDepTypes", [dep_type])
                    and update in rule.get("matchUpdateTypes", [update])
                    and any(re.search(p, package)
                            for p in rule.get("matchPackagePatterns", [""]))):
                result = rule.get("automerge", result)
        return result

    def test_no_automerge_for_code_that_runs_in_the_build(self):
        for update in ("major", "minor", "patch", "pin", "digest"):
            for dependency in (
                    ("github-actions", "action", "actions/checkout"),
                    ("maven", "build", "org.apache.maven.plugins:maven-jar-plugin"),
                    ("maven", "build", "org.jacoco:jacoco-maven-plugin"),
                    ("maven", "test", "org.codehaus.mojo:exec-maven-plugin")):
                with self.subTest(dependency=dependency, update=update):
                    self.assertFalse(self.automerge(*dependency, update))
        self.assertTrue(self.automerge("maven", "compile", "a:b", "patch"))


class CodeOwnersTest(unittest.TestCase):
    def test_owner_is_not_of_another_organisation(self):
        text = (GITHUB / "CODEOWNERS").read_text(encoding="utf-8")
        self.assertNotIn("@pentaho/", text)
        self.assertRegex(text, r"(?m)^\* @\S+")


if __name__ == "__main__":
    unittest.main()
