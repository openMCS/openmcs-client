# Continuous integration

`.github/workflows/ci.yml` runs the light checks of every pull request into `main`, and of every push to `main`, on
GitHub-hosted runners, as [openmcs-server's CI](https://github.com/openMCS/openmcs-server/blob/main/docs/CI.md) does. The
regressions need the lab machine (Android emulators, `binder_linux`, phones) and are not part of it: a maintainer starts
the Android regression there with the label `lab` ([below](#lab-runs)), or run them as
[CONTRIBUTING](CONTRIBUTING.md#4-tests) says and report the result in the pull request.

## 1. Stages

| Stage | Job | What it checks | Fails the run |
|---|---|---|---|
| 1 | Basic Checks | the contributor licence agreement of the pull request's author and every commit's author; the licence lines of the source files the pull request adds; the Ubuntu base image of `linux/docker/Dockerfile` is the one openmcs-server pins; secrets in the commits (gitleaks); commits without `Signed-off-by` | yes, except the sign-off, which is a warning |
| 2 | Code Style and Lint | the changed files, at the pull request and at its base: clang-format, gofmt and ruff format; clang-tidy, ruff and the naming check. The Python tests of the Android lab and its regression runner; every Python file compiles | a file that is not formatted and was formatted at the base (or is new), a failed Python test; lint findings are warnings |
| 3 | Linux Client (Ubuntu 24.04) | the C++ unit tests (`ctest`), then the client image | yes |
| 4 | Linux Client (Ubuntu 26.04) | the same on the default release, and the dispatcher and agent images, whose builds run `go vet` and `go test` | yes |
| 5 | Android Client | the unit tests of `core` and `app`, the debug APK; Android lint | tests and build; lint is reported only |
| 6 | Memory Leaks and Safety | `tools/ci/sanitize`: the C++ unit tests built with AddressSanitizer, LeakSanitizer and UndefinedBehaviorSanitizer (leaks, heap and stack errors, undefined behaviour, failed assertions of the C++ library), with the openmcs-server libraries they link; the Go tests of the dispatcher and the agent with the race detector | yes |
| 7 | Summary | one table, one row per job | if a job failed |

The clients are built against openmcs-server's `main`, checked out by the workflow, so a change of the server can make
the clients' CI fail. The list of signed contributor licence agreements is openmcs-server's
`.github/cla/signers.json`, for both repositories.

openmcs-server's development and lint images are built with their layers in GitHub's cache, so they are built again only
when the server changes them. The action `.github/actions/image-cache` hands the build step the variables buildx needs
for it: a `run` step does not have them, and without them buildx skips the cache silently. A cache that cannot be
written does not fail the run.

The Android runtime the screenshot tests run on (200 MB, from Maven Central) is pinned in
`tools/ci/android-runtime.sha256`, fetched with retries before the tests and kept in GitHub's cache.

Gradle and the libraries of the Android build are kept in GitHub's cache too, under a key made from the build files, so
a run downloads only what a change of these files adds. Without a cache Gradle downloads all of them; when Maven Central
refuses a download (429), it is tried again for about two minutes. Compiled output is not kept: every run builds and
tests everything.

When a run has finished, `.github/workflows/ci-comment.yml` writes its result on the pull request, in one
comment that each run posts anew at the end. GitHub starts that workflow from `main` only.

### Required checks

The ruleset `Main: required checks` (`.github/rulesets/main.json`, applied with
`gh api -X POST repos/openMCS/openmcs-client/rulesets --input .github/rulesets/main.json`) makes `main` take changes
only through a pull request whose CI passed: the check `7 · Summary`, which passes only when the six other jobs
passed, from GitHub Actions. It has no bypass, so it holds for maintainers and administrators too; a pull request
behind `main` need not be updated first. The regressions on the lab machine are not a required check.

### Lab runs

The label `lab` on a pull request starts two more stages in Jenkins on the lab machine, about half an hour:
`Lab / 08 · Lab Images` builds the images of the pull request with openmcs-server's `main`, and
`Lab / 11 · Android Regression` runs the Android client's regression on them. Both report to the pull request as
checks. Jenkins looks for the label every 5 minutes, and only counts it when a repository administrator set it; a pull
request from a fork is never started this way. openmcs-server's [JENKINS](https://github.com/openMCS/openmcs-server/blob/main/docs/JENKINS.md) has the details.

## 2. The same checks by hand

With openmcs-server checked out beside this repository, or `OPENMCS_SERVER` set to its path:

```bash
tools/ci/gate origin/main              # licence lines, base image, sign-off
tools/ci/server-tool cla origin/main   # contributor licence agreements
tools/ci/secret-scan origin/main       # gitleaks on the commits since origin/main
tools/ci/tool-image lint               # once: openmcx-lint:0.3
tools/ci/static origin/main            # formatting and lint of what you changed; details in artifacts/ci/static/
tools/ci/tool-image dev                # once: openmcx-dev:0.7 (dev 24.04: openmcx-dev:0.7-ubuntu24.04)
tools/ci/linux                         # C++ and Go unit tests, the three images with the tag ci (24.04: the client only)
tools/ci/android                       # Android unit tests, debug APK, lint
tools/ci/lab-tooling                   # the Python tests
tools/ci/sanitize                      # unit tests under the sanitizers, Go tests with the race detector
```

The run keeps the lists of lint findings and the Android test and lint reports for 14 days, and the sanitizer reports when that job fails; it uploads no APK.
