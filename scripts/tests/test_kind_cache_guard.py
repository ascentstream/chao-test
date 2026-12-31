"""Contract tests of scripts/kind-cache-guard.sh, run against a fake tool cache and stub
curl: what the guard must do to the kind that helm/kind-action is about to run, in the
states that cache can be in. The stub records every download; the guard must not need one
when the cached kind is good.
"""

import os
import platform
import subprocess
from pathlib import Path

import pytest

SCRIPTS = Path(__file__).resolve().parents[1]
GUARD = SCRIPTS / "kind-cache-guard.sh"

# What a rate-limited download of the kind release leaves behind: an HTML error page.
HTML_PAGE = "<!DOCTYPE html>\n<html>\n<head><title>403</title></head>\n</html>\n"
# What the stub download answers: a stand-in for a real binary.
GOOD_KIND = '#!/usr/bin/env bash\necho "kind v0.17.0 stub"\n'


def write_exec(path: Path, body: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(body, encoding="utf-8")
    path.chmod(0o755)


class FakeRunner:
    """A stand-in GitHub runner: a tool cache, a bin dir with a stub curl, a download log."""

    def __init__(self, root: Path) -> None:
        self.cache = root / "toolcache"
        self.cache.mkdir()
        self.bin = root / "bin"
        self.bin.mkdir()
        self.downloads = root / "downloads.log"
        # what the stub curl will hand out from now on
        self.payload = root / "payload"
        self.payload.write_text(GOOD_KIND, encoding="utf-8")
        write_exec(
            self.bin / "curl",
            "#!/usr/bin/env bash\n"
            'echo "curl $*" >> "' + str(self.downloads) + '"\n'
            "# answer every request with the payload; the argument after -o / -sSLo is the output\n"
            'out=""; while [ $# -gt 0 ]; do\n'
            '  case "$1" in -o|-sSLo) out="$2";; esac\n'
            "  shift\n"
            "done\n"
            '[ -z "$out" ] && exit 22\n'
            'cp "' + str(self.payload) + '" "$out"\n',
        )
        # the retries must not make the tests wait
        write_exec(self.bin / "sleep", "#!/usr/bin/env bash\nexit 0\n")

    def cached_kind(self) -> Path:
        """The path kind-action's kind.sh computes and executes, on this machine's architecture."""
        arch = {"x86_64": "amd64", "aarch64": "arm64", "arm64": "arm64"}[
            platform.machine()
        ]
        return self.cache / "kind" / "v0.17.0" / arch / "kind" / "bin" / "kind"

    def run_guard(self) -> subprocess.CompletedProcess:
        environment = {
            **os.environ,
            "PATH": str(self.bin) + os.pathsep + os.environ["PATH"],
            "RUNNER_TOOL_CACHE": str(self.cache),
        }
        return subprocess.run(
            ["bash", str(GUARD)],
            env=environment,
            capture_output=True,
            text=True,
            timeout=60,
            check=False,
        )


@pytest.fixture(name="runner")
def runner_fixture(tmp_path: Path) -> FakeRunner:
    return FakeRunner(tmp_path)


def test_an_html_page_in_the_cache_is_replaced_by_a_downloaded_kind(
    runner: FakeRunner,
) -> None:
    # 2026-12-19 and 2026-12-26: kind-action executed this as a shell script
    write_exec(runner.cached_kind(), HTML_PAGE)

    done = runner.run_guard()

    assert done.returncode == 0, done.stdout + done.stderr
    assert runner.cached_kind().read_text(encoding="utf-8") == GOOD_KIND
    assert runner.downloads.read_text(encoding="utf-8").count("curl") == 1


def test_a_good_cached_kind_is_left_alone(runner: FakeRunner) -> None:
    write_exec(runner.cached_kind(), GOOD_KIND)

    done = runner.run_guard()

    assert done.returncode == 0, done.stdout + done.stderr
    assert not runner.downloads.exists(), "no download when the cached kind runs"
    assert runner.cached_kind().read_text(encoding="utf-8") == GOOD_KIND


def test_a_missing_kind_is_installed_checked_so_kind_action_never_downloads_it(
    runner: FakeRunner,
) -> None:
    # A clean cache is how the poisoning starts: kind-action would download kind itself,
    # unchecked, and keep whatever the host answered. The guard does that download instead.
    done = runner.run_guard()

    assert done.returncode == 0, done.stdout + done.stderr
    assert runner.cached_kind().read_text(encoding="utf-8") == GOOD_KIND
    assert os.access(
        runner.cached_kind(), os.X_OK
    ), "kind-action runs it only if executable"


def test_a_download_that_answers_html_again_leaves_no_binary_behind(
    runner: FakeRunner,
) -> None:
    # the reason the cache got poisoned: the release host was rate limiting. If it still
    # is, the guard must leave nothing that kind-action would execute as a program.
    write_exec(runner.cached_kind(), HTML_PAGE)
    runner.payload.write_text(HTML_PAGE, encoding="utf-8")

    done = runner.run_guard()

    assert done.returncode == 0, done.stdout + done.stderr
    assert not runner.cached_kind().exists(), (
        "an HTML page must not be left where kind-action runs it: " + done.stdout
    )


def test_a_clean_cache_and_a_rate_limited_host_stay_clean(runner: FakeRunner) -> None:
    # How the cache got poisoned in the first place: a clean cache, and the host
    # answering the download with an error page.
    runner.payload.write_text(HTML_PAGE, encoding="utf-8")

    done = runner.run_guard()

    assert done.returncode == 0, done.stdout + done.stderr
    assert not runner.cached_kind().exists(), done.stdout


def test_the_guard_checks_the_version_kind_action_uses() -> None:
    # the guard looks at one fixed path, keyed by version; a version change on one side
    # only would leave it watching a file nobody runs
    import re

    action = (SCRIPTS.parent / ".github/actions/run-chaos-test/action.yml").read_text(
        encoding="utf-8"
    )
    kind_action = action[action.index("uses: helm/kind-action") :]
    explicit = re.search(r"^\s+version:\s*(\S+)", kind_action, re.MULTILINE)
    used = explicit.group(1) if explicit else "v0.17.0"  # kind-action's own default

    guard = GUARD.read_text(encoding="utf-8")
    guarded = re.search(r'VERSION="\$\{KIND_VERSION:-(\S+)\}"', guard).group(1)

    assert guarded == used, (
        f"kind-action runs {used}, the guard checks {guarded}: change both, or the guard "
        "watches a file nobody executes"
    )
