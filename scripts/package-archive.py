#!/usr/bin/env python3
"""Create and smoke-test native Daymark release archives."""

import argparse
import hashlib
import os
import platform
import re
import shutil
import stat
import subprocess
import sys
import tempfile
from pathlib import Path, PurePosixPath
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo


SUPPORTED = {"windows": "x64", "macos": "arm64", "linux": "x64"}
VERSION = r"v?[0-9]+(?:\.[0-9]+)+(?:-[0-9A-Za-z]+(?:[.-][0-9A-Za-z]+)*)?"
ARCHIVE_NAME = re.compile(rf"Daymark-(?P<version>{VERSION})-(?P<os>windows|macos|linux)-(?P<arch>x64|arm64)\.zip")
IMAGE_PATHS = {
    "windows": ("Daymark", "Daymark.exe", "app", "runtime", "bin/server/jvm.dll", "win"),
    "macos": (
        "Daymark.app", "Contents/MacOS/Daymark", "Contents/app",
        "Contents/runtime/Contents/Home", "lib/server/libjvm.dylib", "mac-aarch64",
    ),
    "linux": ("Daymark", "bin/Daymark", "lib/app", "lib/runtime", "lib/server/libjvm.so", "linux"),
}


def sha256(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def assert_native(os_name, arch):
    native_os = {"win32": "windows", "darwin": "macos", "linux": "linux"}.get(sys.platform)
    machine = platform.machine().lower()
    native_arch = {"amd64": "x64", "x86_64": "x64", "aarch64": "arm64", "arm64": "arm64"}.get(machine)
    if SUPPORTED[os_name] != arch or (native_os, native_arch) != (os_name, arch):
        raise ValueError(f"Expected native {os_name}/{arch}, found {sys.platform}/{machine}")


def checksum_line(archive):
    return f"{sha256(archive)}  {archive.name}\n"


def create_archive(image, version, os_name, arch, output):
    assert_native(os_name, arch)
    image_name = IMAGE_PATHS[os_name][0]
    if image.name != image_name or image.is_symlink() or not image.is_dir():
        raise ValueError(f"Expected a native {image_name} application image: {image}")
    if not re.fullmatch(VERSION, version):
        raise ValueError(f"Invalid application archive version: {version}")

    output = output.resolve()
    image = image.resolve()
    if output.is_relative_to(image):
        raise ValueError("The archive output directory must be outside the application image")
    output.mkdir(parents=True, exist_ok=True)
    archive = output / f"Daymark-{version}-{os_name}-{arch}.zip"
    with tempfile.TemporaryDirectory(prefix=".daymark-archive-", dir=output) as staging:
        staged_archive = Path(staging) / archive.name
        with ZipFile(staged_archive, "w", compression=ZIP_DEFLATED) as release:
            release.write(image, image.name)
            for folder, directories, files in os.walk(image, followlinks=False):
                directories.sort()
                for name in sorted(directories + files):
                    path = Path(folder) / name
                    relative = path.relative_to(image.parent).as_posix()
                    if path.is_symlink():
                        link = ZipInfo(relative)
                        link.create_system = 3
                        link.external_attr = path.lstat().st_mode << 16
                        release.writestr(link, os.readlink(path))
                    elif path.is_dir() or path.is_file():
                        release.write(path, relative)
                    else:
                        raise ValueError(f"Unsupported file in application image: {path}")
        validate_members(staged_archive, image_name, os_name)
        staged_checksum = staged_archive.with_suffix(".zip.sha256")
        staged_checksum.write_text(checksum_line(staged_archive), encoding="ascii", newline="\n")
        staged_archive.replace(archive)
        staged_checksum.replace(archive.with_suffix(".zip.sha256"))
    print(archive, flush=True)


def validate_members(archive, image_name, os_name):
    with ZipFile(archive) as release:
        paths = {}
        links = {}
        names = set()
        for member in release.infolist():
            raw = member.orig_filename.removesuffix("/")
            parts = raw.split("/")
            path = PurePosixPath(raw)
            name_key = raw if os_name == "linux" else raw.casefold()
            if (
                parts[0] != image_name
                or any(part in {"", ".", ".."} for part in parts)
                or any(character in raw for character in ("\\", "\0", ":"))
                or name_key in names
            ):
                raise ValueError(f"Unexpected ZIP entry: {member.orig_filename!r}")
            if os_name == "windows" and any(
                part.rstrip(" .") != part
                or any(character in part for character in '<>|"?*')
                or re.fullmatch(r"(?i:CON|PRN|AUX|NUL|COM[0-9¹²³]|LPT[0-9¹²³])", part.split(".")[0])
                for part in parts
            ):
                raise ValueError(f"Unsupported Windows ZIP entry: {member.orig_filename!r}")
            names.add(name_key)
            file_type = stat.S_IFMT(member.external_attr >> 16)
            if file_type == stat.S_IFLNK:
                if os_name == "windows" or member.file_size > 4096:
                    raise ValueError(f"Unsupported symbolic link: {path}")
                target = os.fsdecode(release.read(member))
                depth = len(parts) - 1
                if target.startswith("/") or any(character in target for character in ("\\", "\0", ":")):
                    raise ValueError(f"Unsupported symbolic link target: {path} -> {target!r}")
                for part in PurePosixPath(target).parts:
                    depth += -1 if part == ".." else 1
                    if depth < 1:
                        raise ValueError(f"Symbolic link escapes image: {path} -> {target!r}")
                links[path] = target
            elif file_type not in {0, stat.S_IFREG, stat.S_IFDIR}:
                raise ValueError(f"Unsupported ZIP entry type: {path}")
            paths[path] = member
        if PurePosixPath(image_name) not in paths:
            raise ValueError(f"ZIP does not contain {image_name}")
        def key(path):
            return path.as_posix() if os_name == "linux" else path.as_posix().casefold()

        link_names = {key(path) for path in links}
        for path in paths:
            if any(key(parent) in link_names for parent in path.parents):
                raise ValueError(f"ZIP entry traverses a symbolic link: {path}")
    return paths, links


def extract_archive(archive, directory, os_name, image_name):
    paths, links = validate_members(archive, image_name, os_name)
    directory.mkdir()
    if os_name == "macos":
        subprocess.run(["/usr/bin/ditto", "-x", "-k", str(archive), str(directory)], check=True)
    elif os_name == "linux":
        subprocess.run(["unzip", "-q", str(archive), "-d", str(directory)], check=True)
    else:
        with ZipFile(archive) as release:
            release.extractall(directory)
    for path, member in paths.items():
        extracted = directory.joinpath(*path.parts)
        if path in links:
            if not extracted.is_symlink() or os.readlink(extracted) != links[path]:
                raise ValueError(f"Extraction did not preserve symbolic link: {path}")
            if not extracted.resolve(strict=True).is_relative_to(directory / image_name):
                raise ValueError(f"Extracted symbolic link escapes image: {path}")
        elif not extracted.exists():
            raise ValueError(f"Missing extracted entry: {path}")
        elif os_name != "windows" and not member.is_dir():
            expected = (member.external_attr >> 16) & 0o111
            if (extracted.stat().st_mode & 0o111) != expected:
                raise ValueError(f"Extraction did not preserve executable permissions: {path}")


def verify_image(image, os_name):
    _, entry, app_dir, runtime_dir, jvm, javafx_classifier = IMAGE_PATHS[os_name]
    launcher = image / entry
    library = image / app_dir
    runtime = image / runtime_dir
    java = runtime / "bin" / ("java.exe" if os_name == "windows" else "java")
    for path in (launcher, java, runtime / jvm, runtime / "lib/modules"):
        if not path.is_file():
            raise ValueError(f"Expected packaged file is missing: {path}")
    patterns = [
        "sqlite-jdbc-*.jar",
        *(f"javafx-{module}-*-{javafx_classifier}.jar" for module in ("base", "controls", "graphics")),
    ]
    for pattern in patterns:
        if len(list(library.glob(pattern))) != 1:
            raise ValueError(f"Expected one {pattern} in {library}")
    jars = list(library.glob("*.jar"))
    main = [path for path in jars if re.fullmatch(r"daymark-[0-9].*\.jar", path.name)]
    core = [path for path in jars if re.fullmatch(r"daymark-core-[0-9].*\.jar", path.name)]
    if len(main) != 1 or len(core) != 1:
        raise ValueError(f"Expected one Daymark application JAR and one core JAR in {library}")
    main_version = main[0].name.removeprefix("daymark-").removesuffix(".jar")
    core_version = core[0].name.removeprefix("daymark-core-").removesuffix(".jar")
    if not re.fullmatch(VERSION, main_version) or main_version != core_version:
        raise ValueError(f"Daymark application and core JAR versions do not match in {library}")
    for pattern in ("daymark-server-*.jar", "spring-*.jar", "tomcat-*.jar", "postgresql-*.jar", "flyway-*.jar"):
        if list(library.glob(pattern)):
            raise ValueError(f"Unexpected server dependency matching {pattern} in {library}")
    for pattern in ("junit-*.jar", "testfx-*.jar", "hamcrest-*.jar", "opentest4j-*.jar", "apiguardian-*.jar"):
        if list(library.glob(pattern)):
            raise ValueError(f"Unexpected test dependency matching {pattern} in {library}")
    return launcher, library, runtime, java


def run_checked(command, directory, environment):
    result = subprocess.run(
        command, cwd=directory, env=environment, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
        text=True, encoding="utf-8", errors="replace", timeout=60,
    )
    if result.returncode:
        raise RuntimeError(f"{Path(command[0]).name} exited with code {result.returncode}\n{result.stdout}")
    return result.stdout


def isolated_profile(root, os_name):
    home = root / "home"
    first_work = root / "first-work"
    second_work = root / "second-work"
    temp = root / "temp"
    clean_path = root / "empty-bin"
    for directory in (home, first_work, second_work, temp, clean_path):
        directory.mkdir(parents=True)
    environment = os.environ.copy()
    for key in (
        "JAVA_HOME", "JRE_HOME", "JDK_HOME", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS",
        "CLASSPATH", "LD_LIBRARY_PATH", "DYLD_LIBRARY_PATH", "DYLD_FALLBACK_LIBRARY_PATH",
    ):
        environment.pop(key, None)
    environment.update({
        "PATH": str(Path(os.environ["SystemRoot"]) / "System32") if os_name == "windows" else str(clean_path),
        "HOME": str(home),
        "USERPROFILE": str(home),
        "LOCALAPPDATA": str(root / "local-data"),
        "APPDATA": str(root / "roaming-data"),
        "XDG_DATA_HOME": str(root / "data"),
        "XDG_CACHE_HOME": str(root / "cache"),
        "XDG_CONFIG_HOME": str(root / "config"),
        "TMP": str(temp),
        "TEMP": str(temp),
        "TMPDIR": str(temp),
        "JAVA_TOOL_OPTIONS": f'"-Duser.home={home}"',
    })
    if shutil.which("java", path=environment["PATH"]):
        raise ValueError("A separate java command is still available on the launcher PATH")
    if os_name == "windows":
        database = root / "local-data/Daymark/daymark-accounts.db"
    elif os_name == "macos":
        database = home / "Library/Application Support/Daymark/daymark-accounts.db"
    else:
        database = root / "data/daymark/daymark-accounts.db"
    return environment, database, first_work, second_work


def launch(launcher, work, runtime, database, environment):
    with tempfile.TemporaryDirectory(prefix="markers-", dir=work.parent) as markers:
        database_marker = Path(markers) / "database.txt"
        runtime_marker = Path(markers) / "runtime.txt"
        output = run_checked(
            [str(launcher), f"--startup-check={database_marker}", f"--startup-runtime-check={runtime_marker}"],
            work, environment,
        )
        if not database_marker.is_file() or not runtime_marker.is_file():
            raise ValueError(f"Missing launcher startup or shutdown confirmation\n{output}")
        actual_database = Path(database_marker.read_text(encoding="utf-8")).resolve()
        actual_runtime = Path(runtime_marker.read_text(encoding="utf-8")).resolve()
        if actual_database != database.resolve() or not database.is_file():
            raise ValueError(f"Daymark opened {actual_database} instead of {database}\n{output}")
        if actual_runtime != runtime.resolve():
            raise ValueError(f"Daymark used {actual_runtime} instead of bundled runtime {runtime}\n{output}")
        print(f"Launched from {work.name}, opened the expected database, and shut down with the bundled runtime.",
              flush=True)


def run_fixture(java, library, fixture_dir, action, database, environment):
    classpath = os.pathsep.join((str(fixture_dir), str(library / "*")))
    run_checked([str(java), "-classpath", classpath, "SmokeDatabase", action, str(database)],
                fixture_dir, environment)


def assert_database_files(root, expected):
    databases = set(root.rglob("daymark*.db*"))
    if databases != set(expected):
        raise ValueError(f"Unexpected database or unfinished SQLite files in {root}: {databases}")


def smoke_archive(archive, fixture_dir):
    name = ARCHIVE_NAME.fullmatch(archive.name)
    if not name:
        raise ValueError(f"Unrecognized archive filename: {archive.name}")
    os_name = name["os"]
    assert_native(os_name, name["arch"])
    archive = archive.resolve()
    fixture_dir = fixture_dir.resolve()
    if not (fixture_dir / "SmokeDatabase.class").is_file():
        raise ValueError(f"Compile scripts/SmokeDatabase.java into {fixture_dir} before running smoke")
    checksum = archive.with_suffix(".zip.sha256").read_bytes()
    if checksum != checksum_line(archive).encode("ascii"):
        raise ValueError(f"SHA-256 checksum mismatch for {archive.name}")

    image_name = IMAGE_PATHS[os_name][0]
    with tempfile.TemporaryDirectory(prefix="daymark-smoke-") as scratch:
        root = Path(scratch).resolve()
        extraction = root / "extracted"
        extract_archive(archive, extraction, os_name, image_name)
        launcher, library, runtime, java = verify_image(extraction / image_name, os_name)
        print("Launching with JAVA_HOME unset and no java command on PATH.", flush=True)

        fresh_root = root / "fresh-profile"
        environment, fresh, first, second = isolated_profile(fresh_root, os_name)
        launch(launcher, first, runtime, fresh, environment)
        assert_database_files(root, [fresh])
        run_fixture(java, library, fixture_dir, "check-empty", fresh, environment)
        run_fixture(java, library, fixture_dir, "insert", fresh, environment)
        launch(launcher, second, runtime, fresh, environment)
        run_fixture(java, library, fixture_dir, "check-restart", fresh, environment)
        assert_database_files(root, [fresh])

        old_file_root = root / "old-file-profile"
        environment, account_db, first, second = isolated_profile(old_file_root, os_name)
        account_db.parent.mkdir(parents=True, exist_ok=True)
        old_databases = (account_db.with_name("daymark.db"), first / "daymark.db")
        for old_db in old_databases:
            run_fixture(java, library, fixture_dir, "create-old", old_db, environment)
        original_hashes = {old_db: sha256(old_db) for old_db in old_databases}
        expected_files = [fresh, account_db, *old_databases]
        launch(launcher, first, runtime, account_db, environment)
        run_fixture(java, library, fixture_dir, "check-empty", account_db, environment)
        assert_database_files(root, expected_files)
        run_fixture(java, library, fixture_dir, "insert", account_db, environment)
        for work in (second, first):
            launch(launcher, work, runtime, account_db, environment)
            run_fixture(java, library, fixture_dir, "check-restart", account_db, environment)
            assert_database_files(root, expected_files)
            for old_db, original_hash in original_hashes.items():
                if sha256(old_db) != original_hash:
                    raise ValueError(f"Older database changed: {old_db}")
    print(f"{archive.name} passed fresh-profile, persistence, and older database preservation smoke checks.",
          flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    create = commands.add_parser("create", help="archive the native application image and write its checksum")
    create.add_argument("--image", type=Path, required=True)
    create.add_argument("--version", required=True)
    create.add_argument("--platform", choices=SUPPORTED, required=True)
    create.add_argument("--arch", choices=("x64", "arm64"), required=True)
    create.add_argument("--output", type=Path, required=True)
    smoke = commands.add_parser("smoke", help="extract, inspect and launch a native release archive")
    smoke.add_argument("--archive", type=Path, required=True)
    smoke.add_argument("--fixture-dir", type=Path, required=True)
    args = parser.parse_args()
    if args.command == "create":
        create_archive(args.image, args.version, args.platform, args.arch, args.output)
    else:
        smoke_archive(args.archive, args.fixture_dir)


if __name__ == "__main__":
    main()
