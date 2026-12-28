#!/usr/bin/env python3

import argparse
import os
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET

from pathlib import Path


BINDGEN_VERSION = "0.69.5"

RUST_CONFIG_FILES = [
    "common/build.config.constants",
    "common/build.config.common",
    "common/bazel/constants.scl",
]


def log(message):
    print(message, file=sys.stderr)


def run_command(command, cwd=None, env=None):
    try:
        return subprocess.run(
            command,
            cwd=cwd,
            env=env,
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            check=False,
        )
    except OSError as exc:
        log(f"⚠️ Command failed: {command[0]}: {exc}")
        return None


def read_rust_version(root):
    checked = set()

    pattern = re.compile(
        r'(?m)^\s*(?:export\s+)?RUSTC_VERSION\s*(?:=|:)\s*'
        r'(?:"([^"]+)"|\'([^\']+)\'|([^\s,#]+))'
    )

    for relative_path in RUST_CONFIG_FILES:
        path = root / relative_path

        if not path.is_file():
            continue

        real_path = path.resolve()

        if real_path in checked:
            continue

        checked.add(real_path)

        try:
            content = real_path.read_text(encoding="utf-8")
        except OSError as exc:
            log(f"⚠️ Cannot read Rust config {path}: {exc}")
            continue

        match = pattern.search(content)

        if not match:
            continue

        version = next(
            (value for value in match.groups() if value),
            "",
        ).strip()

        if not version:
            continue

        core_match = re.match(r"^(\d+\.\d+\.\d+)", version)
        expected = core_match.group(1) if core_match else version

        log(f"✅ RUSTC_VERSION source: {path} -> {real_path}")
        log(f"ℹ️ Rust configured version: {version}")

        return version, expected, True

    log("ℹ️ RUSTC_VERSION not found; Rust disabled")
    return "", "", False


def get_rustc_version(binary):
    result = run_command([str(binary), "--version"])

    if not result or result.returncode != 0:
        return ""

    match = re.search(
        r"\brustc\s+(\d+\.\d+\.\d+(?:[-+][^\s]+)?)",
        result.stdout,
    )

    return match.group(1) if match else ""


def rust_version_matches(binary, expected):
    actual = get_rustc_version(binary)

    if not actual:
        return False

    actual_core = re.match(r"^(\d+\.\d+\.\d+)", actual)
    expected_core = re.match(r"^(\d+\.\d+\.\d+)", expected)

    if not actual_core or not expected_core:
        return False

    return actual_core.group(1) == expected_core.group(1)


def parse_manifest(workspace):
    result = run_command(
        ["repo", "manifest", "-r"],
        cwd=workspace,
    )

    if not result or result.returncode != 0:
        details = result.stderr.strip() if result else "repo command unavailable"
        raise RuntimeError(f"Failed to read repo manifest: {details}")

    try:
        tree = ET.fromstring(result.stdout)
    except ET.ParseError as exc:
        raise RuntimeError(f"Invalid repo manifest XML: {exc}")

    projects = []

    for element in tree.findall(".//project"):
        name = element.get("name", "").strip()
        path = element.get("path", name).strip()
        revision = element.get("revision", "").strip()

        if not name or not path:
            continue

        projects.append({
            "name": name,
            "path": path,
            "revision": revision,
            "linkfiles": [
                {
                    "src": item.get("src", "").strip(),
                    "dest": item.get("dest", "").strip(),
                }
                for item in element.findall("linkfile")
                if item.get("src") and item.get("dest")
            ],
        })

    log(f"✅ Manifest projects loaded: {len(projects)}")
    return projects


def classify_project(project):
    identity = (
        project["name"] + "/" + project["path"]
    ).lower().replace("\\", "/")

    if "clang-tools" in identity or "bindgen" in identity:
        return "bindgen"

    if "rust-toolchain" in identity:
        return "rustc"

    if re.search(r"(^|/)prebuilts/rust(?:/|$)", identity):
        return "rustc"

    if "kernel-build-tools" in identity:
        return "pahole-kernel"

    if "build-tools" in identity:
        return "pahole-build"

    if "pahole" in identity:
        return "pahole"

    return ""


def is_inside(path, parent):
    try:
        return os.path.commonpath(
            [str(path), str(parent)]
        ) == str(parent)
    except ValueError:
        return False


def get_project_roots(project, workspace):
    project_path = Path(project["path"])

    if project_path.is_absolute():
        return []

    base = (workspace / project_path).resolve()

    if not base.is_dir():
        log(f"⚠️ Manifest project directory missing: {project['path']}")
        return []

    roots = [base]

    for linkfile in project["linkfiles"]:
        dest = Path(linkfile["dest"])

        if dest.is_absolute():
            continue

        link_path = (workspace / dest).resolve()

        # A linkfile destination is valid only when it resolves
        # back into the project that declares the linkfile.
        if not is_inside(link_path, base):
            continue

        if link_path.exists() and link_path.is_dir():
            roots.append(link_path)

    unique = []
    seen = set()

    for path in roots:
        resolved = path.resolve()

        if resolved in seen:
            continue

        seen.add(resolved)
        unique.append(resolved)

    return unique


def find_executables(roots, executable_name):
    found = []
    found_realpaths = set()

    for root in roots:
        root = root.resolve()

        if not root.is_dir():
            continue

        visited = set()

        for current, directories, files in os.walk(
            root,
            topdown=True,
            followlinks=True,
        ):
            current_path = Path(current).resolve()

            if not is_inside(current_path, root):
                directories[:] = []
                continue

            if current_path in visited:
                directories[:] = []
                continue

            visited.add(current_path)

            valid_directories = []

            for directory in directories:
                candidate = Path(current) / directory

                try:
                    resolved = candidate.resolve()
                except OSError:
                    continue

                if (
                    resolved.is_dir()
                    and is_inside(resolved, root)
                    and resolved not in visited
                ):
                    valid_directories.append(directory)

            directories[:] = valid_directories

            if executable_name not in files:
                continue

            candidate = Path(current) / executable_name

            if not candidate.is_file() or not os.access(candidate, os.X_OK):
                continue

            resolved = candidate.resolve()

            if resolved in found_realpaths:
                continue

            found_realpaths.add(resolved)
            found.append(candidate)

    return found


def find_manifest_tools(projects, workspace, tool):
    candidates = []

    for project in projects:
        category = classify_project(project)

        if tool == "pahole":
            if category == "pahole-kernel":
                priority = 0
            elif category == "pahole-build":
                priority = 1
            elif category == "pahole":
                priority = 2
            else:
                continue
        elif category == tool:
            priority = 0
        else:
            continue

        candidates.append((priority, project))

    candidates.sort(
        key=lambda item: (
            item[0],
            item[1]["path"],
            item[1]["name"],
        )
    )

    for _, project in candidates:
        roots = get_project_roots(project, workspace)

        if not roots:
            continue

        binaries = find_executables(roots, tool)

        for binary in binaries:
            log(
                f"✅ {tool} found in manifest project: "
                f"{project['name']} ({project['path']})"
            )
            log(f"   Binary: {binary}")
            return str(binary)

    return ""


def find_rustc(projects, workspace, expected):
    candidates = []

    for project in projects:
        if classify_project(project) != "rustc":
            continue

        candidates.append(project)

    candidates.sort(
        key=lambda item: (
            0 if "rust-toolchain" in (
                item["name"] + "/" + item["path"]
            ).lower() else 1,
            item["path"],
        )
    )

    for project in candidates:
        roots = get_project_roots(project, workspace)

        for binary in find_executables(roots, "rustc"):
            if not rust_version_matches(binary, expected):
                actual = get_rustc_version(binary)
                log(
                    f"⚠️ Rust version mismatch: {binary} "
                    f"(actual: {actual}, expected: {expected})"
                )
                continue

            log(
                f"✅ rustc found in manifest project: "
                f"{project['name']} ({project['path']})"
            )
            return str(binary)

    return ""


def install_bindgen(rustc):
    cargo = shutil.which("cargo")

    if not cargo:
        raise RuntimeError(
            "Rust is enabled, but bindgen was not found in the manifest "
            "or PATH, and cargo is unavailable."
        )

    install_root = Path(
        os.environ.get("RUNNER_TEMP", "/tmp")
    ) / "kernel-toolchain-cargo"

    env = os.environ.copy()

    if rustc:
        env["RUSTC"] = str(rustc)
        env["PATH"] = (
            str(Path(rustc).parent)
            + os.pathsep
            + env.get("PATH", "")
        )

    log(f"ℹ️ Installing bindgen-cli {BINDGEN_VERSION}...")

    result = run_command(
        [
            cargo,
            "install",
            "bindgen-cli",
            "--version",
            BINDGEN_VERSION,
            "--locked",
            "--root",
            str(install_root),
        ],
        env=env,
    )

    if not result or result.returncode != 0:
        details = result.stderr.strip() if result else "cargo unavailable"
        raise RuntimeError(f"Failed to install bindgen-cli: {details}")

    binary = install_root / "bin" / "bindgen"

    if not binary.is_file() or not os.access(binary, os.X_OK):
        raise RuntimeError(
            f"bindgen installation completed but binary is missing: {binary}"
        )

    return str(binary)


def write_environment(output, values):
    output.parent.mkdir(parents=True, exist_ok=True)

    with output.open("w", encoding="utf-8", newline="\n") as file:
        for key, value in values.items():
            value = str(value)

            if "\n" in value or "\r" in value:
                raise RuntimeError(
                    f"Invalid newline in environment variable: {key}"
                )

            file.write(f"{key}={value}\n")

    log(f"✅ Toolchain environment written: {output}")


def main():
    parser = argparse.ArgumentParser(
        description="Detect kernel toolchains from repo manifest."
    )

    parser.add_argument(
        "--root",
        required=True,
        help="Path to kernel_platform",
    )

    parser.add_argument(
        "--output",
        required=True,
        help="Output environment file",
    )

    args = parser.parse_args()

    root = Path(args.root).resolve()
    workspace = root.parent
    output = Path(args.output).resolve()

    if not root.is_dir():
        raise RuntimeError(f"Kernel platform directory not found: {root}")

    if output.exists():
        output.unlink()

    log(f"ℹ️ Kernel platform: {root}")
    log(f"ℹ️ Repo workspace: {workspace}")

    rust_version, expected_rust, enable_rust = read_rust_version(root)

    projects = parse_manifest(workspace)

    pahole_bin = (
        find_manifest_tools(projects, workspace, "pahole")
        or shutil.which("pahole")
        or ""
    )

    if pahole_bin:
        log(f"✅ PAHOLE_BIN: {pahole_bin}")
    else:
        log("⚠️ pahole not found")

    bindgen_bin = ""
    rustc_bin = ""

    if enable_rust:
        rustc_bin = find_rustc(
            projects,
            workspace,
            expected_rust,
        )

        if not rustc_bin:
            path_rustc = shutil.which("rustc")

            if path_rustc and rust_version_matches(
                path_rustc,
                expected_rust,
            ):
                rustc_bin = path_rustc

        if not rustc_bin:
            raise RuntimeError(
                f"Rust is enabled, but no matching rustc was found. "
                f"Expected version: {expected_rust}"
            )

        actual_rust = get_rustc_version(rustc_bin)

        log(f"✅ RUSTC_BIN: {rustc_bin}")
        log(f"✅ Rust compiler version: {actual_rust}")

        bindgen_bin = (
            find_manifest_tools(projects, workspace, "bindgen")
            or shutil.which("bindgen")
            or ""
        )

        if not bindgen_bin:
            bindgen_bin = install_bindgen(rustc_bin)

        log(f"✅ BINDGEN_BIN: {bindgen_bin}")

    else:
        log("ℹ️ Rust disabled; skipping rustc and bindgen detection")

    values = {
        "ENABLE_RUST": "true" if enable_rust else "false",
        "RUSTC_VERSION": rust_version,
        "RUSTC_DIR_VERSION": expected_rust,
        "RUSTC_BIN": rustc_bin,
        "BINDGEN_BIN": bindgen_bin,
        "PAHOLE_BIN": pahole_bin,
    }

    write_environment(output, values)


if __name__ == "__main__":
    try:
        main()
    except Exception as exc:
        log(f"❌ {exc}")
        sys.exit(1)