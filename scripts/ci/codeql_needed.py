#!/usr/bin/env python3
#
# Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#      http://www.apache.org/licenses/LICENSE-2.0
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#

"""Whether CodeQL's analysis jobs have anything to analyse in a pull request (.github/workflows/codeql.yml).

`Analyze (java-kotlin)` traces `./gradlew clean classes`, which compiles main sources only (not `src/test/`,
`src/testFixtures/`, or `src/jmh/`). A pull request that changes none of what that compilation reads cannot change its
result, and the job, a required check, would spend 8 to 9 minutes (a traced build with no cache) to find that out.
`Analyze (javascript-typescript)` scans `typescript/` only (`.github/codeql/codeql-javascript.yml`) with `build-mode: none`
(~45 s). Because branch protection on `main` also requires the aggregated GitHub Code Scanning `CodeQL` check (which is
only posted when at least one CodeQL job uploads SARIF), `javascript-typescript` skips only when `java-kotlin` IS
analysing and nothing under `typescript/` changed; when `java-kotlin` skips (e.g. docs, test-only Kotlin, or CI PRs),
`javascript-typescript` still runs so `CodeQL` always reports.

The lists err wide, on purpose: for `java-kotlin`, any Kotlin, Java or Gradle file outside the non-main source sets
(`src/test/`, `src/testFixtures/`, `src/jmh/`), the build's own directories (including all of `buildSrc/`), the version
catalog (a library's version changes what the extractor resolves), and the files that decide how the job builds; for
`javascript-typescript`, any file under `typescript/` and the CodeQL config/workflow/script. Every push to `main`, the
scheduled run and a manual run analyse in full, always: this script never decides for them. Anything it cannot read
(no diff, an error) analyses.

Usage: codeql_needed.py --event <github event name> [--language java-kotlin|javascript-typescript] [--base <rev> --head <rev>]
Prints the decision and the paths that triggered it; with GITHUB_OUTPUT set, writes `analyse=true|false`; with
GITHUB_STEP_SUMMARY set, writes the same as the job summary.
"""
import argparse
import os
import re
import subprocess
import sys

# What the compilation CodeQL traces reads, or how the job runs it. A file that matches any of these is analysed
# (unless excluded as a non-main Kotlin/Java source set below).
ANALYSED = re.compile(
    r"""(
        \.(kt|kts|java|gradle)$                      # sources and build scripts, wherever they are (a new source root is covered)
      | ^gradle\.properties$                         # the build's own settings
      | ^gradle/                                     # the version catalog, the wrapper, anything the build reads from here
      | ^buildSrc/
      | ^\.github/codeql/                            # what CodeQL is configured to report
      | ^\.github/gradle/                            # the init scripts the job's resolution loads
      | ^\.github/actions/
      | ^\.github/scripts/(resolve-dependencies|dependency-cache-key)\.sh$
      | ^\.github/workflows/codeql\.yml$
      | ^scripts/ci/codeql_needed\.py$
    )""",
    re.VERBOSE,
)

# Source sets that `./gradlew clean classes` never compiles (main sources only, maintainer's decision 2026-11-22).
# Build scripts (.kts/.gradle) and `buildSrc/` are never excluded.
NON_MAIN_SOURCE = re.compile(r"(^|/)src/(test|testFixtures|jmh)/.*\.(kt|java)$")

# What CodeQL's `Analyze (javascript-typescript)` scans (.github/codeql/codeql-javascript.yml), or how the job runs it.
ANALYSED_JS = re.compile(
    r"""(
        ^typescript/
      | ^\.github/codeql/
      | ^\.github/workflows/codeql\.yml$
      | ^scripts/ci/codeql_needed\.py$
    )""",
    re.VERBOSE,
)

LANGUAGES = ("java-kotlin", "javascript-typescript")


def triggers(paths, language="java-kotlin"):
    """The paths among [paths] that CodeQL's analysis for [language] can see."""
    if language == "java-kotlin":
        return [
            path for path in paths
            if ANALYSED.search(path) and (path.startswith("buildSrc/") or not NON_MAIN_SOURCE.search(path))
        ]
    if language == "javascript-typescript":
        return [path for path in paths if ANALYSED_JS.search(path)]
    raise ValueError(f"unknown language: {language}")


def changed(base, head):
    """The files changed from [base] to [head], renames as a delete and an add; None when git cannot say."""
    out = subprocess.run(["git", "diff", "--name-only", "--no-renames", base, head], capture_output=True, text=True)
    return out.stdout.splitlines() if out.returncode == 0 else None


def decide(event, paths, language="java-kotlin"):
    """(analyse, reason, triggering paths): analyse always, except a pull request whose paths none can matter.

    At least one CodeQL job always analyses on a pull request so GitHub Code Scanning receives a SARIF upload and posts
    the required `CodeQL` check: `javascript-typescript` skips only when `java-kotlin` is analysing."""
    if event != "pull_request":
        return True, f"analysed: a {event} run analyses in full", []
    if paths is None:
        return True, "analysed: the changed files could not be read", []
    hits = triggers(paths, language)
    subject = "a Kotlin, Java or build file" if language == "java-kotlin" else "a TypeScript or CodeQL config file"
    if hits:
        return True, f"analysed: {subject} changed", hits
    if language == "javascript-typescript" and not triggers(paths, "java-kotlin"):
        return True, "analysed: java-kotlin skipped; keeping the required CodeQL check reporting", []
    return False, f"skipped: no {subject.removeprefix('a ')} changed", []


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--event", required=True)
    parser.add_argument("--language", choices=LANGUAGES, default="java-kotlin")
    parser.add_argument("--base", default="HEAD^1")
    parser.add_argument("--head", default="HEAD")
    args = parser.parse_args()
    paths = changed(args.base, args.head) if args.event == "pull_request" else None
    analyse, reason, hits = decide(args.event, paths, args.language)
    lines = [reason] + [f"  {path}" for path in hits[:20]] + ([f"  and {len(hits) - 20} more"] if len(hits) > 20 else [])
    if not analyse:
        lines.append(f"{len(paths)} file(s) changed, none of them seen by the analysis:")
        lines += [f"  {path}" for path in paths[:20]]
    print("\n".join(lines))
    print(f"::notice::CodeQL {args.language} {reason}")
    if os.environ.get("GITHUB_OUTPUT"):
        with open(os.environ["GITHUB_OUTPUT"], "a") as out:
            out.write(f"analyse={'true' if analyse else 'false'}\n")
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as out:
            out.write(f"### CodeQL {args.language}\n\n" + "\n".join(f"- {line.strip()}" for line in lines) + "\n")


if __name__ == "__main__":
    sys.exit(main())
