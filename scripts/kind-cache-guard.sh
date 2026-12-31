#!/usr/bin/env bash
# Makes sure the kind that helm/kind-action is about to run is a program.
#
# kind-action runs one fixed file: $RUNNER_TOOL_CACHE/kind/<version>/<arch>/kind/bin/kind. It
# installs that file only when it is missing or not executable, and it installs whatever the
# release host hands back, unchecked. Under rate limiting that is an HTML error page: it gets
# the executable bit, stays in the tool cache, and every later job that lands on the same
# runner host executes it as a shell script (".logo: command not found").
#
# So this looks at that very file. A kind that runs is left alone. A missing one, or one
# that is not a working program, is installed from the same release after being checked by
# running it. When the host is still answering with error pages, nothing is put there, and
# kind-action's own unchecked install is what remains.
#
# kind on PATH is not consulted: kind-action does not use it.
set -uo pipefail

VERSION="${KIND_VERSION:-v0.17.0}"
case "$(uname -m)" in
    x86_64) ARCH=amd64 ;;
    aarch64 | arm64) ARCH=arm64 ;;
    *) echo "kind cache guard: unsupported architecture $(uname -m), leaving the cache alone"; exit 0 ;;
esac

if [ -z "${RUNNER_TOOL_CACHE:-}" ]; then
    echo "kind cache guard: RUNNER_TOOL_CACHE is not set, leaving the cache alone"
    exit 0
fi
KIND="${RUNNER_TOOL_CACHE}/kind/${VERSION}/${ARCH}/kind/bin/kind"
URL="https://github.com/kubernetes-sigs/kind/releases/download/${VERSION}/kind-linux-${ARCH}"

runs() {
    # a program that prints a version: an HTML page answers "command not found" instead
    [ -x "$1" ] && "$1" version >/dev/null 2>&1
}

if runs "$KIND"; then
    echo "kind cache guard: the cached kind runs ($("$KIND" version)), left alone"
    exit 0
fi

if [ -e "$KIND" ]; then
    echo "kind cache guard: the cached kind at $KIND is not a working program; replacing it"
    head -c 64 "$KIND" | tr -d '\0' | head -n 2 | sed 's/^/kind cache guard: it starts with: /'
    rm -f "$KIND"
else
    # A missing one is installed here rather than by kind-action, whose download is
    # unchecked: that is how a clean cache gets poisoned in the first place.
    echo "kind cache guard: no cached kind at $KIND; installing it"
fi

downloaded="$(mktemp)"
trap 'rm -f "$downloaded"' EXIT
for attempt in 1 2 3; do
    if curl -fsSL --connect-timeout 15 -o "$downloaded" "$URL" 2>/dev/null \
            && [ -s "$downloaded" ] && chmod +x "$downloaded" && runs "$downloaded"; then
        mkdir -p "$(dirname "$KIND")"
        mv "$downloaded" "$KIND"
        trap - EXIT
        echo "kind cache guard: installed $("$KIND" version) at $KIND"
        exit 0
    fi
    echo "kind cache guard: download attempt ${attempt}/3 is not a working kind"
    [ "$attempt" -lt 3 ] && sleep "$((attempt * 5))"
done

echo "kind cache guard: could not get a working kind; nothing left for kind-action to execute"
exit 0
