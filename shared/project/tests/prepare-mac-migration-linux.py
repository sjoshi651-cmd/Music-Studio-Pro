"""Build the actual Mac legacy migration with the existing Linux PCM/OpenSSL adapters."""
import subprocess,sys
from pathlib import Path
root=Path(sys.argv[1])
subprocess.run([sys.executable,".github/scripts/prepare-build11-stage4-linux.py",str(root)],check=True)
core=Path("macos/Sources/StudioCore")
for name in ("PortableProjectManifest.swift","PortableBlobStaging.swift","MacLegacyMigration.swift","MacPortableImport.swift","ProjectCloudOwner.swift","PortableProjectArchive.swift","ProjectEditingState.swift","MusicTempoAnalysis.swift"):
    (root/name).write_text((core/name).read_text())
s=(core/"StudioStore.swift").read_text()
(root/"SongProject.swift").write_text("import Foundation\n"+s[s.index("public struct SongProject"):s.index("public struct AudioInfo")])
# Test the actual persistence implementation as well as the migration adapters.
# The native AVAudioFile dependency is replaced only by the existing Linux WAV
# frame validator. All ProjectStore methods and RecoverableIndex are real.
(root/"ProjectStore.swift").write_text("import Foundation\n"
    "public struct AudioInfo { public init(url: URL) throws { _ = try PCMFinalMixer.frames(url) } }\n"
    +s[s.index("public final class ProjectStore"):s.index("public struct InstalledSoundFont")])
(root/"main.swift").write_text(Path("shared/project/tests/MacMigrationMain.swift").read_text())
