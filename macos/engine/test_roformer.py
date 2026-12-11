import tempfile
import unittest
import wave
from pathlib import Path
import numpy as np
from roformer import Spec,Spectral,SW_STEMS,relative,separate,verify_sw

class FixtureEngine:
    stems=SW_STEMS
    samples=4096
    def waveforms(self,audio):
        z=self.dsp.encode(audio)
        for m in self.masks(z):yield self.dsp.reconstruct(z,m)
    def __init__(self):
        self.dsp=Spectral(Spec(4096,512,2048,False,False))
        self.calls=0
    def masks(self,spectral):
        self.calls+=1
        mask=np.zeros_like(spectral)
        mask[...,::2]=1
        return [mask]*6

class Tests(unittest.TestCase):
    def test_stft_layout_and_roundtrip(self):
        for normalized in (False,True):
            s=Spec(4096,512,2048,normalized,False)
            dsp=Spectral(s)
            audio=np.random.default_rng(42).normal(0,.1,(2,s.samples)).astype(np.float32)
            z=dsp.encode(audio)
            self.assertEqual(z.shape,s.shape)
            # Independent first-frame direct DFT at frequency 13, left/right channels.
            for c in (0,1):
                frame=np.pad(audio[c],(1024,1024),mode="reflect")[:2048]*dsp.window
                v=np.sum(frame*np.exp(-2j*np.pi*13*np.arange(2048)/2048))
                if normalized:v/=np.sqrt(2048)
                np.testing.assert_allclose(z[0,0,4*13+2*c:4*13+2*c+2],[v.real,v.imag],atol=1e-5)
            m=np.zeros_like(z);m[...,::2]=1
            self.assertLess(relative(dsp.reconstruct(z,m),audio),1e-6)
    def test_batched_fft_matches_baseline(self):
        rng=np.random.default_rng(12)
        for samples in (4096,176400,441000):
            for normalized,zero_dc in ((False,True),(True,False)):
                spec=Spec(samples,512,2048,normalized,zero_dc)
                baseline=Spectral(spec);bounded=Spectral(spec,64)
                audio=rng.normal(0,.1,(2,samples)).astype(np.float32)
                a=baseline.encode(audio);b=bounded.encode(audio)
                np.testing.assert_array_equal(a,b)
                mask=rng.normal(0,.3,a.shape).astype(np.float32)
                np.testing.assert_array_equal(baseline.reconstruct(a,mask),bounded.reconstruct(b,mask))
    def test_overlap_lengths_and_cancellation(self):
        with tempfile.TemporaryDirectory() as td:
            root=Path(td);src=root/"input.wav"
            frames=10301
            audio=np.random.default_rng(3).integers(-12000,12000,(frames,2),dtype=np.int16)
            with wave.open(str(src),"wb") as f:
                f.setparams((2,2,44100,frames,"NONE","not compressed"))
                f.writeframes(audio.astype("<i2").tobytes())
            engine=FixtureEngine();events=[]
            output=root/"out"
            separate(engine,src,output,progress=lambda *a:events.append(a))
            self.assertGreater(engine.calls,1)
            self.assertEqual(events[-1][:2],(frames,frames))
            for stem in SW_STEMS:
                with wave.open(str(output/(stem+".wav")),"rb") as f:
                    self.assertEqual(f.getnframes(),frames)
                    got=np.frombuffer(f.readframes(frames),dtype="<i2").reshape(-1,2)
                    self.assertLessEqual(np.max(np.abs(got.astype(int)-audio.astype(int))),1)
            cancelled=root/"cancelled"
            with self.assertRaises(InterruptedError):
                separate(engine,src,cancelled,cancelled=lambda:True)
            self.assertFalse(cancelled.exists())
    def test_reject_unpinned_manifest(self):
        with tempfile.TemporaryDirectory() as td:
            p=Path(td);(p/"manifest.json").write_text("{}")
            with self.assertRaisesRegex(ValueError,"Unapproved"):verify_sw(p)

if __name__=="__main__":unittest.main()
