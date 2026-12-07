import importlib.util
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

spec = importlib.util.spec_from_file_location('evidence', Path(__file__).with_name('regression-evidence.py'))
e = importlib.util.module_from_spec(spec)
spec.loader.exec_module(e)

class EvidenceTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.expected = {'p.C#a', 'p.C#b'}

    def report(self, entries):
        suite = ET.Element('testsuite')
        for key, state in entries:
            cls, name = key.split('#')
            case = ET.SubElement(suite, 'testcase', classname=cls, name=name)
            if state:
                ET.SubElement(case, state)
        ET.ElementTree(suite).write(self.root / 'results.xml')
        return e.verify(self.root, self.expected)

    def test_exact_pass(self):
        self.assertEqual(self.report([('p.C#a', None), ('p.C#b', None)])['status'], 'PASS')

    def test_missing(self):
        self.assertEqual(self.report([('p.C#a', None)])['missing'], ['p.C#b'])

    def test_skipped_failed_error(self):
        for state in ('skipped', 'failure', 'error'):
            with self.subTest(state=state):
                self.assertEqual(self.report([('p.C#a', state), ('p.C#b', None)])['status'], 'FAIL')

    def test_duplicate(self):
        self.assertEqual(self.report([('p.C#a', None), ('p.C#a', None), ('p.C#b', None)])['duplicate'], ['p.C#a'])

    def test_unexpected(self):
        self.assertEqual(self.report([('p.C#a', None), ('p.C#b', None), ('p.C#c', None)])['unexpected'], ['p.C#c'])

    def test_no_xml(self):
        self.assertEqual(e.verify(self.root, self.expected)['status'], 'FAIL')

    def test_malformed_xml(self):
        (self.root / 'bad.xml').write_text('<testsuite>')
        with self.assertRaises(ET.ParseError):
            e.verify(self.root, self.expected)

    def test_group_partition(self):
        cases = self.expected | e.FIXTURE_TESTS | {c + '#run' for c in e.ISOLATED}
        groups = [e.expected_for(g, cases) for g in ['regression-results', *e.ISOLATED, *e.FIXTURE_TESTS]]
        self.assertEqual(set.union(*groups), cases)
        self.assertEqual(sum(map(len, groups)), len(cases))
        with self.assertRaises(ValueError):
            e.expected_for('unknown', cases)

    def test_inventory(self):
        cases = self.expected | e.FIXTURE_TESTS | {c + '#run' for c in e.ISOLATED}
        classes = {}
        for key in cases:
            full, method = key.split('#')
            classes.setdefault(full, []).append(method)
        for full, methods in classes.items():
            pkg, cls = full.rsplit('.', 1)
            (self.root / (cls + '.kt')).write_text('package ' + pkg + '\nclass ' + cls + ' {\n' + '\n'.join('@Test fun ' + m + '() {}' for m in methods) + '\n}\n')
        self.assertEqual(e.inventory(self.root), cases)
        (self.root / 'Broken.kt').write_text('package p\nclass Broken {\n@Test\nval wrong = 0\n}\n')
        with self.assertRaises(ValueError):
            e.inventory(self.root)

if __name__ == '__main__':
    unittest.main()
