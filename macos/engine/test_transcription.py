import tempfile
import unittest
from pathlib import Path
import wave
import numpy as np
from transcription import NoteDecoder,write_midi,resampled_blocks,vlq

def wav(path,rate,values):
    with wave.open(str(path),"wb") as f:
        f.setparams((1,2,rate,len(values),"NONE","not compressed"))
        f.writeframes(np.asarray(values,dtype="<i2").tobytes())

class Tests(unittest.TestCase):
    def test_resample_duration_tone_alias(self):
        with tempfile.TemporaryDirectory() as td:
            p=Path(td)/"a.wav"
            for rate in (8000,16000,22050,44100,48000,96000):
                wav(p,rate,16384*np.sin(2*np.pi*440*np.arange(rate)/rate))
                x=np.concatenate(list(resampled_blocks(p,22050)))
                self.assertEqual(len(x),22050)
                y=.5*np.sin(2*np.pi*440*np.arange(22050)/22050)
                self.assertLess(np.sum((x[100:-100]-y[100:-100])**2)/np.sum(y[100:-100]**2),.001)
            wav(p,48000,32760*np.sin(2*np.pi*18000*np.arange(48000)/48000))
            self.assertLess(np.mean(np.concatenate(list(resampled_blocks(p,22050)))[100:-100]**2),.001)
            with self.assertRaises(InterruptedError):list(resampled_blocks(p,22050,lambda:True))
    def test_polyphony_and_midi(self):
        d=NoteDecoder()
        for frame in range(31):
            n=np.zeros(88);o=np.zeros(88);c=np.zeros(264)
            if 2<=frame<=20:n[39]=.8;c[117]=.9
            if 8<=frame<=25:n[46]=.7;c[139]=.9
            if frame==2:o[39]=.9
            if frame==8:o[46]=.9
            d.accept(frame,n,o,c)
        notes=d.finish(1.)
        self.assertEqual([n.pitch for n in notes],[60,67])
        self.assertGreater(notes[0].end,notes[1].start)
        self.assertIn(33,notes[1].bends)
        with tempfile.TemporaryDirectory() as td:
            p=Path(td)/"a.mid"
            write_midi(notes,p,90.,"D# major")
            data=p.read_bytes()
            self.assertEqual(data[:14],b"MThd\x00\x00\x00\x06\x00\x00\x00\x01\x03\xc0")
            self.assertIn(bytes([255,89,2,253,0]),data)
            self.assertEqual(int.from_bytes(data[18:22],"big"),len(data)-22)
            self.assertEqual(data[-4:],bytes([0,255,47,0]))
            with self.assertRaises(ValueError):write_midi(notes,p)
        self.assertEqual(vlq(128),bytes([129,0]))
