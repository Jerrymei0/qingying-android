"""Download verified, project-local Android build tools. Windows x64 only."""
from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[1]
TOOLS = ROOT / ".android-tools"
DOWNLOADS = TOOLS / "downloads"
SDK = TOOLS / "sdk"
GRADLE_VERSION = "8.13"
REPOSITORY = "https://dl.google.com/android/repository/repository2-3.xml"
CREATE_NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0)


def inside(path: Path) -> Path:
    resolved = path.resolve()
    if not resolved.is_relative_to(TOOLS.resolve()):
        raise RuntimeError(f"Tool path outside project tool root: {resolved}")
    return resolved


def download(url: str, destination: Path, digest: str | None = None, algorithm="sha256"):
    inside(destination)
    if urllib.parse.urlparse(url).scheme != "https":
        raise RuntimeError("Tool downloads must use HTTPS")
    destination.parent.mkdir(parents=True, exist_ok=True)
    if destination.exists() and (not digest or file_hash(destination, algorithm) == digest):
        return destination
    print(f"Downloading {destination.name}", flush=True)
    temporary = destination.with_suffix(destination.suffix + ".partial")
    request = urllib.request.Request(url, headers={"User-Agent": "Qingying-Android-Build/0.1"})
    with urllib.request.urlopen(request, timeout=90) as response, temporary.open("wb") as target:
        if urllib.parse.urlparse(response.geturl()).scheme != "https":
            raise RuntimeError("Refusing a non-HTTPS tool download redirect")
        expected_size = int(response.headers.get("Content-Length", "0"))
        shutil.copyfileobj(response, target, length=1024 * 1024)
    if expected_size and temporary.stat().st_size != expected_size:
        raise RuntimeError(f"Incomplete download: {destination.name}")
    if digest and file_hash(temporary, algorithm) != digest:
        raise RuntimeError(f"Checksum mismatch: {destination.name}")
    os.replace(temporary, destination)
    print(f"Verified {destination.name} ({destination.stat().st_size // 1024 // 1024} MiB)", flush=True)
    return destination


def file_hash(path: Path, algorithm="sha256") -> str:
    with path.open("rb") as source:
        return hashlib.file_digest(source, algorithm).hexdigest()


def extract(archive: Path, destination: Path, marker: str):
    inside(destination)
    if (destination / marker).exists():
        return
    if destination.exists() and any(destination.iterdir()):
        raise RuntimeError(f"Refusing to replace a nonempty tool installation: {destination}")
    with tempfile.TemporaryDirectory(prefix="extract-", dir=TOOLS) as temporary:
        stage = inside(Path(temporary))
        with zipfile.ZipFile(archive) as package:
            for member in package.infolist():
                member_path = (stage / member.filename).resolve()
                if not member_path.is_relative_to(stage) or ".." in Path(member.filename).parts:
                    raise RuntimeError("Unsafe archive member")
            package.extractall(stage)
        # Markers can include a relative folder, e.g. bin/java.exe.
        candidates = [stage] + [p for p in stage.iterdir() if p.is_dir()]
        source = next((p for p in candidates if (p / marker).is_file()), None)
        if source is None:
            raise RuntimeError(f"Expected tool marker not found: {marker}")
        destination.parent.mkdir(parents=True, exist_ok=True)
        if destination.exists():
            inside(destination)
            destination.rmdir()
        shutil.move(str(inside(source)), str(inside(destination)))


def sdk_package(repository, package_name: str):
    package = next(node for node in repository
                   if node.tag.endswith("remotePackage") and node.attrib["path"] == package_name)
    archives = package.find("archives")
    archive = next(a for a in archives if a.findtext("host-os") in (None, "windows"))
    complete = archive.find("complete")
    checksum = complete.find("checksum")
    return "https://dl.google.com/android/repository/" + complete.findtext("url"), checksum.text, checksum.attrib["type"]


def install():
    TOOLS.mkdir(exist_ok=True)
    DOWNLOADS.mkdir(exist_ok=True)
    metadata = download(REPOSITORY, DOWNLOADS / "repository.xml")
    repository = ET.parse(metadata).getroot()
    jdk_metadata = download("https://api.adoptium.net/v3/assets/latest/17/hotspot?architecture=x64&image_type=jdk&os=windows&vendor=eclipse", DOWNLOADS / "jdk.json")
    jdk = json.loads(jdk_metadata.read_text(encoding="utf-8"))[0]["binary"]["package"]
    gradle_checksum = download(f"https://services.gradle.org/distributions/gradle-{GRADLE_VERSION}-bin.zip.sha256", DOWNLOADS / "gradle.sha256").read_text().strip()
    packages = [
        (jdk["link"], DOWNLOADS / "jdk.zip", jdk["checksum"], "sha256", TOOLS / "jdk", "bin/java.exe"),
        (f"https://services.gradle.org/distributions/gradle-{GRADLE_VERSION}-bin.zip", DOWNLOADS / "gradle.zip", gradle_checksum, "sha256", TOOLS / "gradle", "bin/gradle.bat"),
    ]
    for package_name, destination, marker in [
        ("cmdline-tools;latest", SDK / "cmdline-tools/latest", "bin/sdkmanager.bat"),
        ("platforms;android-36", SDK / "platforms/android-36", "android.jar"),
        ("build-tools;36.0.0", SDK / "build-tools/36.0.0", "aapt.exe"),
        ("platform-tools", SDK / "platform-tools", "adb.exe"),
    ]:
        url, digest, algorithm = sdk_package(repository, package_name)
        packages.append((url, DOWNLOADS / url.rsplit("/", 1)[1], digest, algorithm, destination, marker))
    with ThreadPoolExecutor(max_workers=3) as executor:
        futures = [executor.submit(download, url, archive, digest, algorithm)
                   for url, archive, digest, algorithm, destination, marker in packages
                   if not (destination / marker).exists()]
        for future in futures:
            future.result()
    for url, archive, digest, algorithm, destination, marker in packages:
        extract(archive, destination, marker)
    # The user requested a local Android build environment. Retain the official
    # SDK license and its accepted digest alongside this isolated installation.
    license_text = next(node.text.strip() for node in repository if node.tag.endswith("license")
                        and node.attrib.get("id") == "android-sdk-license")
    (SDK / "licenses").mkdir(exist_ok=True)
    accepted = hashlib.sha1(license_text.encode()).hexdigest()
    (SDK / "licenses/android-sdk-license").write_text(accepted + "\n", encoding="utf-8")
    (TOOLS / "ANDROID-SDK-LICENSE.txt").write_text(license_text + "\n", encoding="utf-8")
    (TOOLS / "tool-sources.json").write_text(json.dumps([
        {"url": url, "checksum": digest, "algorithm": algorithm,
         "destination": str(destination.relative_to(ROOT))}
        for url, archive, digest, algorithm, destination, marker in packages
    ], indent=2) + "\n", encoding="utf-8")
    print("Project-local JDK, Gradle and Android SDK are ready.", flush=True)


def main():
    if os.name != "nt":
        raise SystemExit("This bootstrap targets Windows x64.")
    install()


if __name__ == "__main__":
    main()
