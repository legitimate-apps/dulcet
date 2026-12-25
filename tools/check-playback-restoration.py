#!/usr/bin/env python3
"""Run real Apple controller restoration regressions with a built DulcetCore framework."""
import argparse
import shutil
from pathlib import Path
import subprocess
import tempfile
import uuid

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--framework-dir", type=Path, required=True)
args = parser.parse_args()
root = Path(__file__).resolve().parent.parent
package = root / "apple/DulcetKit"
subprocess.run(["swift", "build", "--package-path", str(package)], check=True)
build = Path(subprocess.check_output(
    ["swift", "build", "--package-path", str(package), "--show-bin-path"], text=True
).strip())
# SwiftPM's native and Xcode-backed build systems place modules and objects differently.
module_dir = build / "Modules" if (build / "Modules").is_dir() else build
objects = list((build / "DulcetKit.build").glob("*.o"))
if objects:
    dsp = build / "DulcetDSP.build"
    module_map = dsp / "module.modulemap"
    dsp_objects = list(dsp.glob("*.o"))
    if not dsp_objects:
        raise SystemExit("restoration check requires DulcetDSP objects")
    objects.extend(dsp_objects)
else:
    # Swift Build archives DulcetDSP.o with DulcetKit.o. The Clang module
    # map needed to import DulcetKit lives outside Products/Debug.
    module_map = build.parents[1] / "Intermediates.noindex/GeneratedModuleMaps/DulcetDSP.modulemap"
    archive = build / "libDulcetKit.a"
    if not archive.is_file():
        raise SystemExit("restoration check requires DulcetKit objects or its static archive")
    objects = [archive]
if not module_map.is_file():
    raise SystemExit(f"restoration check requires the DulcetDSP module map at {module_map}")
with tempfile.TemporaryDirectory(prefix="restoration-check-", dir=package / ".build") as temp:
    temp = Path(temp)
    subprocess.run(["clang", "-mmacosx-version-min=14.0", "-c",
                    str(root / "apple/DulcetAppleShared/SQLiteLoadExtensionUnsupported.c"),
                    "-o", str(temp / "sqlite.o")], check=True)
    subprocess.run([
        "swiftc", "-parse-as-library", "-target", "arm64-apple-macos14.0",
        "-I", str(module_dir), "-F", str(args.framework_dir.resolve()),
        "-Xcc", f"-fmodule-map-file={module_map}",
        "-framework", "DulcetCore", "-lsqlite3",
        str(root / "apple/DulcetAppleShared/DulcetCorePlayback.swift"),
        # Compile the controller's real download/cache collaborator, as the Apple app does.
        str(root / "apple/DulcetAppleShared/DulcetCoreDownloads.swift"),
        str(root / "apple/DulcetAppleShared/DulcetDownloadFreeSpace.swift"),
        str(root / "apple/DulcetAppleShared/DulcetCoreArtworkFetcher.swift"),
        str(root / "apple/DulcetAppleShared/DulcetCorePlaybackController.swift"),
        str(root / "tools/playback-restoration-check.swift"), str(temp / "sqlite.o"),
        *map(str, objects),
        "-o", str(temp / "check"),
    ], check=True)
    # An Xcode-backed SwiftPM resource accessor locates its bundle beside the executable.
    for resource in build.glob("DulcetKit_DulcetKit.*"):
        if resource.is_dir():
            shutil.copytree(resource, temp / resource.name)
    prefix = f"dulcet-restoration-check-{uuid.uuid4()}"
    assert prefix.startswith("dulcet-restoration-check-"), prefix
    # NativeSqliteDriver's macOS database directory. Everything this run creates begins with the
    # run's own fresh UUID prefix, so deriving the cleanup from that prefix cannot reach the app's
    # dulcet.db and cannot stop matching when the Swift renames its databases.
    #
    # It did stop matching. This loop used to delete a hardcoded `{prefix}-{count}.db` for counts
    # (0, 2, 3); when the control gained a coverage dimension the Swift began writing
    # `{prefix}-{count}-{coverage}.db` and every file leaked. MEASURED 2026-09-11 before this
    # change: 264 files across 54 run prefixes, and ZERO in the old naming -- which is the
    # positive control that the cleanup worked until the rename and has deleted nothing since.
    database_dir = Path.home() / "Library/Application Support/databases"
    failure = None
    try:
        subprocess.run([str(temp / "check"), prefix], check=True)
    except subprocess.CalledProcessError as error:
        failure = error
    finally:
        for path in sorted(database_dir.glob(f"{prefix}*")):
            path.unlink(missing_ok=True)
    if failure is not None:
        raise failure
    # A cleanup that silently stops matching is what produced those 264 files, so the run now
    # proves it removed its own databases rather than assuming the pattern still fits.
    leaked = sorted(path.name for path in database_dir.glob(f"{prefix}*"))
    if leaked:
        raise SystemExit(
            "restoration check left its synthetic databases behind, so its cleanup no longer "
            f"matches what the Swift writes: {leaked}"
        )
