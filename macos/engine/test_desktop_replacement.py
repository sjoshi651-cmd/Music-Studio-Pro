import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
import wave
from desktop_replacement import run
import desktop_replacement as worker
from test_soundfont import fixture

class ReplacementWorkerTests(unittest.TestCase):
    def test_catalog_preview_cancel(self):
        with tempfile.TemporaryDirectory() as td:
            root=Path(td)
            fonts=root/"fonts";fonts.mkdir()
            sf=fonts/"normal.sf2";fixture(sf,b"Regular")
            project=root/"project"
            source=project/"AIJobs/test/piano.wav";source.parent.mkdir(parents=True)
            with wave.open(str(source),"wb") as f:
                f.setparams((2,2,44100,10,"NONE","not compressed"));f.writeframes(bytes(40))
            midi=project/"AnalysisJobs/test/stem.mid";midi.parent.mkdir(parents=True);midi.touch()
            job=project/"ReplacementJobs/test";job.mkdir(parents=True)
            config={"project":str(project),"font":str(sf),"font_root":str(fonts),"mode":"catalog"}
            with patch.object(worker.platform,"machine",return_value="arm64"),patch.object(worker.sys,"version_info",(3,11)):
                run(config,job)
                self.assertEqual(json.loads((job/"result.json").read_text())["presets"],[{"name":"Piano","bank":0,"program":0}])
                config.update(mode="render",source=str(source.relative_to(project)),midi=str(midi.relative_to(project)),bank=0,program=0,helper="fixture")
                with patch.object(worker,"render") as render:
                    run(config,job)
                    render.assert_called_once()
                    self.assertEqual(json.loads((job/"result.json").read_text())["frames"],10)
                (job/"cancel").touch()
                with self.assertRaises(InterruptedError):run(config,job)
