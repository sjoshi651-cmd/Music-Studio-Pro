import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
import desktop_transcription as worker

class DesktopTests(unittest.TestCase):
    def test_protocol(self):
        with tempfile.TemporaryDirectory() as td:
            p=Path(td)
            source=p/"AIJobs/original/stems/piano.wav"
            source.parent.mkdir(parents=True);source.touch()
            config={"project":str(p),"source":str(source.relative_to(p)),"assets":str(p),"original_apk":"fixture.apk","bpm":90,"key":"C major","mode":"midi"}
            job=p/"AnalysisJobs/midi";job.mkdir(parents=True)
            with patch.object(worker.platform,"machine",return_value="arm64"),patch.object(worker.sys,"version_info",(3,11)),patch.object(worker,"verify_assets",return_value={"nmp.onnx":p/"fixture.onnx"}),patch.object(worker,"transcribe",return_value=[]),patch.object(worker,"write_midi") as writer:
                worker.run(config,job)
                writer.assert_called_once()
                self.assertEqual(json.loads((job/"result.json").read_text()),{"noteCount":0,"bpm":90,"key":"C major"})
                self.assertEqual(json.loads((job/"progress.json").read_text())["stage"],"Complete")
            config["mode"]="identify"
            job=p/"AnalysisJobs/id";job.mkdir()
            with patch.object(worker.platform,"machine",return_value="arm64"),patch.object(worker.sys,"version_info",(3,11)),patch.object(worker,"verify_assets",return_value={}),patch.object(worker,"identify",return_value=([],{"test":{}})):
                worker.run(config,job)
                self.assertEqual(json.loads((job/"result.json").read_text()),{"hits":[],"models":{"test":{}}})
                (job/"cancel").touch()
                with self.assertRaises(InterruptedError):worker.run(config,job)
                config["source"]="../outside.wav"
                with self.assertRaises(ValueError):worker.run(config,job)

    def test_original_identification_scope(self):
        with tempfile.TemporaryDirectory() as td:
            p=Path(td).resolve()
            job=p/"AnalysisJobs/original";job.mkdir(parents=True)
            source=job/"input.wav";source.touch()
            config={"project":str(p),"source":str(source.relative_to(p)),"assets":str(p),"original_apk":"fixture.apk","mode":"identify-original"}
            with patch.object(worker.platform,"machine",return_value="arm64"),patch.object(worker.sys,"version_info",(3,11)),patch.object(worker,"verify_assets",return_value={}),patch.object(worker,"identify",return_value=([],{"test":{}})) as classifier:
                worker.run(config,job)
                self.assertEqual(classifier.call_args.args[0],source)
                self.assertEqual(json.loads((job/"result.json").read_text()),{"hits":[],"models":{"test":{}}})
                other=p/"AnalysisJobs/other/input.wav";other.parent.mkdir();other.touch()
                config["source"]=str(other.relative_to(p))
                with self.assertRaises(ValueError):worker.run(config,job)
                config["source"]=str(source.relative_to(p));config["mode"]="midi"
                with self.assertRaises(ValueError):worker.run(config,job)
                config["mode"]="identify-original";(job/"cancel").touch()
                with self.assertRaises(InterruptedError):worker.run(config,job)
