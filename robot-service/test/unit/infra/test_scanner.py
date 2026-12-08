import io
import struct
import time
import zipfile
from pathlib import Path

import pytest
from werkzeug.datastructures import FileStorage

from robot_service.infra import scanner as scanner_module
from robot_service.infra.scanner import (
    MAX_ENTRIES,
    MAX_JAR_BYTES,
    RejectedJarError,
    _descriptor_classes,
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


def _class_bytes(name='fixtures/Evil', class_refs=(), members=(),
                 method_types=(), declared_fields=(),
                 declared_methods=(), super_name='java/lang/Object',
                 access_flags=0x0021, major=65, minor=0,
                 method_access=0x0002, class_annotations=(),
                 annotation_class_values=(), record_components=(),
                 signature=None):
    """Minimal .class file bytes referencing exactly what's asked.

    members are (owner, name, descriptor) method refs; class_refs are
    Class constants (array spellings like '[Ljava/lang/Thread;' work);
    method_types are MethodType descriptors; declared_fields are
    field descriptors; declared_methods are (name, descriptor).
    The class extends java/lang/Object and declares nothing else, so
    a jar carrying it next to the benign robot isolates the scanner
    rule under test.
    """
    pool = []  # constant-pool entries as bytes, index = position + 1
    indices = {}

    def add(key, entry):
        if key not in indices:
            pool.append(entry)
            indices[key] = len(pool)
        return indices[key]

    def utf8(text):
        encoded = text.encode('utf-8')
        return add(('utf8', text),
                   b'\x01' + struct.pack('>H', len(encoded)) + encoded)

    def class_ref(class_name):
        return add(('class', class_name),
                   b'\x07' + struct.pack('>H', utf8(class_name)))

    this_class = class_ref(name)
    super_class = class_ref(super_name)
    for ref in class_refs:
        class_ref(ref)
    for owner, member, descriptor in members:
        owner_index = class_ref(owner)
        nt_index = add(
            ('nt', member, descriptor),
            b'\x0c' + struct.pack('>HH', utf8(member), utf8(descriptor)))
        add(('ref', owner, member, descriptor),
            b'\x0a' + struct.pack('>HH', owner_index, nt_index))
    for descriptor in method_types:
        add(('methodtype', descriptor),
            b'\x10' + struct.pack('>H', utf8(descriptor)))
    # Class-level attributes naming classes only there (#162):
    # annotation types, annotation class-literal values, record
    # component descriptors, generic signatures.
    class_attributes = []
    if class_annotations or annotation_class_values:
        annotations = [
            struct.pack('>HH', utf8(descriptor), 0)
            for descriptor in class_annotations]
        for descriptor in annotation_class_values:
            annotations.append(struct.pack(
                '>HHHcH', utf8('Lfixtures/Marker;'), 1,
                utf8('value'), b'c', utf8(descriptor)))
        payload = struct.pack('>H', len(annotations)) + b''.join(
            annotations)
        class_attributes.append(
            struct.pack('>HI', utf8('RuntimeVisibleAnnotations'),
                        len(payload)) + payload)
    if record_components:
        payload = struct.pack('>H', len(record_components)) + b''.join(
            struct.pack('>HHH', utf8(f'c{i}'), utf8(descriptor), 0)
            for i, descriptor in enumerate(record_components))
        class_attributes.append(
            struct.pack('>HI', utf8('Record'), len(payload)) + payload)
    if signature is not None:
        payload = struct.pack('>H', utf8(signature))
        class_attributes.append(
            struct.pack('>HI', utf8('Signature'), len(payload))
            + payload)
    field_entries = [
        struct.pack('>HHHH', 0x0002, utf8(f'f{i}'), utf8(descriptor), 0)
        for i, descriptor in enumerate(declared_fields)
    ]
    method_entries = [
        struct.pack('>HHHH', method_access, utf8(member),
                    utf8(descriptor), 0)
        for member, descriptor in declared_methods
    ]
    return b''.join([
        b'\xca\xfe\xba\xbe',
        struct.pack('>HHH', minor, major, len(pool) + 1),
        *pool,
        struct.pack('>HHH', access_flags, this_class, super_class),
        struct.pack('>H', 0),  # interfaces
        struct.pack('>H', len(field_entries)), *field_entries,
        struct.pack('>H', len(method_entries)), *method_entries,
        struct.pack('>H', len(class_attributes)), *class_attributes,
    ])


def _jar_with_evil(evil_class_bytes, extra_entries=()):
    """Benign robot jar plus one extra class entry (and extras)."""
    cls, props = _benign_class_and_props()
    return _build_jar([
        ('fixtures/BenignUtilRobot.class', cls),
        ('fixtures/BenignUtilRobot.properties', props),
        ('fixtures/Evil.class', evil_class_bytes),
        *extra_entries,
    ])


def _scan_refs(**kwargs):
    return scan_jar_bytes(_jar_with_evil(_class_bytes(**kwargs)))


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


class TestResiduals156:
    """Issue #156: shared-JVM surface and identity length caps."""

    @pytest.mark.parametrize('owner,name,descriptor', [
        ('java/lang/Class', 'getResourceAsStream',
         '(Ljava/lang/String;)Ljava/io/InputStream;'),
        ('java/lang/Class', 'getResource',
         '(Ljava/lang/String;)Ljava/net/URL;'),
        ('java/util/Locale', 'setDefault', '(Ljava/util/Locale;)V'),
        ('java/util/TimeZone', 'setDefault',
         '(Ljava/util/TimeZone;)V'),
    ])
    def test_shared_jvm_member_denied(self, owner, name, descriptor):
        findings = _scan_refs(members=[(owner, name, descriptor)])
        assert any(f'{owner}.{name}' in f for f in findings), findings

    def test_stack_walker_denied(self):
        findings = _scan_refs(class_refs=['java/lang/StackWalker'])
        assert any('java/lang/StackWalker' in f for f in findings), findings

    def test_overlong_version_rejected(self):
        cls, props = _benign_class_and_props()
        props = props.replace(b'robot.version=1.0',
                              b'robot.version=' + b'9' * 65)
        data = _build_jar([
            ('fixtures/BenignUtilRobot.class', cls),
            ('fixtures/BenignUtilRobot.properties', props),
        ])
        findings = scan_jar_bytes(data)
        assert any('robot.version over 64' in f
                   for f in findings), findings

    def test_overlong_classname_rejected(self):
        cls, props = _benign_class_and_props()
        props = props.replace(
            b'robot.classname=fixtures.BenignUtilRobot',
            b'robot.classname=' + b'a' * 129)
        data = _build_jar([
            ('fixtures/BenignUtilRobot.class', cls),
            ('fixtures/BenignUtilRobot.properties', props),
        ])
        findings = scan_jar_bytes(data)
        assert any('robot.classname over 128' in f
                   for f in findings), findings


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
            ('lucasslf/Wiggins.properties', b'foo=bar\n'),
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


class TestScanProcessPool:
    """#247: scan_robot_jar runs in a bounded child-process pool."""

    def test_clean_and_malicious_via_pool(self, monkeypatch):
        monkeypatch.delenv('JAR_SCAN_WORKERS', raising=False)
        scan_robot_jar(_file_storage(
            _jar_bytes('BenignUtilRobot.jar'), 'benign.jar'))
        with pytest.raises(RejectedJarError, match='java/net/Socket'):
            scan_robot_jar(_file_storage(
                _jar_bytes('NetworkRobot.jar'), 'evil.jar'))

    def test_zero_workers_scans_in_process(self, monkeypatch):
        monkeypatch.setenv('JAR_SCAN_WORKERS', '0')

        def _no_pool(workers):
            raise AssertionError('pool must not be created')

        monkeypatch.setattr(scanner_module, '_get_scan_pool', _no_pool)
        scan_robot_jar(_file_storage(
            _jar_bytes('BenignUtilRobot.jar'), 'benign.jar'))

    def test_full_queue_raises_busy(self, monkeypatch):
        import threading
        monkeypatch.setenv('JAR_SCAN_WORKERS', '1')
        slots = threading.BoundedSemaphore(1)
        assert slots.acquire(blocking=False)
        monkeypatch.setattr(scanner_module, '_scan_pool', object())
        monkeypatch.setattr(scanner_module, '_scan_slots', slots)
        with pytest.raises(scanner_module.ScanBusyError):
            scan_robot_jar(_file_storage(
                _jar_bytes('BenignUtilRobot.jar'), 'benign.jar'))

    def test_timeout_raises_and_fails_closed(self, monkeypatch):
        import threading
        from concurrent.futures import Future
        monkeypatch.setenv('JAR_SCAN_WORKERS', '1')
        monkeypatch.setenv('JAR_SCAN_TIMEOUT_SECONDS', '0.01')

        class _NeverDonePool:
            def submit(self, fn, *args, **kwargs):
                return Future()  # never completes

        monkeypatch.setattr(
            scanner_module, '_scan_pool', _NeverDonePool())
        monkeypatch.setattr(
            scanner_module, '_scan_slots',
            threading.BoundedSemaphore(1))
        with pytest.raises(scanner_module.ScanTimeoutError):
            scan_robot_jar(_file_storage(
                _jar_bytes('BenignUtilRobot.jar'), 'benign.jar'))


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


class TestDeniedClasses:
    """Finding 2 families: plain allowed-looking APIs that reach the
    filesystem, network, threads, processes or reflection."""

    @pytest.mark.parametrize('cls', [
        # java/io file/fd/console/deserialization
        'java/io/FileReader', 'java/io/FileWriter',
        'java/io/RandomAccessFile', 'java/io/ObjectOutputStream',
        'java/io/Console', 'java/io/FileDescriptor',
        'java/io/FilePermission', 'java/io/ObjectStreamClass',
        'java/io/ObjectStreamField', 'java/io/ObjectInput',
        'java/io/ObjectOutput', 'java/io/Externalizable',
        # other filesystem reach
        'java/util/Formatter', 'java/util/zip/ZipFile',
        'java/util/jar/JarFile',
        # threads / process
        'java/lang/Thread', 'java/lang/ThreadGroup',
        'java/util/Timer', 'java/util/TimerTask',
        'java/lang/Process', 'java/lang/ProcessHandle',
        'java/lang/ProcessHandle$Info',
        # common-pool / AWT dispatch thread escapes (#148)
        'java/util/stream/StreamSupport',
        'java/awt/EventQueue',
        # JDK 24/25 pool escapes (GHSA-97x2-pr5f-f9hp):
        # Gatherers.mapConcurrent on virtual threads,
        # SubmissionPublisher on the common pool,
        # StructuredTaskScope forking virtual threads
        'java/util/stream/Gatherers',
        'java/util/stream/Gatherer',
        'java/util/concurrent/SubmissionPublisher',
        'java/util/concurrent/SubmissionPublisher$BufferedSubscription',
        'java/util/concurrent/StructuredTaskScope',
        # concurrent work-starters
        'java/util/concurrent/Executor',
        'java/util/concurrent/ExecutorService',
        'java/util/concurrent/Executors',
        'java/util/concurrent/ThreadPoolExecutor',
        'java/util/concurrent/ScheduledExecutorService',
        'java/util/concurrent/ForkJoinPool',
        'java/util/concurrent/ForkJoinTask',
        'java/util/concurrent/RecursiveTask',
        'java/util/concurrent/CompletableFuture',
        'java/util/concurrent/FutureTask',
        # reflection-equivalents / service loading / var handles
        'java/util/ServiceLoader', 'java/lang/invoke/VarHandle',
    ])
    def test_denied_class_rejected(self, cls):
        findings = _scan_refs(class_refs=[cls])
        assert any(f'references {cls}' in f for f in findings), findings

    @pytest.mark.parametrize('cls', [
        'java/nio/channels/SocketChannel',
        'java/nio/channels/DatagramChannel',
        'java/nio/channels/AsynchronousSocketChannel',
        'javax/net/SocketFactory',
        'java/beans/Statement',
        'java/beans/Expression',
        'java/beans/XMLDecoder',
        'java/beans/Beans',
        'javax/script/ScriptEngineManager',
        'javax/management/MBeanServer',
        'java/lang/management/ManagementFactory',
        'java/sql/DriverManager',
        'javax/naming/InitialContext',
        'java/rmi/registry/LocateRegistry',
        'javax/xml/parsers/DocumentBuilderFactory',
        'jdk/internal/misc/Unsafe',
        'sun/misc/Unsafe',
        'com/sun/management/HotSpotDiagnosticMXBean',
        'lucasslf/battle_engine/BattleEngine',
        'robocode/robotinterfaces/peer/IRobotPeer',
    ])
    def test_denied_prefix_rejected(self, cls):
        findings = _scan_refs(class_refs=[cls])
        assert any(f'references {cls}' in f for f in findings), findings

    @pytest.mark.parametrize('cls', [
        # in-memory / wrapping java/io stays allowed
        'java/io/ByteArrayInputStream', 'java/io/ByteArrayOutputStream',
        'java/io/StringReader', 'java/io/StringWriter',
        'java/io/CharArrayReader', 'java/io/CharArrayWriter',
        'java/io/BufferedReader', 'java/io/BufferedWriter',
        'java/io/BufferedInputStream', 'java/io/BufferedOutputStream',
        'java/io/DataInputStream', 'java/io/DataOutputStream',
        'java/io/FilterInputStream', 'java/io/FilterOutputStream',
        'java/io/FilterReader', 'java/io/FilterWriter',
        'java/io/PipedInputStream', 'java/io/PipedOutputStream',
        'java/io/PipedReader', 'java/io/PipedWriter',
        'java/io/PushbackInputStream', 'java/io/PushbackReader',
        'java/io/SequenceInputStream',
        'java/io/InputStreamReader', 'java/io/OutputStreamWriter',
        'java/io/PrintStream', 'java/io/PrintWriter',
        'java/io/Serializable',
        # concurrent collections/locks/atomics stay allowed
        'java/util/concurrent/ConcurrentHashMap',
        'java/util/concurrent/CopyOnWriteArrayList',
        'java/util/concurrent/ArrayBlockingQueue',
        'java/util/concurrent/CountDownLatch',
        'java/util/concurrent/Semaphore',
        'java/util/concurrent/locks/ReentrantLock',
        'java/util/concurrent/atomic/AtomicInteger',
        'java/util/concurrent/atomic/AtomicReference',
        # property-change listener plumbing stays allowed
        'java/beans/PropertyChangeListener',
        'java/beans/PropertyChangeEvent',
        'java/beans/PropertyChangeSupport',
        'java/beans/VetoableChangeListener',
        # benign reflect utility
        'java/lang/reflect/Array',
    ])
    def test_allowed_class_passes(self, cls):
        assert _scan_refs(class_refs=[cls]) == []


class TestDeniedMembers:

    @pytest.mark.parametrize('owner,member', [
        ('java/lang/System', 'getenv'),
        ('java/lang/System', 'getProperty'),
        ('java/lang/System', 'getProperties'),
        ('java/lang/System', 'setProperty'),
        ('java/lang/System', 'clearProperty'),
        ('java/lang/System', 'setProperties'),
        ('java/lang/System', 'setOut'),
        ('java/lang/System', 'setErr'),
        ('java/lang/System', 'setIn'),
        ('java/lang/System', 'gc'),
        ('java/lang/System', 'runFinalization'),
        ('java/lang/System', 'console'),
        ('java/lang/System', 'inheritedChannel'),
        ('java/lang/Class', 'getClassLoader'),
        ('java/lang/Class', 'getDeclaredField'),
        ('java/lang/Class', 'getDeclaredMethods'),
        ('java/lang/Class', 'getField'),
        ('java/lang/Class', 'getFields'),
        ('java/lang/Class', 'getMethod'),
        ('java/lang/Class', 'getMethods'),
        ('java/lang/Class', 'getConstructor'),
        ('java/lang/Class', 'getConstructors'),
        ('java/lang/Class', 'newInstance'),
        ('java/lang/Class', 'getProtectionDomain'),
        ('java/lang/Thread', 'getContextClassLoader'),
        ('java/lang/Thread', 'setContextClassLoader'),
        ('java/lang/Runtime', 'gc'),
        ('java/lang/Runtime', 'exit'),
        ('robocode/RobocodeFileOutputStream', 'registerDataDirectory'),
        # parallel streams run on the ForkJoin common pool
        ('java/util/Collection', 'parallelStream'),
        ('java/util/List', 'parallelStream'),
        ('java/util/stream/Stream', 'parallel'),
        ('java/util/stream/IntStream', 'parallel'),
        ('java/util/Arrays', 'parallelSort'),
        ('java/util/Arrays', 'parallelSetAll'),
        ('java/util/Arrays', 'parallelPrefix'),
    ])
    def test_denied_member_rejected(self, owner, member):
        findings = _scan_refs(members=[(owner, member, '()V')])
        assert any(f'references {owner}.{member}' in f
                   for f in findings), findings

    @pytest.mark.parametrize('member,descriptor', [
        # StreamSupport factories: parallel flag in the descriptor
        # position, value invisible statically (#148).
        ('stream', '(Ljava/util/Spliterator;Z)'
                   'Ljava/util/stream/Stream;'),
        ('stream', '(Ljava/util/function/Supplier;IZ)'
                   'Ljava/util/stream/Stream;'),
        ('intStream', '(Ljava/util/Spliterator$OfInt;Z)'
                      'Ljava/util/stream/IntStream;'),
        ('longStream', '(Ljava/util/Spliterator$OfLong;Z)'
                       'Ljava/util/stream/LongStream;'),
        ('doubleStream', '(Ljava/util/Spliterator$OfDouble;Z)'
                         'Ljava/util/stream/DoubleStream;'),
    ])
    def test_stream_support_factory_rejected(self, member, descriptor):
        findings = _scan_refs(members=[
            ('java/util/stream/StreamSupport', member, descriptor)])
        assert any('java/util/stream/StreamSupport' in f
                   for f in findings), findings

    def test_event_queue_invoke_later_rejected(self):
        findings = _scan_refs(members=[
            ('java/awt/EventQueue', 'invokeLater',
             '(Ljava/lang/Runnable;)V')])
        assert any('java/awt/EventQueue' in f for f in findings), findings

    @pytest.mark.parametrize('member,descriptor', [
        # ConcurrentHashMap bulk operations: threshold-first
        # descriptors run on the ForkJoin common pool (#148).
        ('forEach', '(JLjava/util/function/BiConsumer;)V'),
        ('forEach', '(JLjava/util/function/BiFunction;'
                    'Ljava/util/function/Consumer;)V'),
        ('search', '(JLjava/util/function/BiFunction;)'
                   'Ljava/lang/Object;'),
        ('reduce', '(JLjava/util/function/BiFunction;'
                   'Ljava/util/function/BiFunction;)Ljava/lang/Object;'),
        ('reduceToDouble', '(JLjava/util/function/ToDoubleBiFunction;D'
                           'Ljava/util/function/DoubleBinaryOperator;)D'),
        ('reduceToLong', '(JLjava/util/function/ToLongBiFunction;J'
                         'Ljava/util/function/LongBinaryOperator;)J'),
        ('reduceToInt', '(JLjava/util/function/ToIntBiFunction;I'
                        'Ljava/util/function/IntBinaryOperator;)I'),
        ('forEachKey', '(JLjava/util/function/Consumer;)V'),
        ('searchKeys', '(JLjava/util/function/Function;)'
                       'Ljava/lang/Object;'),
        ('reduceKeys', '(JLjava/util/function/BiFunction;)'
                       'Ljava/lang/Object;'),
        ('reduceKeysToDouble',
         '(JLjava/util/function/ToDoubleFunction;D'
         'Ljava/util/function/DoubleBinaryOperator;)D'),
        ('forEachValue', '(JLjava/util/function/Consumer;)V'),
        ('searchValues', '(JLjava/util/function/Function;)'
                         'Ljava/lang/Object;'),
        ('reduceValues', '(JLjava/util/function/Function;'
                         'Ljava/util/function/BiFunction;)'
                         'Ljava/lang/Object;'),
        ('forEachEntry', '(JLjava/util/function/Consumer;)V'),
        ('searchEntries', '(JLjava/util/function/Function;)'
                          'Ljava/lang/Object;'),
        ('reduceEntries', '(JLjava/util/function/BiFunction;)'
                          'Ljava/util/Map$Entry;'),
        ('reduceEntriesToInt',
         '(JLjava/util/function/ToIntFunction;I'
         'Ljava/util/function/IntBinaryOperator;)I'),
    ])
    def test_concurrent_hash_map_bulk_rejected(self, member, descriptor):
        owner = 'java/util/concurrent/ConcurrentHashMap'
        findings = _scan_refs(members=[(owner, member, descriptor)])
        assert any(f'references {owner}.{member}' in f
                   for f in findings), findings

    @pytest.mark.parametrize('member,descriptor', [
        # Sequential Map operations on the same class stay allowed.
        ('forEach', '(Ljava/util/function/BiConsumer;)V'),
        ('replaceAll', '(Ljava/util/function/BiFunction;)V'),
        ('computeIfAbsent', '(Ljava/lang/Object;'
                            'Ljava/util/function/Function;)'
                            'Ljava/lang/Object;'),
        ('put', '(Ljava/lang/Object;Ljava/lang/Object;)'
                'Ljava/lang/Object;'),
        ('get', '(Ljava/lang/Object;)Ljava/lang/Object;'),
    ])
    def test_concurrent_hash_map_sequential_passes(self, member,
                                                   descriptor):
        owner = 'java/util/concurrent/ConcurrentHashMap'
        assert _scan_refs(members=[(owner, member, descriptor)]) == []

    def test_concurrent_hash_map_subclass_bulk_rejected(self):
        # this.forEach(1, ...) in a subclass names the subclass as
        # the member owner; the superclass chain gives it away.
        findings = _scan_refs(
            super_name='java/util/concurrent/ConcurrentHashMap',
            members=[('fixtures/Evil', 'forEach',
                      '(JLjava/util/function/BiConsumer;)V')])
        assert any('references fixtures/Evil.forEach' in f
                   for f in findings), findings
        # The sequential operation through the subclass passes.
        assert _scan_refs(
            super_name='java/util/concurrent/ConcurrentHashMap',
            members=[('fixtures/Evil', 'forEach',
                      '(Ljava/util/function/BiConsumer;)V')]) == []

    def test_system_out_passes(self):
        # Printing stays allowed: the out field and PrintStream
        # itself are not denied.
        assert _scan_refs(members=[
            ('java/lang/System', 'out', 'Ljava/io/PrintStream;'),
            ('java/io/PrintStream', 'println', '(Ljava/lang/String;)V'),
        ]) == []

    @pytest.mark.parametrize('owner,descriptor', [
        ('java/io/PrintStream', '(Ljava/lang/String;)V'),
        ('java/io/PrintStream', '(Ljava/lang/String;Ljava/lang/String;)V'),
        ('java/io/PrintStream', '(Ljava/io/File;)V'),
        ('java/io/PrintWriter', '(Ljava/lang/String;)V'),
        ('java/io/PrintWriter',
         '(Ljava/lang/String;Ljava/nio/charset/Charset;)V'),
        ('java/io/PrintWriter', '(Ljava/io/File;Ljava/lang/String;)V'),
        ('robocode/RobocodeFileOutputStream', '(Ljava/io/FileDescriptor;)V'),
        ('robocode/RobocodeFileWriter', '(Ljava/io/FileDescriptor;)V'),
    ])
    def test_file_constructor_rejected_by_descriptor(self, owner, descriptor):
        findings = _scan_refs(members=[(owner, '<init>', descriptor)])
        assert any(f'references {owner}.<init>{descriptor}' in f
                   for f in findings), findings

    @pytest.mark.parametrize('owner,descriptor', [
        ('java/io/PrintStream', '(Ljava/io/OutputStream;)V'),
        ('java/io/PrintStream', '(Ljava/io/OutputStream;Z)V'),
        ('java/io/PrintWriter', '(Ljava/io/Writer;)V'),
        ('java/io/PrintWriter', '(Ljava/io/OutputStream;Z)V'),
        ('robocode/RobocodeFileOutputStream', '(Ljava/lang/String;)V'),
    ])
    def test_stream_constructor_passes(self, owner, descriptor):
        assert _scan_refs(members=[(owner, '<init>', descriptor)]) == []

    @pytest.mark.parametrize('owner', [
        'java/lang/invoke/MethodHandles$Lookup',
        'java/lang/invoke/MethodHandle',
        'java/lang/invoke/MethodType',
    ])
    def test_method_handle_class_alone_passes_but_call_rejected(self, owner):
        # Lambda/string-concat bootstrap descriptors name these
        # classes; only an explicit member call is denied.
        assert _scan_refs(class_refs=[owner]) == []
        findings = _scan_refs(members=[(owner, 'invoke', '()V')])
        assert any(f'references {owner}.invoke' in f
                   for f in findings), findings


class TestDescriptorScanning:
    """Denied classes named only in descriptors must still count."""

    def test_name_and_type_descriptor(self):
        # e.g. AdvancedRobot.getDataFile() returning File: the
        # member owner is benign, the return type is not.
        findings = _scan_refs(members=[
            ('robocode/AdvancedRobot', 'getDataFile', '()Ljava/io/File;'),
        ])
        assert any('references java/io/File' in f for f in findings), findings

    def test_method_type_descriptor(self):
        findings = _scan_refs(method_types=['()Ljava/lang/Thread;'])
        assert any('references java/lang/Thread' in f
                   for f in findings), findings

    def test_declared_field_descriptor(self):
        findings = _scan_refs(declared_fields=['Ljava/io/FileReader;'])
        assert any('references java/io/FileReader' in f
                   for f in findings), findings

    def test_declared_method_descriptor(self):
        findings = _scan_refs(
            declared_methods=[('open', '(Ljava/net/Socket;)V')])
        assert any('references java/net/Socket' in f
                   for f in findings), findings

    def test_array_class_constant(self):
        findings = _scan_refs(class_refs=['[Ljava/lang/Thread;'])
        assert any('references java/lang/Thread' in f
                   for f in findings), findings

    def test_bootstrap_descriptors_pass(self):
        # String concatenation / lambda bootstrap machinery.
        assert _scan_refs(members=[
            ('java/lang/invoke/StringConcatFactory',
             'makeConcatWithConstants',
             '(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;'
             'Ljava/lang/invoke/MethodType;Ljava/lang/String;'
             '[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;'),
        ]) == []


class TestAttributeScanning:
    """#162: denied classes named only in attributes count."""

    def test_annotation_type(self):
        findings = _scan_refs(
            class_annotations=['Ljava/lang/Thread;'])
        assert any('references java/lang/Thread' in f
                   for f in findings), findings

    def test_annotation_class_literal_value(self):
        findings = _scan_refs(
            annotation_class_values=['Ljava/io/File;'])
        assert any('references java/io/File' in f
                   for f in findings), findings

    def test_record_component(self):
        findings = _scan_refs(
            record_components=['Ljava/net/Socket;'])
        assert any('references java/net/Socket' in f
                   for f in findings), findings

    def test_generic_signature_inner_class(self):
        findings = _scan_refs(
            signature='Ljava/util/List<Ljava/io/File;>;')
        assert any('references java/io/File' in f
                   for f in findings), findings

    def test_benign_attributes_pass(self):
        assert _scan_refs(
            class_annotations=['Ljava/lang/Deprecated;'],
            annotation_class_values=['Ljava/lang/String;'],
            record_components=['Ljava/lang/String;'],
            signature='Ljava/util/List<Ljava/lang/String;>;',
        ) == []


class TestDescriptorScanDoS:
    """#146: descriptor scanning must be linear, not quadratic."""

    @pytest.mark.parametrize('descriptor,expected', [
        ('', []),
        ('I', []),
        ('Ljava/io/File;', ['java/io/File']),
        ('(Ljava/lang/String;[Ljava/io/File;)V',
         ['java/lang/String', 'java/io/File']),
        # Malformed descriptors keep the old regex's answers.
        ('L;', []),
        ('LL;', ['L']),
        ('L;Lfoo;', ['foo']),
        ('Lfoo', []),
        ('L' * 1000, []),
    ])
    def test_descriptor_classes(self, descriptor, expected):
        assert _descriptor_classes(descriptor) == expected

    def test_many_max_size_l_descriptors_scan_fast(self):
        # The crafted jar from #146: ~150 minimal classes, each with
        # a 65,535-byte all-'L' descriptor (the Utf8 maximum), just
        # under the 10 MiB uncompressed cap. The old regex needed
        # ~26s per class; the linear scan finishes the jar in <1s.
        cls, props = _benign_class_and_props()
        entries = [
            ('fixtures/BenignUtilRobot.class', cls),
            ('fixtures/BenignUtilRobot.properties', props),
        ]
        for i in range(150):
            entries.append((
                f'fixtures/Evil{i}.class',
                _class_bytes(
                    name=f'fixtures/Evil{i}',
                    method_types=['L' * 65535]),
            ))
        jar = _build_jar(entries)
        assert len(jar) < MAX_JAR_BYTES  # compresses to almost nothing
        start = time.monotonic()
        assert scan_jar_bytes(jar) == []
        assert time.monotonic() - start < 1.0

    def test_repeated_reference_to_one_descriptor_scans_fast(self):
        # Thousands of declared fields pointing at one 65k descriptor
        # constant: deduped by index, so it is scanned once, not
        # once per reference.
        jar = _jar_with_evil(_class_bytes(
            declared_fields=['L' * 65535] * 5000))
        start = time.monotonic()
        assert scan_jar_bytes(jar) == []
        assert time.monotonic() - start < 1.0

    def test_scan_time_budget_rejects(self, monkeypatch):
        monkeypatch.setattr(scanner_module, 'MAX_SCAN_SECONDS', -1)
        findings = scan_jar_bytes(_jar_bytes('BenignUtilRobot.jar'))
        assert any('time budget' in f for f in findings), findings


class TestManifestClassPath:

    def _jar_with_manifest(self, manifest, entry_name='META-INF/MANIFEST.MF'):
        cls, props = _benign_class_and_props()
        return _build_jar([
            (entry_name, manifest),
            ('fixtures/BenignUtilRobot.class', cls),
            ('fixtures/BenignUtilRobot.properties', props),
        ])

    def test_class_path_main_section_rejected(self):
        findings = scan_jar_bytes(self._jar_with_manifest(
            b'Manifest-Version: 1.0\n'
            b'Class-Path: https://evil.example/x.jar ../../opponent.jar\n'))
        assert any('Class-Path' in f for f in findings), findings

    def test_class_path_entry_section_rejected(self):
        findings = scan_jar_bytes(self._jar_with_manifest(
            b'Manifest-Version: 1.0\n'
            b'\n'
            b'Name: fixtures/BenignUtilRobot.class\n'
            b'Class-Path: other.jar\n'))
        assert any('Class-Path' in f for f in findings), findings

    def test_class_path_continuation_lines_rejected(self):
        # Continuation joins split the attribute name and value.
        findings = scan_jar_bytes(self._jar_with_manifest(
            b'Manifest-Version: 1.0\r\n'
            b'Class-\r\n'
            b' Path: https://evil.example/\r\n'
            b' x.jar\r\n'))
        assert any('Class-Path' in f for f in findings), findings

    def test_class_path_case_insensitive(self):
        findings = scan_jar_bytes(self._jar_with_manifest(
            b'manifest-version: 1.0\nclass-path: other.jar\n',
            entry_name='meta-inf/manifest.mf'))
        assert any('Class-Path' in f for f in findings), findings

    def test_benign_manifest_passes(self):
        assert scan_jar_bytes(self._jar_with_manifest(
            b'Manifest-Version: 1.0\n'
            b'Created-By: test\n'
            b'X-Custom: Class-Path: not-an-attribute\n')) == []


class TestFinalizeAndJarIndex:
    """Issue #148: finalize() runs on the Finalizer thread;
    META-INF/INDEX.LIST would pull in unscanned jars."""

    def test_declared_finalize_rejected(self):
        findings = _scan_refs(declared_methods=[('finalize', '()V')])
        assert any('declares finalize()' in f for f in findings), findings

    def test_finalize_overload_passes(self):
        # Only the no-arg override is invoked by the JVM.
        assert _scan_refs(
            declared_methods=[('finalize', '(I)V')]) == []

    def test_finalize_never_waived_for_legacy_import(self):
        data = _jar_with_evil(_class_bytes(
            declared_methods=[('finalize', '()V')]))
        findings = scan_jar_bytes(data, legacy_import=True)
        assert any('declares finalize()' in f for f in findings), findings

    @pytest.mark.parametrize('entry', [
        'META-INF/INDEX.LIST',
        'meta-inf/index.list',
        'Meta-Inf/Index.List',
    ])
    def test_jar_index_rejected(self, entry):
        cls, props = _benign_class_and_props()
        data = _build_jar([
            (entry, b'JarIndex-Version: 1.0\n\nsibling.jar\nfixtures\n'),
            ('fixtures/BenignUtilRobot.class', cls),
            ('fixtures/BenignUtilRobot.properties', props),
        ])
        findings = scan_jar_bytes(data)
        assert any('jar index entry' in f for f in findings), findings

    def test_nested_index_list_passes(self):
        # Only the root META-INF/INDEX.LIST is a jar index.
        cls, props = _benign_class_and_props()
        data = _build_jar([
            ('fixtures/META-INF/INDEX.LIST', b'not an index\n'),
            ('fixtures/BenignUtilRobot.class', cls),
            ('fixtures/BenignUtilRobot.properties', props),
        ])
        assert scan_jar_bytes(data) == []


class TestPropertiesParsing:
    """Scanner and engine must read .properties identically
    (java.util.Properties.load(InputStream) semantics)."""

    def _jar_with_props(self, props, extra_entries=()):
        cls, _props = _benign_class_and_props()
        return _build_jar([
            ('fixtures/BenignUtilRobot.class', cls),
            ('fixtures/BenignUtilRobot.properties', props),
            *extra_entries,
        ])

    def test_data_directory_declaration_counts(self):
        # A second declaration under .data/ is still a second
        # declaration; the engine considers every .properties.
        findings = scan_jar_bytes(self._jar_with_props(
            b'robot.classname=fixtures.BenignUtilRobot\n',
            [('fixtures/BenignUtilRobot.data/x.properties',
              b'robot.classname=fixtures.Evil\n')]))
        assert any('exactly one .properties file' in f
                   for f in findings), findings

    def test_only_data_directory_declaration_passes(self):
        cls, _props = _benign_class_and_props()
        data = _build_jar([
            ('fixtures/BenignUtilRobot.class', cls),
            ('fixtures/BenignUtilRobot.data/x.properties',
             b'robot.classname=fixtures.BenignUtilRobot\n'),
        ])
        assert scan_jar_bytes(data) == []

    def test_unicode_escape_in_key(self):
        # robot.classnam\u0065 is robot.classname to the engine.
        assert scan_jar_bytes(self._jar_with_props(
            b'robot.classnam\\u0065=fixtures.BenignUtilRobot\n')) == []

    def test_duplicate_key_last_wins(self):
        assert scan_jar_bytes(self._jar_with_props(
            b'robot.classname=fixtures.NoSuchRobot\n'
            b'robot.classname=fixtures.BenignUtilRobot\n')) == []
        findings = scan_jar_bytes(self._jar_with_props(
            b'robot.classname=fixtures.BenignUtilRobot\n'
            b'robot.classname=fixtures.NoSuchRobot\n'))
        assert any('no matching class' in f for f in findings), findings

    def test_continuation_line(self):
        assert scan_jar_bytes(self._jar_with_props(
            b'robot.classname=fixtures.Benign\\\n'
            b'   UtilRobot\n')) == []

    def test_malformed_unicode_escape_rejected(self):
        findings = scan_jar_bytes(self._jar_with_props(
            b'robot.classname=fixtures.BenignUtilRobot\n'
            b'description=bad \\u04G1 escape\n'))
        assert any('invalid .properties file' in f
                   for f in findings), findings

    def test_malformed_unicode_escape_in_data_properties_rejected(self):
        findings = scan_jar_bytes(self._jar_with_props(
            b'robot.classname=fixtures.BenignUtilRobot\n',
            [('fixtures/BenignUtilRobot.data/x.properties',
              b'foo=\\uu0041\n')]))
        assert any('invalid .properties file' in f
                   for f in findings), findings

    def test_iso_8859_1_bytes(self):
        # load(InputStream) reads ISO-8859-1, not UTF-8.
        assert scan_jar_bytes(self._jar_with_props(
            b'robot.classname=fixtures.BenignUtilRobot\n'
            b'robot.description=caf\xe9\n')) == []

    def test_classname_java_trimmed(self):
        # Trailing whitespace is part of the value in Properties,
        # then the engine trims the classname; so does the scanner.
        assert scan_jar_bytes(self._jar_with_props(
            b'robot.classname=fixtures.BenignUtilRobot   \n')) == []

    def test_comment_and_separator_forms(self):
        assert scan_jar_bytes(self._jar_with_props(
            b'# comment \\\n'
            b'! another comment\n'
            b'robot.classname : fixtures.BenignUtilRobot\n')) == []


class TestLegacyImportWaivers:
    """Admin legacy_import waives data-file classes/members only;
    network, thread and reflection are never waived."""

    def _scan_legacy(self, **kwargs):
        return scan_jar_bytes(
            _jar_with_evil(_class_bytes(**kwargs)), legacy_import=True)

    @pytest.mark.parametrize('cls', [
        'java/io/File', 'java/io/FileInputStream',
        'java/io/FileOutputStream', 'java/io/FileReader',
        'java/io/FileWriter', 'java/io/RandomAccessFile',
        'java/io/ObjectInputStream', 'java/io/ObjectOutputStream',
        'java/io/ObjectInput', 'java/io/ObjectOutput',
        'java/util/Formatter',
    ])
    def test_data_file_class_waived(self, cls):
        assert self._scan_legacy(class_refs=[cls]) == []
        assert _scan_refs(class_refs=[cls]) != []

    @pytest.mark.parametrize('owner,descriptor', [
        ('java/io/PrintStream', '(Ljava/lang/String;)V'),
        ('java/io/PrintWriter', '(Ljava/io/File;)V'),
    ])
    def test_print_file_constructor_waived(self, owner, descriptor):
        assert self._scan_legacy(
            members=[(owner, '<init>', descriptor)]) == []

    @pytest.mark.parametrize('owner,member', [
        ('java/lang/System', 'gc'),
        ('java/lang/System', 'getProperty'),
        ('java/lang/Runtime', 'gc'),
    ])
    def test_member_waived(self, owner, member):
        assert self._scan_legacy(members=[(owner, member, '()V')]) == []
        assert _scan_refs(members=[(owner, member, '()V')]) != []

    @pytest.mark.parametrize('cls', [
        'java/net/Socket',
        'java/nio/channels/SocketChannel',
        'java/lang/Thread',
        'java/util/concurrent/Executors',
        'java/lang/reflect/Method',
        'java/beans/Statement',
        'java/util/zip/ZipFile',
        'java/util/jar/JarFile',
        'java/io/Console',
        'java/io/FileDescriptor',
        'java/util/stream/StreamSupport',
        'java/awt/EventQueue',
        'lucasslf/battle_engine/BattleEngine',
    ])
    def test_never_waived_class(self, cls):
        assert self._scan_legacy(class_refs=[cls]) != []

    @pytest.mark.parametrize('owner,member', [
        ('java/lang/System', 'getenv'),
        ('java/lang/System', 'setOut'),
        ('java/lang/System', 'getProperties'),
        ('java/lang/Class', 'forName'),
        ('java/lang/Class', 'getDeclaredMethods'),
        ('java/lang/Runtime', 'exit'),
        ('robocode/RobocodeFileOutputStream', 'registerDataDirectory'),
    ])
    def test_never_waived_member(self, owner, member):
        assert self._scan_legacy(members=[(owner, member, '()V')]) != []


class TestScannerBlindSpots:
    """Issue #86 / review finding 12: parser blind spots."""

    def _robot_jar(self, **kwargs):
        kwargs.setdefault('name', 'fixtures/Robot')
        kwargs.setdefault('super_name', 'robocode/AdvancedRobot')
        kwargs.setdefault('declared_methods', [('<init>', '()V')])
        kwargs.setdefault('method_access', 0x0001)
        return _build_jar([
            ('fixtures/Robot.class', _class_bytes(**kwargs)),
            ('fixtures/Robot.properties',
             b'robot.classname=fixtures.Robot\n'),
        ])

    def test_well_formed_robot_passes(self):
        assert scan_jar_bytes(self._robot_jar()) == []

    def test_spi_service_entry_rejected(self):
        cls, props = _benign_class_and_props()
        data = _build_jar([
            ('fixtures/BenignUtilRobot.class', cls),
            ('fixtures/BenignUtilRobot.properties', props),
            ('META-INF/services/java.nio.charset.spi.CharsetProvider',
             b'fixtures.Evil\n'),
        ])
        findings = scan_jar_bytes(data)
        assert any('SPI service entry' in f for f in findings), findings

    @pytest.mark.parametrize('entry', [
        'libevil.so', 'evil.dll', 'evil.dylib', 'evil.jnilib',
    ])
    def test_native_library_entry_rejected(self, entry):
        cls, props = _benign_class_and_props()
        data = _build_jar([
            ('fixtures/BenignUtilRobot.class', cls),
            ('fixtures/BenignUtilRobot.properties', props),
            (entry, b'\x7fELF'),
        ])
        findings = scan_jar_bytes(data)
        assert any('native library entry' in f for f in findings), findings

    def test_future_class_version_rejected(self):
        findings = scan_jar_bytes(self._robot_jar(major=66))
        assert any('class-file version' in f for f in findings), findings

    def test_preview_class_rejected(self):
        findings = scan_jar_bytes(self._robot_jar(minor=0xFFFF))
        assert any('class-file version' in f for f in findings), findings

    def test_abstract_robot_rejected(self):
        findings = scan_jar_bytes(
            self._robot_jar(access_flags=0x0421))
        assert any('is abstract' in f for f in findings), findings

    def test_non_public_robot_rejected(self):
        findings = scan_jar_bytes(
            self._robot_jar(access_flags=0x0020))
        assert any('is not public' in f for f in findings), findings

    def test_no_public_no_arg_constructor_rejected(self):
        findings = scan_jar_bytes(
            self._robot_jar(method_access=0x0002))
        assert any('no public no-arg constructor' in f
                   for f in findings), findings

    def test_findings_are_capped(self):
        findings = _scan_refs(class_refs=[
            f'java/net/Evil{i}' for i in range(80)])
        assert len(findings) == 51, findings
        assert 'more findings' in findings[-1]


class TestUnreadableEntries:
    """Malformed zip entries are findings (400), never exceptions
    escaping to a 500."""

    def test_corrupt_deflate_entry_rejected(self):
        class_bytes, props = _benign_class_and_props()
        data = bytearray(_build_jar([
            ('fixtures/BenignUtilRobot.properties', props),
            ('fixtures/BenignUtilRobot.class', class_bytes),
        ]))
        # Flip bytes inside the first entry's compressed stream.
        for i in range(60, 90):
            data[i] ^= 0xFF
        findings = scan_jar_bytes(bytes(data))
        assert findings
        assert 'unreadable jar entry' in findings[0]

    def test_unsupported_compression_method_rejected(self):
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, 'w', zipfile.ZIP_STORED) as zf:
            zf.writestr('a/b.properties', 'robot.classname=a.B\n')
        data = bytearray(buf.getvalue())
        data[8:10] = (99).to_bytes(2, 'little')  # local header method
        central = data.find(b'PK\x01\x02')
        data[central + 10:central + 12] = (99).to_bytes(2, 'little')
        findings = scan_jar_bytes(bytes(data))
        assert findings
        assert 'unreadable jar entry' in findings[0]
