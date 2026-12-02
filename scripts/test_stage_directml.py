#!/usr/bin/env python3
"""Exercise the actual staging code using only a compiler and temporary local ZIPs."""
import hashlib
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from zipfile import ZipFile

SCRIPT = Path(__file__).resolve().with_name('StageDirectML.java')
DLL = 'runtimes/win-x64/native/onnxruntime.dll'
PROVIDER = 'runtimes/win-x64/native/onnxruntime_providers_shared.dll'
JNI = 'ai/onnxruntime/native/win-x64/onnxruntime4j_jni.dll'


class DirectMLStagingTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.compiled = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.compiled.cleanup)
        subprocess.run(['javac', '-d', cls.compiled.name, SCRIPT], check=True, timeout=40)

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.archive = self.root / 'archive.nupkg'
        self.jar = self.root / 'jni.jar'
        self.output = self.root / 'output'
        self.output.mkdir()
        self.snapshot = {'onnxruntime.dll': b'old runtime', 'onnxruntime4j_jni.dll': b'old JNI',
                         'onnxruntime_providers_shared.dll': b'old provider', 'LICENSE-onnxruntime.txt': b'old license'}
        for name, contents in self.snapshot.items():
            (self.output / name).write_bytes(contents)
        self.write_archive([(DLL, b'runtime'), (PROVIDER, b'provider'), ('LICENSE', b'license')])
        with ZipFile(self.jar, 'w') as zip_file:
            zip_file.writestr(JNI, b'jni')

    def write_archive(self, entries):
        with ZipFile(self.archive, 'w') as zip_file:
            for name, data in entries:
                zip_file.writestr(name, data)

    def stage(self, expected=None, offline=False):
        if expected is None:
            expected = hashlib.sha256(self.archive.read_bytes()).hexdigest()
        return subprocess.run(['java', '-cp', self.compiled.name, 'StageDirectML', self.archive.as_uri(),
                               expected, self.jar, self.output, *(['--offline'] if offline else [])],
                              capture_output=True, text=True, timeout=25)

    def assert_output(self, expected):
        self.assertEqual({entry.name: entry.read_bytes() for entry in self.output.iterdir()}, expected)
        self.assertFalse(list(self.root.glob('.directml-*')))
        self.assertFalse(self.output.with_suffix('.previous').exists())

    def test_verified_complete_copy_replaces_old_copy(self):
        result = self.stage()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assert_output({'onnxruntime.dll': b'runtime', 'onnxruntime4j_jni.dll': b'jni',
                            'onnxruntime_providers_shared.dll': b'provider', 'LICENSE-onnxruntime.txt': b'license'})

    def test_bad_digest_keeps_usable_copy_after_interrupted_swap(self):
        shutil.move(self.output, self.output.with_suffix('.previous'))
        result = self.stage('0' * 64)
        self.assertIn('checksum mismatch', result.stderr)
        self.assertNotEqual(result.returncode, 0)
        self.assert_output(self.snapshot)

    def test_offline_reverifies_cache_and_never_opens_the_source(self):
        digest = hashlib.sha256(self.archive.read_bytes()).hexdigest()
        miss = self.stage(digest, offline=True)
        self.assertNotEqual(miss.returncode, 0)
        self.assertIn('offline cache', miss.stderr)
        self.assert_output(self.snapshot)
        seeded = self.stage(digest)
        self.assertEqual(seeded.returncode, 0, seeded.stderr)
        self.archive.rename(self.root / 'unavailable-upstream')
        hit = self.stage(digest, offline=True)
        self.assertEqual(hit.returncode, 0, hit.stderr)
        before = {p.name: p.read_bytes() for p in self.output.iterdir()}
        (self.root / 'output.downloads' / (digest + '.nupkg')).write_bytes(b'damaged cache')
        corrupt = self.stage(digest, offline=True)
        self.assertNotEqual(corrupt.returncode, 0)
        self.assertIn('checksum mismatch', corrupt.stderr)
        self.assert_output(before)

    def test_incomplete_verified_archive_cannot_publish_partial_files(self):
        self.write_archive([(DLL, b'new'), ('LICENSE', b'license')])
        result = self.stage()
        self.assertIn(PROVIDER, result.stderr)
        self.assertNotEqual(result.returncode, 0)
        self.assert_output(self.snapshot)

    def test_oversized_entry_and_absent_jni_preserve_old_copy(self):
        self.write_archive([(DLL, b'runtime'), (PROVIDER, b'provider'), ('LICENSE', b'x' * 262_145)])
        result = self.stage()
        self.assertIn('Invalid size', result.stderr)
        self.assert_output(self.snapshot)
        self.write_archive([(DLL, b'runtime'), (PROVIDER, b'provider'), ('LICENSE', b'license')])
        with ZipFile(self.jar, 'w') as zip_file:
            zip_file.writestr('unexpected.dll', b'not JNI')
        result = self.stage()
        self.assertIn(JNI, result.stderr)
        self.assert_output(self.snapshot)


if __name__ == '__main__':
    unittest.main()
