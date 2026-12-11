import tempfile
import unittest
from pathlib import Path
import wave
import numpy as np
from drumsep import DrumSpectral,W,N,H,F,B
from roformer import SW_STEMS,relative
from refinement import residual,refine

def write(path,pcm):
    with wave.open(str(path),"wb") as f:
        f.setparams((2,2,44100,len(pcm),"NONE","not compressed"))
        f.writeframes(np.asarray(pcm,dtype="<i2").tobytes())

def read(path):
    with wave.open(str(path),"rb") as f:
        return np.frombuffer(f.readframes(f.getnframes()),dtype="<i2").reshape(-1,2)

class HalfEngine:
    samples=4096
    target="wind"
    stems=("wind",)
    def waveforms(self,audio):
        yield audio*.5

class Tests(unittest.TestCase):
    def test_drum_spectral(self):
        s=DrumSpectral()
        t=np.arange(W)/44100
        a=np.stack((.2*np.sin(2*np.pi*440*t),.2*np.sin(2*np.pi*330*t))).astype(np.float32)
        z=s.encode(a)
        self.assertEqual(z.shape,(1,4,B,F))
        # Direct DFT at one bin, independently compute reflected original sample indices.
        idx=np.arange(N)-1536
        frame=a[0,np.abs(idx)]*(.5-.5*np.cos(2*np.pi*np.arange(N)/N))
        v=np.sum(frame*np.exp(-2j*np.pi*13*np.arange(N)/N))/64
        np.testing.assert_allclose(z[0,:2,13,0],[v.real,v.imag],atol=1e-6)
        self.assertLess(relative(s.decode(z[0])[:,4096:-4096],a[:,4096:-4096]),.001)
    def test_refinement_exact_residual(self):
        with tempfile.TemporaryDirectory() as td:
            root=Path(td)
            pcm=np.random.default_rng(4).integers(-8000,8000,(9001,2),dtype=np.int16)
            base={n:root/(n+".wav") for n in SW_STEMS}
            for p in base.values():write(p,pcm)
            plan=refine(base,["wind"],lambda target:HalfEngine(),root/"refined")
            self.assertNotIn("other",plan.active)
            self.assertEqual(plan.preserved,base)
            self.assertEqual(len(plan.active),7)
            np.testing.assert_array_equal(read(plan.active["wind"]).astype(int)+read(plan.active["other_residual"]).astype(int),pcm)
            bad=root/"bad"
            with self.assertRaises(InterruptedError):
                refine(base,["wind"],lambda target:HalfEngine(),bad,cancelled=lambda:True)
            self.assertFalse(bad.exists())
            self.assertTrue(all(p.is_file() for p in base.values()))
    def test_residual_overflow(self):
        with tempfile.TemporaryDirectory() as td:
            root=Path(td);p=root/"parent.wav";c=root/"child.wav";o=root/"out.wav"
            write(p,np.full((12,2),32767));write(c,np.full((12,2),-32768))
            with self.assertRaisesRegex(ValueError,"Residual exceeds"):residual(p,[c],o)
            self.assertFalse(o.exists());self.assertTrue(p.exists());self.assertTrue(c.exists())
