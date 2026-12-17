#!/usr/bin/env python3
"""Generate the same native XCTest from the shared portable migration fixture.
Refuse to overwrite an existing file; caller removes only the file it created.
No model downloads, cloud requests or runner allocation.
"""
from pathlib import Path
import sys

root = Path(__file__).resolve().parents[2]
source = (root / "shared/project/tests/MacMigrationMain.swift").read_text()
source = source.replace("import Foundation\n", "", 1)
old = 'let fm=FileManager.default,workspace=URL(fileURLWithPath:CommandLine.arguments[1]).resolvingSymlinksInPath()'
assert source.count(old) == 1
source = source.replace(old, 'let fm=FileManager.default,workspace=FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString).resolvingSymlinksInPath()\ntry fm.createDirectory(at:workspace,withIntermediateDirectories:true)\ndefer { try? fm.removeItem(at:workspace) }')
source = source.replace("actual stores with Linux PCM and SHA adapters", "actual native stores on Darwin ARM64").replace("native indexes on Linux adapters", "native indexes on Darwin ARM64")
out = Path(sys.argv[1])
with out.open("x", encoding="utf-8") as f:
    f.write("import Foundation\nimport XCTest\n@testable import StudioCore\nfinal class CrossPlatformNativeMigrationTests: XCTestCase {\nfunc testNativeMigration() throws {\n" + source + "\n}\n}\n")
