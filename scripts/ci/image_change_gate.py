#!/usr/bin/env python3
"""Only verified CI-only pushes skip images. PRs/manual/unknown changes still build."""
import json
import os
import re
import subprocess

CI_FILES = {
    ".github/workflows/ci.yml",
    ".github/workflows/ci-efficiency-benchmark.yml",
    ".github/workflows/ecr-publish.yml",
    ".github/workflows/ci-image-gate.yml",
    "CI_EFFICIENCY.txt",
}


def should_build(event, paths):
    if event != "push" or not paths:
        return True
    return not all(path in CI_FILES or path.startswith("scripts/ci/") for path in paths)


def main():
    event = os.environ.get("EVENT_NAME", "")
    paths = []
    if event == "push":
        base, head = os.environ.get("BASE_SHA", ""), os.environ.get("HEAD_SHA", "")
        valid = all(
            re.fullmatch(r"[a-f0-9]{40}", value) and value != "0" * 40
            for value in [base, head]
        )
        if valid:
            result = subprocess.run(
                ["git", "diff", "--no-renames", "--name-only", "-z", base, head],
                capture_output=True,
            )
            if result.returncode == 0:
                paths = [
                    path.decode("utf-8", errors="replace")
                    for path in result.stdout.split(b"\0")
                    if path
                ]
    build = should_build(event, paths)
    value = "true" if build else "false"
    if os.environ.get("GITHUB_OUTPUT"):
        with open(os.environ["GITHUB_OUTPUT"], "a") as stream:
            stream.write("should_build=" + value + "\n")
    print(
        json.dumps(
            {
                "shouldBuildImage": build,
                "event": event,
                "changedFileCount": len(paths),
                "reason": "PR/manual/application/unknown change"
                if build
                else "verified CI-only push; application artifact unchanged",
            }
        )
    )


if __name__ == "__main__":
    main()
