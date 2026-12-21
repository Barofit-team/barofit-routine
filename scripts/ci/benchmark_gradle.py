#!/usr/bin/env python3
"""ABBA comparison: same source, runner, seeded dependency cache and real unit tests."""
import argparse
import hashlib
import json
import os
import pathlib
import platform
import shutil
import statistics
import subprocess
import tarfile
import tempfile
import time
import xml.etree.ElementTree as ET


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source-ref", required=True)
    parser.add_argument("--output", type=pathlib.Path, required=True)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    sha = subprocess.check_output(
        ["git", "rev-parse", args.source_ref], text=True
    ).strip()
    archive = subprocess.check_output(["git", "archive", "--format=tar", sha])
    tokens = [os.environ.get(name, "") for name in ["GITHUB_TOKEN", "GH_TOKEN"]]

    def redact(value):
        for token in tokens:
            if token:
                value = value.replace(token, "[REDACTED]")
        return value

    with tempfile.TemporaryDirectory(prefix="barofit-ci-abba-") as temp:
        root = pathlib.Path(temp)
        tar = root / "source.tar"
        tar.write_bytes(archive)

        def checkout(name):
            target = root / name
            target.mkdir()
            with tarfile.open(tar) as stream:
                stream.extractall(target, filter="data")
            return target

        def command(source, home, tasks, log_name):
            environment = {**os.environ, "GRADLE_USER_HOME": str(home)}
            invocation = [
                "bash",
                "./gradlew",
                *tasks,
                "--no-daemon",
                "--refresh-dependencies",
                "--no-build-cache",
                "--rerun-tasks",
            ]
            start = time.monotonic()
            process = subprocess.run(
                invocation,
                cwd=source,
                env=environment,
                text=True,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                timeout=600,
            )
            duration = time.monotonic() - start
            (args.output / log_name).write_text(redact(process.stdout))
            if process.returncode:
                raise RuntimeError(
                    "Gradle failed: " + log_name + "; see redacted build log"
                )
            return {
                "tasks": tasks,
                "seconds": round(duration, 3),
                "singleUseDaemonLogCount": process.stdout.count(
                    "single-use Daemon process"
                ),
            }

        seed_home = root / "seed-home"
        seed = command(
            checkout("seed-source"),
            seed_home,
            ["spotlessCheck", "testClasses"],
            "seed.log",
        )
        # Delete process locks and daemon state before making identical independent copies.
        for path in list(seed_home.rglob("*.lock")):
            path.unlink(missing_ok=True)
        shutil.rmtree(seed_home / "daemon", ignore_errors=True)
        rows = []
        for index, variant in enumerate(
            ["baseline", "combined", "combined", "baseline"], 1
        ):
            source = checkout("case-source-" + str(index))
            home = root / ("case-home-" + str(index))
            shutil.copytree(seed_home, home)
            commands = (
                [["spotlessCheck"], ["test"]]
                if variant == "baseline"
                else [["spotlessCheck", "test"]]
            )
            timings = [
                command(source, home, tasks, f"case-{index}-{part}.log")
                for part, tasks in enumerate(commands, 1)
            ]
            cases = []
            for file in (source / "build/test-results/test").glob("TEST-*.xml"):
                for testcase in ET.parse(file).getroot().findall("testcase"):
                    cases.append(
                        {
                            "class": testcase.attrib.get("classname"),
                            "name": testcase.attrib.get("name"),
                            "failed": testcase.find("failure") is not None
                            or testcase.find("error") is not None,
                            "skipped": testcase.find("skipped") is not None,
                        }
                    )
            assert cases and not any(
                case["failed"] for case in cases
            ), "No successful real unit tests"
            artifact_fingerprints = {}
            for file in (home / "caches/modules-2/files-2.1/com.barofit").rglob(
                "*.jar"
            ):
                artifact_fingerprints[
                    str(file.relative_to(home / "caches/modules-2/files-2.1"))
                ] = hashlib.sha256(file.read_bytes()).hexdigest()
            assert artifact_fingerprints, "Common package identity must be observed"
            row = {
                "order": index,
                "variant": variant,
                "seconds": round(sum(timing["seconds"] for timing in timings), 3),
                "gradleInvocations": len(commands),
                "commands": timings,
                "testCases": sorted(
                    cases, key=lambda case: (case["class"], case["name"])
                ),
                "testCount": len(cases),
                "executedTests": sum(not case["skipped"] for case in cases),
                "commonArtifacts": artifact_fingerprints,
            }
            rows.append(row)
            (args.output / "cases.json").write_text(json.dumps(rows, indent=2))
            print(
                f"{variant} order={index}: {row['seconds']}s, tests={row['testCount']}, Gradle commands={len(commands)}",
                flush=True,
            )
            shutil.rmtree(source)
            shutil.rmtree(home)
        assert all(
            row["testCases"] == rows[0]["testCases"] for row in rows
        ), "Test coverage changed"
        assert all(
            row["commonArtifacts"] == rows[0]["commonArtifacts"] for row in rows
        ), "Changing SNAPSHOT artifact invalidates comparison"
        baseline = [row["seconds"] for row in rows if row["variant"] == "baseline"]
        combined = [row["seconds"] for row in rows if row["variant"] == "combined"]
        a, b = statistics.median(baseline), statistics.median(combined)
        result = {
            "sourceCommit": sha,
            "order": "A-B-B-A",
            "sameRunner": True,
            "cpuCount": os.cpu_count(),
            "platform": platform.platform(),
            "dependencyCache": "Each case starts from the same locally seeded Gradle user home; cold seed time excluded",
            "seedSeconds": seed["seconds"],
            "sameTests": True,
            "testCount": rows[0]["testCount"],
            "sameCommonArtifactHashes": True,
            "baselineSeconds": baseline,
            "combinedSeconds": combined,
            "baselineMedianSeconds": a,
            "combinedMedianSeconds": b,
            "timeReductionPercent": round((a - b) / a * 100, 2),
            "gradleInvocationReductionPercent": 50,
            "sampleSizePerVariant": 2,
            "productionDeploymentPerformed": False,
            "limitations": [
                "Four serial trials on one runner are observations, not a statistical performance guarantee",
                "A preseeded dependency cache is measured; do not label this a cold-cache improvement",
                "Unit tests and formatting only; integration/E2E coverage is unchanged",
                "Network variance and host filesystem cache effects remain; ABBA reduces but does not eliminate order effects",
            ],
        }
        (args.output / "summary.json").write_text(json.dumps(result, indent=2))
        print(
            json.dumps(
                {
                    key: value
                    for key, value in result.items()
                    if key not in ["limitations", "dependencyCache"]
                }
            ),
            flush=True,
        )


if __name__ == "__main__":
    main()
