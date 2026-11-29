"""Resolve release inputs and publish the complete, verified download set."""

import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

REPOSITORY = "Siddhartha231/TaskManager"
ROOT = Path(__file__).resolve().parents[1]
PLATFORMS = ("windows-x64", "macos-arm64", "linux-x64")
SEMVER_NUMBER = r"(?:0|[1-9][0-9]*)"
RELEASE_TAG = re.compile(rf"v(?P<version>{SEMVER_NUMBER}\.{SEMVER_NUMBER}\.{SEMVER_NUMBER})"
                         r"(?P<candidate>-rc\.[1-9][0-9]*)?")
PACKAGE_VERSION = re.compile(r"[0-9][A-Za-z0-9.-]*")


def git(*args):
    return subprocess.check_output(["git", *args], cwd=ROOT, text=True).strip()


def release_tag():
    if os.environ["GITHUB_EVENT_NAME"] != "push" or os.environ["GITHUB_REF_TYPE"] != "tag":
        return None
    event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text(encoding="utf-8"))
    if event.get("deleted"):
        return None
    tag = RELEASE_TAG.fullmatch(os.environ["GITHUB_REF_NAME"])
    if not tag:
        raise ValueError("Release tags must have the form vX.Y.Z or vX.Y.Z-rc.N.")
    return tag


def archive_version(tag, maven_version):
    if not PACKAGE_VERSION.fullmatch(maven_version):
        raise ValueError("The Maven project version is unsuitable for an archive filename.")
    if tag is None:
        return maven_version

    packaged_version = maven_version
    if tag["candidate"]:
        # The platform packagers strip Maven qualifiers and fill in a missing patch.
        packaged_version = maven_version.split("-", 1)[0]
        if packaged_version.count(".") == 1:
            packaged_version += ".0"
    if packaged_version != tag["version"]:
        raise ValueError(f"Tag {tag[0]} does not match Maven project version {maven_version}.")
    return tag[0]


def plan():
    commit = git("rev-parse", "HEAD")
    tag = release_tag()
    maven_version = ET.parse(ROOT / "pom.xml").getroot().findtext("{*}version", default="")
    version = archive_version(tag, maven_version)
    if tag:
        subprocess.run(
            ["git", "merge-base", "--is-ancestor", commit, "refs/remotes/origin/main"],
            cwd=ROOT,
            check=True,
        )
    publish = bool(tag and os.environ["GITHUB_REPOSITORY"] == REPOSITORY)
    print(f"Packaging version {version} from commit {commit}.")
    with Path(os.environ["GITHUB_OUTPUT"]).open("a", encoding="utf-8") as output:
        output.write(f"version={version}\npublish={str(publish).lower()}\n")


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def validated_artifacts(directory, version):
    expected_directories = {f"daymark-{platform}" for platform in PLATFORMS}
    if {entry.name for entry in directory.iterdir()} != expected_directories:
        raise ValueError("Expected exactly three platform artifact directories.")

    files = []
    for platform in PLATFORMS:
        artifact = directory / f"daymark-{platform}"
        archive = artifact / f"Daymark-{version}-{platform}.zip"
        checksum = archive.with_suffix(".zip.sha256")
        if artifact.is_symlink() or set(artifact.iterdir()) != {archive, checksum}:
            raise ValueError(f"Unexpected files in {artifact}.")
        for path in (archive, checksum):
            if path.is_symlink() or not path.is_file() or not path.stat().st_size:
                raise ValueError(f"Expected a nonempty regular file at {path}.")
        if checksum.read_text(encoding="ascii") != f"{sha256(archive)}  {archive.name}\n":
            raise ValueError(f"SHA-256 verification failed for {archive.name}.")
        files.extend((archive, checksum))
    return files


def api(path, *, paginate=False):
    command = ["gh", "api", f"repos/{REPOSITORY}/{path}"]
    if paginate:
        command.extend(("--paginate", "--slurp"))
    return json.loads(subprocess.check_output(command, text=True))


def require_current_tag(tag, commit):
    ref = api(f"git/ref/tags/{tag}")["object"]
    seen_tags = set()
    while ref["type"] == "tag":
        if ref["sha"] in seen_tags:
            raise ValueError(f"Invalid annotated tag chain for {tag}.")
        seen_tags.add(ref["sha"])
        ref = api(f"git/tags/{ref['sha']}")["object"]
    if ref["type"] != "commit" or ref["sha"] != commit:
        raise ValueError(f"{tag} no longer points to the validated commit {commit}.")


def release_command(command, tag, *args):
    subprocess.run(["gh", "release", command, tag, "--repo", REPOSITORY, *args], check=True)


def find_release(tag):
    matches = [
        release
        for page in api("releases", paginate=True)
        for release in page
        if release["tag_name"] == tag
    ]
    if len(matches) > 1:
        raise ValueError(f"Multiple release records exist for {tag}.")
    return next(iter(matches), None)


def uploaded_assets(release, expected_digests):
    assets = {}
    for page in api(f"releases/{release['id']}/assets", paginate=True):
        for asset in page:
            name = asset["name"]
            if name in assets or asset.get("state") != "uploaded" or expected_digests.get(name) != asset.get("digest"):
                raise ValueError(f"Unexpected or unverified asset on draft release: {name}.")
            assets[name] = asset
    return assets


def publish(directory):
    match = release_tag()
    if not match or os.environ["GITHUB_REPOSITORY"] != REPOSITORY:
        raise ValueError("Only a release tag push in the source repository can publish.")
    if (os.environ.get("MAVEN_VERIFICATION_RESULT") != "success"
            or os.environ.get("NATIVE_PACKAGING_RESULT") != "success"):
        raise ValueError("Publication requires successful Maven verification and native packaging.")
    tag = match[0]
    prerelease = bool(match["candidate"])
    prerelease_flag = f"--prerelease={str(prerelease).lower()}"
    files = validated_artifacts(directory, tag)
    expected_digests = {path.name: f"sha256:{sha256(path)}" for path in files}
    commit = git("rev-parse", "HEAD")
    require_current_tag(tag, commit)
    main = api("git/ref/heads/main")["object"]["sha"]
    if api(f"compare/{commit}...{main}")["status"] not in {"identical", "ahead"}:
        raise ValueError(f"The validated commit {commit} must be reachable from main.")

    marker = f"<!-- Daymark Actions run {os.environ['GITHUB_RUN_ID']} for {commit} -->"
    release = find_release(tag)
    if release is None:
        description = "Daymark release candidate" if prerelease else "Daymark stable release"
        release_command(
            "create", tag, "--verify-tag", "--draft", prerelease_flag, "--latest=false",
            "--title", f"Daymark {tag}", "--notes", f"{description}.\n\n{marker}",
        )
        release = find_release(tag)
        # A successful creation can take a moment to appear in the releases list.
        for delay in (1, 2, 4, 8):
            if release is not None:
                break
            time.sleep(delay)
            release = find_release(tag)
    if release is None:
        raise ValueError(f"Draft release {tag} is not visible yet. Retry this workflow run.")
    if not release["draft"] or release["prerelease"] != prerelease or marker not in (release["body"] or ""):
        raise ValueError(f"{tag} already has a release outside this run's draft.")

    already_uploaded = uploaded_assets(release, expected_digests)
    missing_files = [str(path) for path in files if path.name not in already_uploaded]
    if missing_files:
        release_command("upload", tag, *missing_files)
    if set(uploaded_assets(release, expected_digests)) != set(expected_digests):
        raise ValueError(f"Draft release {tag} is missing validated assets.")
    require_current_tag(tag, commit)
    latest_flag = "--latest=false" if prerelease else "--latest"
    release_command("edit", tag, "--verify-tag", "--draft=false", prerelease_flag, latest_flag)
    print(f"Published https://github.com/{REPOSITORY}/releases/tag/{tag}")


if __name__ == "__main__":
    try:
        match sys.argv[1:]:
            case ["plan"]:
                plan()
            case ["publish", directory]:
                publish(Path(directory))
            case _:
                raise ValueError("Usage: release-assets.py plan | publish ARTIFACT_DIRECTORY")
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        sys.exit(str(error))
