import tempfile
import unittest
from pathlib import Path
import numpy as np
from transcription import Note,write_midi
from best_instrument import read_notes,excerpt,descriptor,similarity,label_score,identity

class BestTests(unittest.TestCase):
    def test_notes_excerpt_and_similarity(self):
        with tempfile.TemporaryDirectory() as td:
            p=Path(td)/"stem.mid"
            write_midi([Note(0,.5,60,80,()),Note(3.2,3.8,67,100,())],p,90)
            notes=read_notes(p,lambda:False)
            self.assertEqual([n.pitch for n in notes],[60,67])
            offset,clip=excerpt(notes,44100*5)
            self.assertEqual(offset,44100*3)
            self.assertEqual(clip[0].pitch,67)
            with self.assertRaises(InterruptedError):read_notes(p,lambda:True)
        t=np.arange(33075)/11025
        a=descriptor(np.sin(2*np.pi*220*t))
        b=descriptor(np.sin(2*np.pi*880*t))
        self.assertAlmostEqual(similarity(a,a),1.)
        self.assertGreater(similarity(a,a),similarity(a,b))
        with self.assertRaises(ValueError):descriptor(np.zeros(33075))
        self.assertGreater(label_score("piano","Grand Piano",[]),label_score("piano","Violin",[]))
        c={"font":"a.sf2","sha256":"a"*64,"preset":{"bank":0,"program":0}}
        self.assertEqual(identity(c),identity(dict(c,font="b.sf2")))
