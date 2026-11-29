#!/usr/bin/env bash
set -euo pipefail

export DEBIAN_FRONTEND=noninteractive
apt-get -o APT::Update::Error-Mode=any update
apt-get install --yes --no-install-recommends python3 unzip xvfb xauth openbox wmctrl \
    libgtk-3-0t64 libxtst6 libxrender1 libxi6 libasound2t64

# The container gets only the archive, fixture classes, and scripts from the runner.
unset JAVA_HOME JDK_HOME
if command -v java || [[ -e /usr/lib/jvm || -e /opt/java ]]; then
    printf '%s\n' 'Unexpected external Java runtime in the smoke-test container.' >&2
    exit 1
fi
if dpkg-query -W -f='${binary:Package}\n' | grep -E '^(openjdk|default-j(re|dk)|temurin|oracle-java|msopenjdk)'; then
    printf '%s\n' 'Unexpected Java package in the smoke-test container.' >&2
    exit 1
fi
printf '%s\n' 'Ubuntu 24.04 container has no JAVA_HOME, java command, or installed system JDK/JRE package.'

xvfb-run --auto-servernum --server-args='-screen 0 1600x1200x24' bash -ec '
    openbox &
    window_manager=$!
    trap "kill $window_manager 2>/dev/null || true" EXIT
    for attempt in {1..15}; do
        wmctrl -m >/dev/null 2>&1 && break
        sleep 1
    done
    wmctrl -m
    python3 /scripts/package-archive.py smoke --archive "/archives/$1" --fixture-dir /fixtures
' daymark-smoke "$1"
