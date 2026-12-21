import unittest
from image_change_gate import should_build


class ImageGateTests(unittest.TestCase):
    def test_verified_ci_only_push_skips(self):
        self.assertFalse(
            should_build(
                "push", [".github/workflows/ci.yml", "scripts/ci/benchmark_gradle.py"]
            )
        )

    def test_application_and_dependency_changes_build(self):
        for path in [
            "src/main/java/App.java",
            "build.gradle",
            "settings.gradle",
            "Dockerfile",
            "scripts/docker-entrypoint.sh",
            "gradle/wrapper/gradle-wrapper.properties",
            ".dockerignore",
        ]:
            self.assertTrue(should_build("push", [path]), path)

    def test_unknown_path_builds(self):
        self.assertTrue(should_build("push", ["new-runtime-config.yaml"]))

    def test_mixed_change_builds(self):
        self.assertTrue(
            should_build("push", [".github/workflows/ci.yml", "src/main/java/App.java"])
        )

    def test_deleted_or_renamed_source_builds(self):
        self.assertTrue(
            should_build("push", ["src/main/java/Old.java", "scripts/ci/Old.java"])
        )

    def test_pr_always_builds_even_ci_only(self):
        self.assertTrue(
            should_build("pull_request", [".github/workflows/ecr-publish.yml"])
        )

    def test_manual_build_preserved(self):
        self.assertTrue(should_build("workflow_dispatch", []))

    def test_unknown_or_unresolvable_diff_builds(self):
        self.assertTrue(should_build("push", []))
        self.assertTrue(should_build("unexpected", [".github/workflows/ci.yml"]))


if __name__ == "__main__":
    unittest.main()
