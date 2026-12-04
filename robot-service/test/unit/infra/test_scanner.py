import io
import zipfile
from pathlib import Path

import pytest
from werkzeug.datastructures import FileStorage

from robot_service.infra.scanner import (
    MAX_ENTRIES,
    MAX_JAR_BYTES,
    RejectedJarError,
    scan_jar_bytes,
    scan_robot_jar,
)

FIXTURES = Path(__file__).parent.parent.parent / 'fixtures' / 'jars'


def _jar_bytes(name):
    return (FIXTURES / name).read_bytes()


def _build_jar(entries):
    """Build a jar in memory from (name, bytes) entries."""
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, 'w', zipfile.ZIP_DEFLATED) as zf:
        for name, data in entries:
            zf.writestr(name, data)
    return buf.getvalue()


def _benign_class_and_props():
    """The class + properties of the benign fixture, for zip variants."""
    with zipfile.ZipFile(io.BytesIO(_jar_bytes('BenignUtilRobot.jar'))) as zf:
        return (
            zf.read('fixtures/BenignUtilRobot.class'),
            zf.read('fixtures/BenignUtilRobot.properties'),
        )


def _file_storage(data, filename='robot.jar'):
    return FileStorage(stream=io.BytesIO(data), filename=filename)


class TestBenignJarsPass:

    @pytest.mark.parametrize('jar', [
        'smoke.SmokeBotA_1.0.jar',
        'smoke.SmokeBotB_1.0.jar',
        'smoke.SmokeBotC_1.0.jar',
        'BenignUtilRobot.jar',
        'StringLiteralRobot.jar',
    ])
    def test_benign_jar_passes(self, jar):
        assert scan_jar_bytes(_jar_bytes(jar)) == []


class TestMaliciousJarsRejected:

    @pytest.mark.parametrize('jar,expected', [
        ('FileAccessRobot.jar', 'java/io/File'),
        ('NetworkRobot.jar', 'java/net/Socket'),
        ('RuntimeExecRobot.jar', 'java/lang/Runtime'),
        ('ReflectionRobot.jar', 'java/lang/Class.forName'),
        ('UnsafeRobot.jar', 'sun/misc/Unsafe'),
        ('SystemExitRobot.jar', 'java/lang/System.exit'),
        ('NativeRobot.jar', 'native method'),
        ('MethodHandlesRobot.jar', 'java/lang/invoke/MethodHandles.lookup'),
        ('NotARobot.jar', 'which is not a Robocode robot class'),
    ])
    def test_malicious_jar_rejected_with_reason(self, jar, expected):
        findings = scan_jar_bytes(_jar_bytes(jar))
        assert findings, f'{jar} passed the scan but should be rejected'
        assert any(expected in finding for finding in findings), findings


class TestStructuralLimits:

    def test_not_a_jar(self):
        assert scan_jar_bytes(b'this is not a jar at all') == [
            'not a valid jar file'
        ]

    def test_oversize_jar(self):
        assert scan_jar_bytes(b'X' * (MAX_JAR_BYTES + 1)) == [
            f'jar size {MAX_JAR_BYTES + 1} exceeds the {MAX_JAR_BYTES} byte limit'
        ]

    def test_zip_bomb(self):
        cls, props = _benign_class_and_props()
        data = _build_jar([
            ('fixtures/BenignUtilRobot.class', cls),
            ('fixtures/BenignUtilRobot.properties', props),
            ('bomb.bin', b'\x00' * (11 * 1024 * 1024)),
        ])
        findings = scan_jar_bytes(data)
        assert any('total uncompressed size' in f for f in findings), findings

    def test_nested_jar(self):
        cls, props = _benign_class_and_props()
        data = _build_jar([
            ('fixtures/BenignUtilRobot.class', cls),
            ('fixtures/BenignUtilRobot.properties', props),
            ('inner.jar', b'PK\x03\x04'),
        ])
        findings = scan_jar_bytes(data)
        assert any('nested jar' in f for f in findings), findings

    def test_traversal_entry(self):
        cls, props = _benign_class_and_props()
        data = _build_jar([
            ('fixtures/BenignUtilRobot.class', cls),
            ('fixtures/BenignUtilRobot.properties', props),
            ('../evil.class', b'junk'),
        ])
        findings = scan_jar_bytes(data)
        assert any('absolute or parent path' in f for f in findings), findings

    def test_absolute_entry(self):
        cls, props = _benign_class_and_props()
        data = _build_jar([
            ('fixtures/BenignUtilRobot.class', cls),
            ('fixtures/BenignUtilRobot.properties', props),
            ('/tmp/evil.class', b'junk'),
        ])
        findings = scan_jar_bytes(data)
        assert any('absolute or parent path' in f for f in findings), findings

    def test_missing_properties(self):
        cls, _props = _benign_class_and_props()
        data = _build_jar([('fixtures/BenignUtilRobot.class', cls)])
        findings = scan_jar_bytes(data)
        assert any('exactly one .properties file' in f for f in findings), findings

    def test_extra_non_robot_properties_file_is_ignored(self):
        # Tomcat bundles a Gradle cache.properties; only files
        # declaring robot.classname count.
        cls, props = _benign_class_and_props()
        data = _build_jar([
            ('fixtures/BenignUtilRobot.class', cls),
            ('fixtures/BenignUtilRobot.properties', props),
            ('extra.properties', b'foo=bar\n'),
        ])
        assert scan_jar_bytes(data) == []

    def test_two_robot_properties_files(self):
        cls, props = _benign_class_and_props()
        data = _build_jar([
            ('fixtures/BenignUtilRobot.class', cls),
            ('fixtures/BenignUtilRobot.properties', props),
            ('other.properties', props),
        ])
        findings = scan_jar_bytes(data)
        assert any('exactly one .properties file' in f for f in findings), findings

    def test_data_directory_properties_file_is_not_robot_properties(self):
        cls, props = _benign_class_and_props()
        data = _build_jar([
            ('fixtures/BenignUtilRobot.class', cls),
            ('fixtures/BenignUtilRobot.properties', props),
            ('fixtures/BenignUtilRobot.data/DT.properties', b'foo=bar\n'),
        ])
        assert scan_jar_bytes(data) == []

    def test_legacy_import_allows_file_reference_only(self):
        data = _jar_bytes('FileAccessRobot.jar')
        assert scan_jar_bytes(data) == [
            'references java/io/File',
            'references java/io/FileInputStream',
            'references java/io/ObjectInputStream']
        assert scan_jar_bytes(data, legacy_import=True) == []
        network = _jar_bytes('NetworkRobot.jar')
        assert scan_jar_bytes(network, legacy_import=True) == [
            'references java/net/Socket']

    def test_lying_properties(self):
        cls, _props = _benign_class_and_props()
        props = b'robot.classname=fixtures.NoSuchRobot\n'
        data = _build_jar([
            ('fixtures/BenignUtilRobot.class', cls),
            ('fixtures/BenignUtilRobot.properties', props),
        ])
        findings = scan_jar_bytes(data)
        assert any('no matching class' in f for f in findings), findings

    def test_properties_without_classname(self):
        cls, _props = _benign_class_and_props()
        data = _build_jar([
            ('fixtures/BenignUtilRobot.class', cls),
            ('fixtures/BenignUtilRobot.properties', b'robot.version=1.0\n'),
        ])
        findings = scan_jar_bytes(data)
        assert any('robot.classname' in f for f in findings), findings

    def test_duplicate_entries(self):
        cls, props = _benign_class_and_props()
        data = _build_jar([
            ('fixtures/BenignUtilRobot.class', cls),
            ('fixtures/BenignUtilRobot.properties', props),
            ('fixtures/BenignUtilRobot.class', cls),
        ])
        findings = scan_jar_bytes(data)
        assert any('duplicate entries' in f for f in findings), findings

    def test_shadow_entry(self):
        cls, props = _benign_class_and_props()
        data = _build_jar([
            ('fixtures/BenignUtilRobot.class', cls),
            ('fixtures/BenignUtilRobot.properties', props),
            ('java/lang/Evil.class', cls),
        ])
        findings = scan_jar_bytes(data)
        assert any('shadows a JDK or engine class' in f for f in findings), findings

    def test_lucasslf_robot_package_is_not_shadowing(self):
        cls, props = _benign_class_and_props()
        data = _build_jar([
            ('fixtures/BenignUtilRobot.class', cls),
            ('fixtures/BenignUtilRobot.properties', props),
            ('lucasslf/Wiggins.class', cls),
            ('lucasslf/Wiggins.properties', props),
        ])
        findings = scan_jar_bytes(data)
        assert not any('shadows a JDK or engine class' in f
                       for f in findings), findings

    def test_engine_package_shadowing_rejected(self):
        cls, props = _benign_class_and_props()
        data = _build_jar([
            ('fixtures/BenignUtilRobot.class', cls),
            ('fixtures/BenignUtilRobot.properties', props),
            ('lucasslf/battle_engine/Evil.class', cls),
        ])
        findings = scan_jar_bytes(data)
        assert any('shadows a JDK or engine class' in f
                   for f in findings), findings

    def test_broken_class_file(self):
        _cls, props = _benign_class_and_props()
        data = _build_jar([
            ('fixtures/BenignUtilRobot.class', b'\x00\x01\x02\x03garbage'),
            ('fixtures/BenignUtilRobot.properties', props),
        ])
        findings = scan_jar_bytes(data)
        assert any('invalid class file' in f for f in findings), findings

    def test_class_file_declaring_another_class(self):
        # The class bytes are BenignUtilRobot's, but the entry (and the
        # .properties) name it Other: the file cannot load as that class.
        cls, _props = _benign_class_and_props()
        data = _build_jar([
            ('fixtures/Other.class', cls),
            ('fixtures/Other.properties', b'robot.classname=fixtures.Other\n'),
        ])
        findings = scan_jar_bytes(data)
        assert any(
            'declares class fixtures/BenignUtilRobot' in f for f in findings
        ), findings

    def test_entry_count_cap(self):
        entries = [(f'filler{i}.txt', b'x') for i in range(MAX_ENTRIES + 1)]
        findings = scan_jar_bytes(_build_jar(entries))
        assert any('entries, over the' in f for f in findings), findings

    def test_properties_line_without_separator(self):
        cls, _props = _benign_class_and_props()
        data = _build_jar([
            ('fixtures/BenignUtilRobot.class', cls),
            ('fixtures/BenignUtilRobot.properties', b'robot.classname\n'),
        ])
        findings = scan_jar_bytes(data)
        assert any('robot.classname' in f for f in findings), findings


class TestScanRobotJar:

    def test_clean_jar_passes_and_rewinds_stream(self):
        data = _jar_bytes('BenignUtilRobot.jar')
        upload = _file_storage(data, 'benign.jar')
        scan_robot_jar(upload)
        # The caller still saves the file afterwards, so the stream must
        # be rewound: a full read after the scan returns every byte.
        assert upload.read() == data

    def test_malicious_jar_raises_rejected(self):
        data = _jar_bytes('NetworkRobot.jar')
        with pytest.raises(RejectedJarError, match='rejected: .*java/net/Socket'):
            scan_robot_jar(_file_storage(data, 'evil.jar'))

    def test_unseekable_stream_raises(self):
        # The scan reads the upload and must rewind it so the caller can
        # still save the file; a stream that cannot rewind fails loudly.
        class Unseekable:
            filename = 'robot.jar'

            def read(self, n=-1):
                return _jar_bytes('BenignUtilRobot.jar')

            def seek(self, pos):
                raise OSError('not seekable')

        with pytest.raises(ValueError, match='could not be re-read'):
            scan_robot_jar(Unseekable())


class TestLegacyImportEntryLimit:

    def test_mega_bot_entry_count_passes_publicly(self):
        # Hadur has 316 entries, Saguaro 1489; entry cap must not
        # reject the best legacy bots on public upload.
        cls, props = _benign_class_and_props()
        entries = [
            ('fixtures/BenignUtilRobot.class', cls),
            ('fixtures/BenignUtilRobot.properties', props),
        ] + [(f'fixtures/data{i}.txt', b'x') for i in range(1500)]
        assert scan_jar_bytes(_build_jar(entries)) == []
