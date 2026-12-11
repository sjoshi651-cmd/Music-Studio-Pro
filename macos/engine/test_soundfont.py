import struct
import tempfile
import unittest
from pathlib import Path
from soundfont import inspect, ReservedRegistry

def chunk(tag,body):
    return tag+struct.pack("<I",len(body))+body+(b"\0" if len(body)%2 else b"")

def fixture(path,name):
    def preset(n,p,b):return struct.pack("<20sHH14x",n,p,b)
    body=b"sfbk"+chunk(b"LIST",b"INFO"+chunk(b"INAM",name))+chunk(b"LIST",b"pdta"+chunk(b"phdr",preset(b"Piano",0,0)+preset(b"Drums",0,128)+preset(b"EOP",0,0)))
    path.write_bytes(chunk(b"RIFF",body))

class SoundFontTests(unittest.TestCase):
    def test_presets_and_reserved_identity(self):
        with tempfile.TemporaryDirectory() as td:
            root=Path(td);registry=root/"reserved.json"
            a=root/"regular.sf2";fixture(a,b"Regular")
            self.assertEqual([(x.bank,x.program) for x in ReservedRegistry(registry).presets(a)],[(0,0)])
            b=root/"SSCANINDIA-copy.sf2";fixture(b,b"Other")
            self.assertEqual(ReservedRegistry(registry).presets(b),[])
            renamed=root/"renamed.sf2";b.rename(renamed)
            self.assertEqual(ReservedRegistry(registry).presets(renamed),[])
            c=root/"uuid.sf2";fixture(c,b"SSCAN INDIA")
            self.assertEqual(ReservedRegistry(registry).presets(c),[])
            a.write_bytes(a.read_bytes()[:-1])
            with self.assertRaises(ValueError):inspect(a)
