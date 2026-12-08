"""Static security scan for submitted robot jars.

A submitted robot is a jar of arbitrary third-party Java code, and the
system runs it. This module is the gate at the submission boundary: it
inspects the uploaded jar *without loading any of its code* and rejects
jars that reference dangerous APIs or break structural limits. It runs
in robot-service at upload time, before the robot row is saved and
before the RobotCreated event is emitted.

The scan parses each .class file's constant pool (properly, not with a
raw byte search) and matches what the class actually references:
class names, method/field references, and methods declared native.
String literals are *not* references — a robot that merely mentions
``java/io/File`` in a string is not flagged.

Limits of this check — a gate, not a guarantee (say so, because it
matters for what comes next):
- Reflection with names assembled at runtime is invisible to a static
  scan: the denylist only sees literal references in the constant pool.
- Obfuscated or encrypted payloads decrypted at runtime are invisible.
- Pure-computation abuse (spin loops, huge plain allocations) is
  not detectable here. Thread creation is denylisted by reference
  (``java/lang/Thread``, executors, timers, parallel streams, the
  ForkJoin common-pool doors in ``StreamSupport`` /
  ``ConcurrentHashMap`` bulk operations, ``EventQueue``, and
  declared ``finalize()``), but that only sees literal references,
  like everything else here.
- Logic-level cheating that stays inside the public Robocode API is
  out of scope.
The runtime backstop is the engine's allowlist classloader
(AllowlistClassLoader, issue #86): classes this scan never named
still cannot load in a battle. Neither layer makes Phase 1
strictly anti-cheating; that needs Phase 2 out-of-process robots.
"""

import io
import logging
import multiprocessing
import os
import struct
import threading
import time
import zipfile
import zlib
from concurrent.futures import ProcessPoolExecutor
from concurrent.futures.process import BrokenProcessPool

logger = logging.getLogger(__name__)

MAX_JAR_BYTES = 1_048_576
MAX_TOTAL_UNCOMPRESSED_BYTES = 10 * 1_048_576
MAX_ENTRIES = 5000
# Backstop (#146): the size caps above bound the work a scan can do,
# but if some future parsing path turns super-linear on a crafted
# jar, reject it instead of running forever. Generous versus a
# legitimate scan, which is well under a second. Scans run in a
# separate process pool (#247) so even a slow scan holds no GIL in
# the request process; the pool timeout below is the outer bound.
MAX_SCAN_SECONDS = 10.0
# Scan-pool size (JAR_SCAN_WORKERS; 0 scans in-process, for dev or
# debugging). Queued+running scans are bounded to a small multiple
# of the pool so an upload burst gets a fast 429 instead of an
# unbounded queue of request threads waiting on scans.
DEFAULT_SCAN_WORKERS = 2
MAX_SCAN_WORKERS = 8
SCAN_QUEUE_PER_WORKER = 4
# Length caps (issue #156), mirrored in the engine RobotLoader:
# an unbounded robot.version flows into displayName/scan events/
# battle_started and can push every recording line over the
# validator's line cap.
MAX_CLASSNAME_CHARS = 128
MAX_VERSION_CHARS = 64

_ROBOT_BASE_CLASSES = frozenset({
    'robocode/Robot',
    'robocode/AdvancedRobot',
    'robocode/JuniorRobot',
    'robocode/TeamRobot',
    'robocode/Droid',
    'robocode/BorderSentry',
})

# Legacy data-file classes waived only for admin legacy imports
# (reviewed #105; each waiver justified, none removed because
# curated bots in the live ladder use them and the sandbox +
# allowlist classloader + UID firewall contain the file access):
# curated RoboRumble bots read/write their Robocode data directory
# with these. Public uploads stay strict. Network, thread and
# reflection references are never waived. Formatter is waived
# only as a class reference (data-file formatting); its file
# constructors remain reachable only inside the sandbox.
_LEGACY_IMPORT_WAIVED_CLASSES = frozenset({
    'java/io/File',
    'java/io/FileInputStream',
    'java/io/FileOutputStream',
    'java/io/FileReader',
    'java/io/FileWriter',
    'java/io/RandomAccessFile',
    'java/io/ObjectInputStream',
    'java/io/ObjectOutputStream',
    # The interfaces those streams implement: a legacy bot that
    # passes its data stream around as ObjectInput/ObjectOutput
    # (XanderCat) is the same data-file use.
    'java/io/ObjectInput',
    'java/io/ObjectOutput',
    'java/util/Formatter',
})

# Exact class names whose mere reference is a rejection (inner
# classes of these count too: ProcessHandle$Info is ProcessHandle).
# java/io is split deliberately: file/fd/console/deserialization
# classes are denied, while in-memory and wrapping streams
# (ByteArray*, StringReader/Writer, Buffered*, Data*Stream,
# Filter*, Piped*, Pushback*, SequenceInputStream,
# InputStreamReader/OutputStreamWriter, CharArray*) stay allowed,
# as do PrintStream/PrintWriter themselves — only their file
# constructors are denied, by descriptor rule below, so System.out
# keeps working.
_DENYLIST_CLASSES = frozenset({
    # java/io: filesystem, file descriptors, console, serialization
    'java/io/File',
    'java/io/FileInputStream',
    'java/io/FileOutputStream',
    'java/io/FileReader',
    'java/io/FileWriter',
    'java/io/RandomAccessFile',
    'java/io/Console',
    'java/io/FileDescriptor',
    'java/io/FilePermission',
    'java/io/FileFilter',
    'java/io/FilenameFilter',
    'java/io/ObjectInputStream',
    'java/io/ObjectOutputStream',
    'java/io/ObjectStreamClass',
    'java/io/ObjectStreamField',
    'java/io/ObjectInput',
    'java/io/ObjectOutput',
    'java/io/ObjectInputValidation',
    'java/io/Externalizable',
    # Other filesystem reach: Formatter(String) writes a file,
    # ZipFile/JarFile(String) reads any jar on disk (opponent theft).
    'java/util/Formatter',
    'java/util/zip/ZipFile',
    'java/util/jar/JarFile',
    'java/util/jar/JarURLConnection',
    # Threads and process/JVM control. Concurrent collections,
    # locks and atomics stay allowed; anything that starts work on
    # another thread is denied (see _is_denied_class for the
    # Executor*/ForkJoin* family in java/util/concurrent).
    # StreamSupport's only factories take a parallel flag and run
    # on the ForkJoin common pool when it is set (the descriptor
    # cannot distinguish true from false, so the class goes);
    # EventQueue.invokeLater runs robot code on the AWT dispatch
    # thread. Both escape the robot thread-group CPU accounting.
    'java/lang/Thread',
    'java/lang/ThreadGroup',
    'java/util/Timer',
    'java/util/TimerTask',
    'java/util/stream/StreamSupport',
    # Gatherers.mapConcurrent (JDK 24+) runs tasks on virtual
    # threads outside the robot's ThreadGroup, escaping the
    # per-turn CPU accounting; Gatherer goes too, so a descriptor
    # naming the gatherer type cannot smuggle one in. The sandbox
    # runs a newer JDK than the class-version cap, and a class
    # compiled -source/-target 21 without --release can still
    # reference these APIs (cross-repo engine advisory
    # GHSA-97x2-pr5f-f9hp; the engine loader mirrors this).
    'java/util/stream/Gatherers',
    'java/util/stream/Gatherer',
    'java/awt/EventQueue',
    'java/lang/Process',
    'java/lang/ProcessBuilder',
    'java/lang/ProcessHandle',
    'java/lang/ClassLoader',
    # Reflection-equivalents that need no java/lang/reflect.
    'java/util/ServiceLoader',
    'java/lang/invoke/VarHandle',
    # StackWalker hands robot code live Class objects for engine
    # frames (issue #156; allowlist loader mirrors this).
    'java/lang/StackWalker',
    'sun/misc/Unsafe',
    'jdk/internal/misc/Unsafe',
})

# Any referenced class under one of these packages is a rejection:
# network (incl. NIO channels and javax/net), filesystem, reflection
# and its equivalents (beans Statement/XMLDecoder, scripting, JMX,
# JDBC driver loading, JNDI, RMI, XML parsers with XXE), JDK
# internals, and the engine's own internals (parent-first delegation
# would resolve lucasslf/battle_engine/* and the robot peer
# interfaces to the real engine classes).
_DENYLIST_CLASS_PREFIXES = (
    'java/net/',
    'javax/net/',
    'java/nio/file/',
    'java/nio/channels/',
    'java/lang/reflect/',
    'java/beans/',
    'javax/script/',
    'javax/management/',
    'java/lang/management/',
    'java/sql/',
    'javax/naming/',
    'java/rmi/',
    'javax/xml/',
    'jdk/',
    'sun/',
    'com/sun/',
    'lucasslf/battle_engine/',
    'robocode/robotinterfaces/',
)

# Benign classes inside denied prefixes. reflect/Array is a
# dynamic-array utility (PulsarMax). The java/beans property-change event
# classes are plain listener plumbing; the rest of java/beans
# (Statement, Expression, XMLDecoder, Beans.instantiate) invokes
# methods by name and stays denied.
_ALLOWED_PREFIX_CLASSES = frozenset({
    'java/lang/reflect/Array',
    'java/beans/PropertyChangeListener',
    'java/beans/PropertyChangeEvent',
    'java/beans/IndexedPropertyChangeEvent',
    'java/beans/PropertyChangeSupport',
    'java/beans/VetoableChangeListener',
    'java/beans/VetoableChangeSupport',
    'java/beans/PropertyVetoException',
})


def _is_denied_class(cls):
    """True if a referenced class name is a rejection."""
    base = cls.split('$', 1)[0]
    if base in _ALLOWED_PREFIX_CLASSES:
        return False
    if base in _DENYLIST_CLASSES:
        return True
    if any(cls.startswith(prefix) for prefix in _DENYLIST_CLASS_PREFIXES):
        return True
    if cls.startswith('java/util/concurrent/'):
        simple = base.rsplit('/', 1)[-1]
        # Executor, ExecutorService, Executors, ThreadPoolExecutor,
        # ScheduledExecutorService, AbstractExecutorService, ... and
        # the ForkJoin family start threads; CompletableFuture and
        # FutureTask run work on them. Collections/locks/atomics in
        # the same package stay allowed.
        if ('Executor' in simple or simple.startswith('ForkJoin')
                or simple in ('CompletableFuture', 'FutureTask',
                               # ForkJoinTask subclasses: fork()
                               # runs them on the pool.
                               'RecursiveTask', 'RecursiveAction',
                               'CountedCompleter',
                               # SubmissionPublisher.offer() runs
                               # subscribers on the common pool
                               # (uncharged on JDK 25, where the
                               # workers sit in their own group);
                               # StructuredTaskScope forks virtual
                               # threads. Both escape the robot
                               # thread-group CPU accounting
                               # (GHSA-97x2-pr5f-f9hp).
                               'SubmissionPublisher',
                               'StructuredTaskScope')):
            return True
    return False


# (class, member) pairs whose reference is a rejection. System.out /
# System.err printing stays allowed.
# MethodHandles is a *member* rule, not a class rule: ordinary string
# concatenation compiles to invokedynamic whose bootstrap machinery
# references java/lang/invoke/MethodHandles (and its $Lookup) in the
# constant pool, so flagging the class itself would reject every robot
# that uses "+" on strings. Only an actual call to lookup() and friends
# is suspicious.
_DENYLIST_MEMBERS = frozenset({
    ('java/lang/System', 'exit'),
    ('java/lang/System', 'halt'),
    ('java/lang/System', 'load'),
    ('java/lang/System', 'loadLibrary'),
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
    ('java/lang/Class', 'forName'),
    ('java/lang/Class', 'getClassLoader'),
    ('java/lang/Class', 'newInstance'),
    ('java/lang/Class', 'getProtectionDomain'),
    # Class.getResource* on a bootstrap/engine class resolves
    # against the engine classpath, bypassing the loader's
    # jar-only resource override (issue #156).
    ('java/lang/Class', 'getResource'),
    ('java/lang/Class', 'getResourceAsStream'),
    # JVM-global defaults are a cross-robot covert channel and a
    # determinism hazard for default-locale formatting.
    ('java/util/Locale', 'setDefault'),
    ('java/util/TimeZone', 'setDefault'),
    ('java/lang/ClassLoader', 'defineClass'),
    ('java/lang/Thread', 'getContextClassLoader'),
    ('java/lang/Thread', 'setContextClassLoader'),
    ('java/lang/invoke/MethodHandles', 'lookup'),
    ('java/lang/invoke/MethodHandles', 'publicLookup'),
    ('java/lang/invoke/MethodHandles', 'privateLookupIn'),
    # Runtime is member-level: legit bots query freeMemory() etc.
    # (SilverSurfer, X2); only process/native/shutdown hooks are out.
    ('java/lang/Runtime', 'exec'),
    ('java/lang/Runtime', 'exit'),
    ('java/lang/Runtime', 'halt'),
    ('java/lang/Runtime', 'gc'),
    ('java/lang/Runtime', 'load'),
    ('java/lang/Runtime', 'loadLibrary'),
    ('java/lang/Runtime', 'addShutdownHook'),
    # Public static in the engine API: registering an arbitrary
    # directory would let the "checked" data stream write there.
    ('robocode/RobocodeFileOutputStream', 'registerDataDirectory'),
})

# (class, member-name-prefix) rules: Class.getDeclared*/getField*/
# getMethod*/getConstructor* are reflection entry points, and
# Arrays.parallel* runs on the ForkJoin common pool.
_DENYLIST_MEMBER_PREFIXES = frozenset({
    ('java/lang/Class', 'getDeclared'),
    ('java/lang/Class', 'getField'),
    ('java/lang/Class', 'getMethod'),
    ('java/lang/Class', 'getConstructor'),
    ('java/util/Arrays', 'parallel'),
})

# Owners whose every explicit member reference is a rejection, while
# the class name itself is not: lambda/string-concat bootstrap
# descriptors legitimately name MethodHandles$Lookup, MethodHandle
# and MethodType, so only an actual call on them is suspicious.
_DENYLIST_MEMBER_OWNERS = frozenset({
    'java/lang/invoke/MethodHandles$Lookup',
    'java/lang/invoke/MethodHandle',
    'java/lang/invoke/MethodType',
})

# (class, member, descriptor) rules. PrintStream/PrintWriter are
# allowed as classes (System.out must pass); only the constructors
# that open a file by name/File are denied — the stream/writer
# constructors stay allowed. The Robocode file streams'
# FileDescriptor constructors write/close fd 1/2 directly.
_PRINT_FILE_CTOR_DESCRIPTORS = (
    '(Ljava/lang/String;)V',
    '(Ljava/lang/String;Ljava/lang/String;)V',
    '(Ljava/lang/String;Ljava/nio/charset/Charset;)V',
    '(Ljava/io/File;)V',
    '(Ljava/io/File;Ljava/lang/String;)V',
    '(Ljava/io/File;Ljava/nio/charset/Charset;)V',
)
_DENYLIST_MEMBER_DESCRIPTORS = frozenset(
    [(owner, '<init>', desc)
     for owner in ('java/io/PrintStream', 'java/io/PrintWriter')
     for desc in _PRINT_FILE_CTOR_DESCRIPTORS]
    + [
        ('robocode/RobocodeFileOutputStream', '<init>',
         '(Ljava/io/FileDescriptor;)V'),
        ('robocode/RobocodeFileWriter', '<init>',
         '(Ljava/io/FileDescriptor;)V'),
    ]
)

# Legacy-import member waivers (admin legacy_import only): data-file
# PrintStream/PrintWriter constructors, plus the System.gc /
# System.getProperty / Runtime.gc calls curated bots make. Nothing
# else is waived — in particular not getenv/setOut, threads,
# network or reflection.
_LEGACY_IMPORT_WAIVED_MEMBERS = frozenset({
    ('java/lang/System', 'gc'),
    ('java/lang/System', 'getProperty'),
    ('java/lang/Runtime', 'gc'),
})
_LEGACY_IMPORT_WAIVED_MEMBER_DESCRIPTORS = frozenset(
    (owner, '<init>', desc)
    for owner in ('java/io/PrintStream', 'java/io/PrintWriter')
    for desc in _PRINT_FILE_CTOR_DESCRIPTORS
)


# ConcurrentHashMap bulk operations (forEach/search/reduce and the
# Key/Value/Entry and ToDouble/Long/Int variants) take a
# parallelism threshold as their first argument and run on the
# ForkJoin common pool past it — uncharged CPU outside the robot's
# thread group. The threshold-first descriptor '(J...' is what
# separates them from the sequential Map operations
# (forEach(BiConsumer), replaceAll, compute*), which stay allowed.
_CONCURRENT_HASH_MAP = 'java/util/concurrent/ConcurrentHashMap'
_CHM_BULK_MEMBER_PREFIXES = ('forEach', 'search', 'reduce')


def _is_chm_bulk_member(member, descriptor):
    """True if name+descriptor spell a CHM bulk operation."""
    return (descriptor.startswith('(J')
            and member.startswith(_CHM_BULK_MEMBER_PREFIXES))


def _denied_member(owner, member, descriptor):
    """True if a member reference is a rejection.

    Returns 'descriptor' when the match is a descriptor rule (so the
    finding can name the exact constructor), True for other rules,
    False when allowed. Parallel streams run on the common pool:
    Collection.parallelStream() (any owner) and
    java/util/stream/*.parallel().
    """
    if (owner, member, descriptor) in _DENYLIST_MEMBER_DESCRIPTORS:
        return 'descriptor'
    if owner in _DENYLIST_MEMBER_OWNERS:
        return True
    if (owner, member) in _DENYLIST_MEMBERS:
        return True
    if any(owner == cls and member.startswith(prefix)
           for cls, prefix in _DENYLIST_MEMBER_PREFIXES):
        return True
    if member == 'parallelStream':
        return True
    if member == 'parallel' and owner.startswith('java/util/stream/'):
        return True
    if owner == _CONCURRENT_HASH_MAP \
            and _is_chm_bulk_member(member, descriptor):
        return True
    return False


def _inherits_concurrent_hash_map(owner, parsed_by_name):
    """True if a jar class inherits ConcurrentHashMap.

    A subclass calling the inherited bulk operation names itself
    as the member owner (``this.forEach(1, ...)``), so the direct
    owner check in _denied_member would miss it; walk the jar's
    superclass chain to the JDK class.
    """
    seen = set()
    current = owner.split('$', 1)[0]
    while current in parsed_by_name and current not in seen:
        seen.add(current)
        super_name = parsed_by_name[current].super_name
        if super_name == _CONCURRENT_HASH_MAP:
            return True
        current = super_name
    return False


_NATIVE_FLAG = 0x0100
_READ_CHUNK = 65536


class RejectedJarError(ValueError):
    """Raised when a submitted jar fails the security scan."""


class ScanBusyError(Exception):
    """Raised when the scan pool's bounded queue is full (#247).
    The jar was not scanned; the caller should ask for a retry,
    not treat the jar as rejected."""


class ScanTimeoutError(Exception):
    """Raised when a scan exceeds its pool timeout (#247). The jar
    was not cleared, so the upload fails closed, but as a retryable
    server-side condition rather than a rejection of the jar."""


class _ClassInfo:
    """What one .class file references, from its constant pool."""

    __slots__ = ('name', 'super_name', 'classes', 'members',
                 'native_methods', 'major', 'minor', 'access_flags',
                 'methods')

    def __init__(self, name, super_name, classes, members,
                 native_methods, major=0, minor=0, access_flags=0,
                 methods=()):
        self.name = name
        self.super_name = super_name
        self.classes = classes
        self.members = members
        self.native_methods = native_methods
        self.major = major
        self.minor = minor
        self.access_flags = access_flags
        # (access_flags, name, descriptor) per declared method.
        self.methods = methods


def _skip_members(data, pos, utf):
    """Skip a fields table, collecting what it references.

    Returns (position after it, descriptor constant-pool indices,
    classes named in field attributes): declared field descriptors
    name classes (a field of type java/io/File is a reference even
    with no Class constant), and so do Signature/annotation
    attributes (#162).
    """
    (count,) = struct.unpack_from('>H', data, pos)
    pos += 2
    descriptor_indices = []
    extra_classes = set()
    for _ in range(count):
        _access, _name_index, desc_index = struct.unpack_from(
            '>HHH', data, pos)
        descriptor_indices.append(desc_index)
        pos += 6
        pos, classes = _parse_attributes(data, pos, utf)
        extra_classes.update(classes)
    return pos, descriptor_indices, extra_classes


def _descriptor_classes(descriptor):
    """Class names named by a field/method descriptor.

    Linear scan (#146): the obvious regex ``L([^;]+);`` backtracks
    quadratically on a descriptor of nothing but ``L`` characters —
    a 65,535-byte Utf8 entry (the class-file maximum) took ~26s, and
    a 1 MiB jar can carry ~150 such classes under the uncompressed
    cap. ``str.find`` never rescans: each search starts after the
    previous ``;``, and a descriptor with no ``;`` at all fails its
    first search and stops. The result matches the regex exactly,
    including malformed descriptors (``L;`` names nothing, ``LL;``
    names ``L``, an unterminated ``Lfoo`` names nothing).
    """
    classes = []
    pos = 0
    while True:
        start = descriptor.find('L', pos)
        if start < 0:
            return classes
        end = descriptor.find(';', start + 1)
        if end < 0:
            return classes
        if end > start + 1:
            classes.append(descriptor[start + 1:end])
        pos = end + 1


def _normalize_class_name(name):
    """Class-constant name to plain class name.

    Array class constants spell the element type as a descriptor
    (``[Ljava/lang/Thread;``); unwrap to the element class so the
    denylist sees it. Primitive arrays (``[I``) unwrap to a letter
    that matches nothing.
    """
    stripped = name.lstrip('[')
    if stripped.startswith('L') and stripped.endswith(';'):
        return stripped[1:-1]
    return stripped


def _signature_classes(signature):
    """Class names in a generic Signature attribute value.

    Signatures nest type arguments (``Ljava/util/List<Ljava/io/
    File;>;``), so the descriptor scan would capture a mangled
    outer name and miss the inner one. Linear scan: after ``L``,
    read the class-name charset until a terminator.
    """
    classes = []
    pos = 0
    while True:
        start = signature.find('L', pos)
        if start < 0:
            return classes
        end = start + 1
        while end < len(signature) and (
                signature[end].isalnum()
                or signature[end] in '/_$'):
            end += 1
        if end > start + 1:
            classes.append(signature[start + 1:end])
        pos = max(end, start + 1)


def _parse_element_value(payload, pos, utf, classes, depth=0):
    """One annotation element_value; returns the new position."""
    if depth > 32:
        raise ValueError('annotation nesting too deep')
    tag = chr(payload[pos])
    pos += 1
    if tag in 'BCDFIJSZs':
        return pos + 2  # const_value_index
    if tag == 'e':  # enum: type descriptor + constant name
        (type_index,) = struct.unpack_from('>H', payload, pos)
        classes.update(_descriptor_classes(utf(type_index)))
        return pos + 4
    if tag == 'c':  # class literal: descriptor
        (class_index,) = struct.unpack_from('>H', payload, pos)
        classes.update(_descriptor_classes(utf(class_index)))
        return pos + 2
    if tag == '@':
        return _parse_annotation(payload, pos, utf, classes, depth + 1)
    if tag == '[':
        (count,) = struct.unpack_from('>H', payload, pos)
        pos += 2
        for _ in range(count):
            pos = _parse_element_value(
                payload, pos, utf, classes, depth + 1)
        return pos
    raise ValueError(f'invalid annotation element tag {tag!r}')


def _parse_annotation(payload, pos, utf, classes, depth=0):
    """One annotation; its type descriptor names a class (#162)."""
    if depth > 32:
        raise ValueError('annotation nesting too deep')
    (type_index, pair_count) = struct.unpack_from('>HH', payload, pos)
    pos += 4
    classes.update(_descriptor_classes(utf(type_index)))
    for _ in range(pair_count):
        pos += 2  # element_name_index
        pos = _parse_element_value(payload, pos, utf, classes, depth)
    return pos


def _parse_type_annotation(payload, pos, utf, classes):
    """One type annotation: variable target_info, type_path, then
    the annotation itself (JVMS 4.7.20)."""
    target_type = payload[pos]
    pos += 1
    if target_type in (0x00, 0x01, 0x16):
        pos += 1
    elif target_type in (0x10, 0x17, 0x42):
        pos += 2
    elif target_type in (0x11, 0x12):
        pos += 2
    elif target_type in (0x13, 0x14, 0x15):
        pass
    elif target_type in (0x40, 0x41):
        (table_length,) = struct.unpack_from('>H', payload, pos)
        pos += 2 + 6 * table_length
    elif target_type in (0x43, 0x44, 0x45, 0x46):
        pos += 2
    elif target_type in (0x47, 0x48, 0x49, 0x4A, 0x4B):
        pos += 3
    else:
        raise ValueError(
            f'invalid type annotation target {target_type:#x}')
    path_length = payload[pos]
    pos += 1 + 2 * path_length
    return _parse_annotation(payload, pos, utf, classes)


def _attribute_classes(name, payload, utf):
    """Classes named by one attribute's payload (#162).

    Annotations, annotation defaults, record components, generic
    signatures and local-variable type signatures can name a class
    that appears nowhere else in the constant pool. Attributes not
    listed here either reference classes through Class constants
    (Exceptions, InnerClasses, NestMembers, PermittedSubclasses --
    already counted) or name no classes.
    """
    classes = set()
    if name == 'Signature':
        (index,) = struct.unpack_from('>H', payload, 0)
        classes.update(_signature_classes(utf(index)))
    elif name in ('RuntimeVisibleAnnotations',
                  'RuntimeInvisibleAnnotations'):
        (count,) = struct.unpack_from('>H', payload, 0)
        pos = 2
        for _ in range(count):
            pos = _parse_annotation(payload, pos, utf, classes)
    elif name in ('RuntimeVisibleParameterAnnotations',
                  'RuntimeInvisibleParameterAnnotations'):
        pos = 1
        for _ in range(payload[0]):
            (count,) = struct.unpack_from('>H', payload, pos)
            pos += 2
            for _ in range(count):
                pos = _parse_annotation(payload, pos, utf, classes)
    elif name in ('RuntimeVisibleTypeAnnotations',
                  'RuntimeInvisibleTypeAnnotations'):
        (count,) = struct.unpack_from('>H', payload, 0)
        pos = 2
        for _ in range(count):
            pos = _parse_type_annotation(payload, pos, utf, classes)
    elif name == 'AnnotationDefault':
        _parse_element_value(payload, 0, utf, classes)
    elif name == 'Record':
        (count,) = struct.unpack_from('>H', payload, 0)
        pos = 2
        for _ in range(count):
            _name_index, desc_index = struct.unpack_from(
                '>HH', payload, pos)
            pos += 4
            classes.update(_descriptor_classes(utf(desc_index)))
            pos, nested = _parse_attributes(payload, pos, utf)
            classes.update(nested)
    elif name == 'LocalVariableTypeTable':
        (count,) = struct.unpack_from('>H', payload, 0)
        pos = 2
        for _ in range(count):
            # start_pc, length, name_index, signature_index, index
            (sig_index,) = struct.unpack_from('>H', payload, pos + 6)
            classes.update(_signature_classes(utf(sig_index)))
            pos += 10
    elif name == 'Code':
        # max_stack, max_locals, code, exception table, attributes.
        (code_length,) = struct.unpack_from('>I', payload, 4)
        pos = 8 + code_length
        (exception_count,) = struct.unpack_from('>H', payload, pos)
        pos += 2 + 8 * exception_count
        _pos, nested = _parse_attributes(payload, pos, utf)
        classes.update(nested)
    return classes


def _parse_attributes(data, pos, utf):
    """An attributes table; returns (new position, classes named)."""
    (count,) = struct.unpack_from('>H', data, pos)
    pos += 2
    classes = set()
    for _ in range(count):
        (name_index, attr_len) = struct.unpack_from('>HI', data, pos)
        pos += 6
        payload = data[pos:pos + attr_len]
        if len(payload) != attr_len:
            raise ValueError('truncated attribute')
        classes.update(
            _attribute_classes(utf(name_index), payload, utf))
        pos += attr_len
    return pos, classes


def _parse_class(data):
    """Parse a .class file far enough to list what it references.

    Returns a _ClassInfo. Raises ValueError on malformed input. Never
    executes anything.
    """
    try:
        return _parse_class_unsafe(data)
    except (struct.error, IndexError, UnicodeDecodeError,
            RecursionError) as err:
        raise ValueError(f'invalid class file ({err})')


def _parse_class_unsafe(data):
    if len(data) < 10 or data[:4] != b'\xca\xfe\xba\xbe':
        raise ValueError('invalid class file (bad magic)')
    pos = 4
    minor, major, cp_count = struct.unpack_from('>HHH', data, pos)
    pos += 6

    utf8 = {}
    classes = {}  # constant-pool index -> name index
    refs = []  # (class index, name-and-type index)
    refs_by_index = {}  # constant-pool index -> ref, for MethodHandles
    method_handle_targets = []  # ref indices named by MethodHandles
    name_and_type = {}  # constant-pool index -> (name index, descriptor index)
    method_type_descriptors = []  # descriptor indices of MethodType constants
    i = 1
    while i < cp_count:
        tag = data[pos]
        pos += 1
        if tag == 1:  # Utf8
            (length,) = struct.unpack_from('>H', data, pos)
            pos += 2
            utf8[i] = data[pos:pos + length].decode('utf-8', errors='replace')
            pos += length
        elif tag == 7:  # Class
            (name_index,) = struct.unpack_from('>H', data, pos)
            pos += 2
            classes[i] = name_index
        elif tag == 8:  # String
            pos += 2
        elif tag in (9, 10, 11):  # Fieldref / Methodref / InterfaceMethodref
            (class_index, nt_index) = struct.unpack_from('>HH', data, pos)
            pos += 4
            refs.append((class_index, nt_index))
            refs_by_index[i] = (class_index, nt_index)
        elif tag == 12:  # NameAndType
            (name_index, desc_index) = struct.unpack_from('>HH', data, pos)
            pos += 4
            name_and_type[i] = (name_index, desc_index)
        elif tag in (3, 4):  # Integer / Float
            pos += 4
        elif tag in (5, 6):  # Long / Double: occupy two slots
            pos += 8
            i += 1
        elif tag == 15:  # MethodHandle: kind + reference index
            # Resolve the target into the member set (#162): a
            # handle to a denied member is a reference to it even
            # with no invoke instruction naming it.
            (ref_index,) = struct.unpack_from('>H', data, pos + 1)
            method_handle_targets.append(ref_index)
            pos += 3
        elif tag == 16:  # MethodType
            (desc_index,) = struct.unpack_from('>H', data, pos)
            pos += 2
            method_type_descriptors.append(desc_index)
        elif tag in (17, 18):  # Dynamic / InvokeDynamic
            pos += 4
        elif tag in (19, 20):  # Module / Package
            pos += 2
        else:
            raise ValueError(f'invalid class file (unknown constant pool tag {tag})')
        i += 1

    def _utf(index):
        return utf8.get(index, '')

    def _class_name(index):
        name_index = classes.get(index)
        return utf8.get(name_index, '') if name_index else ''

    access_flags, this_class, super_class = struct.unpack_from('>HHH', data, pos)
    pos += 6
    class_name = _class_name(this_class)
    super_name = _class_name(super_class) if super_class else None

    (iface_count,) = struct.unpack_from('>H', data, pos)
    pos += 2 + 2 * iface_count

    pos, declared_descriptors, attribute_classes = _skip_members(
        data, pos, _utf)  # fields

    (method_count,) = struct.unpack_from('>H', data, pos)
    pos += 2
    native_methods = []
    methods = []
    for _ in range(method_count):
        (m_access, m_name_index, m_desc_index) = struct.unpack_from('>HHH', data, pos)
        pos += 6
        declared_descriptors.append(m_desc_index)
        methods.append((m_access, _utf(m_name_index), _utf(m_desc_index)))
        if m_access & _NATIVE_FLAG:
            native_methods.append(_utf(m_name_index) + _utf(m_desc_index))
        pos, method_attribute_classes = _parse_attributes(
            data, pos, _utf)
        attribute_classes.update(method_attribute_classes)

    # Class-level attributes (annotations, Record, Signature,
    # BootstrapMethods, ...). Absent only in truncated files.
    if pos < len(data):
        _pos, class_attribute_classes = _parse_attributes(
            data, pos, _utf)
        attribute_classes.update(class_attribute_classes)

    # Referenced classes come from Class constants (array constants
    # unwrapped) and from every descriptor that names classes:
    # NameAndType descriptors (so a call whose return/parameter type
    # is a denied class counts, e.g. getDataFile() returning File),
    # MethodType constants, and declared field/method descriptors.
    referenced_classes = {
        _normalize_class_name(_class_name(index)) for index in classes
    }
    referenced_classes.update(attribute_classes)
    # Dedupe by constant-pool index before scanning (#146): tens of
    # thousands of NameAndType/field/method entries can all point at
    # one 65k descriptor, and rescanning it per reference would
    # multiply the work far past the class file's own size. Distinct
    # descriptors are bounded by the Utf8 bytes in the jar, which the
    # uncompressed-size cap already bounds.
    descriptor_indices = {
        desc_index for _name_index, desc_index in name_and_type.values()
    }
    descriptor_indices.update(method_type_descriptors)
    descriptor_indices.update(declared_descriptors)
    for desc_index in descriptor_indices:
        referenced_classes.update(_descriptor_classes(_utf(desc_index)))
    members = set()
    # MethodHandle targets join the member set (#162); BootstrapMethods
    # arguments that are handles are covered by the same constants.
    all_refs = list(refs)
    for ref_index in method_handle_targets:
        target = refs_by_index.get(ref_index)
        if target is not None:
            all_refs.append(target)
    for class_index, nt_index in all_refs:
        nt = name_and_type.get(nt_index)
        if nt:
            members.add((
                _normalize_class_name(_class_name(class_index)),
                _utf(nt[0]),
                _utf(nt[1]),
            ))

    return _ClassInfo(class_name, super_name, referenced_classes,
                      members, native_methods, major, minor,
                      access_flags, methods)


class _OverBudget(Exception):
    """An entry decompresses past the remaining uncompressed budget."""


def _read_entry_capped(zf, info, budget):
    """Read one zip entry, aborting if it expands past ``budget`` bytes.

    The central-directory file_size header can lie, so the cap is
    enforced on bytes actually produced, not on the header.
    Returns (bytes, bytes read). Raises _OverBudget on breach.
    """
    chunks = []
    total = 0
    with zf.open(info, 'r') as stream:
        while True:
            chunk = stream.read(_READ_CHUNK)
            if not chunk:
                break
            total += len(chunk)
            if total > budget:
                raise _OverBudget()
            chunks.append(chunk)
    return b''.join(chunks), total


def _java_trim(value):
    """java.lang.String.trim(): strip chars <= U+0020 from both ends.

    Python's str.strip() strips more (unicode spaces), which would
    make the scanner and the engine disagree on the classname.
    """
    start = 0
    end = len(value)
    while start < end and ord(value[start]) <= 0x20:
        start += 1
    while end > start and ord(value[end - 1]) <= 0x20:
        end -= 1
    return value[start:end]


def _properties_logical_lines(text):
    """Yield logical lines the way java.util.Properties' LineReader
    does for load(InputStream): leading whitespace (space/tab/form
    feed) skipped, '#'/'!' comment lines dropped, a line ending in
    an odd number of backslashes continues onto the next line (whose
    leading whitespace is skipped)."""
    pos = 0
    end = len(text)
    while True:
        line = []
        skip_white_space = True
        is_comment = False
        is_new_line = True
        appended_line_begin = False
        preceding_backslash = False
        skip_lf = False
        while True:
            if pos >= end:
                if not line or is_comment:
                    return
                if preceding_backslash:
                    line.pop()
                yield ''.join(line)
                return
            char = text[pos]
            pos += 1
            if skip_lf:
                skip_lf = False
                if char == '\n':
                    continue
            if skip_white_space:
                if char in ' \t\f':
                    continue
                if not appended_line_begin and char in '\r\n':
                    continue
                skip_white_space = False
                appended_line_begin = False
            if is_new_line:
                is_new_line = False
                if char in '#!':
                    is_comment = True
                    continue
            if char not in '\r\n':
                line.append(char)
                preceding_backslash = (
                    char == '\\' and not preceding_backslash)
            elif is_comment or not line:
                is_comment = False
                is_new_line = True
                skip_white_space = True
                line = []
            elif preceding_backslash:
                line.pop()
                skip_white_space = True
                appended_line_begin = True
                preceding_backslash = False
                if char == '\r':
                    skip_lf = True
            else:
                yield ''.join(line)
                break


def _properties_load_convert(text):
    """java.util.Properties.loadConvert: resolve backslash escapes.

    \\uXXXX is exactly four hex digits (a second 'u' is malformed,
    unlike Java source); malformed escapes raise ValueError, as
    Properties.load throws IllegalArgumentException. \\t/\\r/\\n/\\f
    are control chars; any other escaped char is itself.
    """
    out = []
    pos = 0
    while pos < len(text):
        char = text[pos]
        pos += 1
        if char != '\\':
            out.append(char)
            continue
        if pos >= len(text):
            raise ValueError('malformed properties escape at end of line')
        char = text[pos]
        pos += 1
        if char == 'u':
            digits = text[pos:pos + 4]
            if len(digits) != 4 or any(
                    digit not in '0123456789abcdefABCDEF'
                    for digit in digits):
                raise ValueError('malformed \\uXXXX encoding in .properties')
            out.append(chr(int(digits, 16)))
            pos += 4
        elif char == 't':
            out.append('\t')
        elif char == 'r':
            out.append('\r')
        elif char == 'n':
            out.append('\n')
        elif char == 'f':
            out.append('\f')
        else:
            out.append(char)
    return ''.join(out)


def _parse_properties(data):
    """Parse .properties bytes exactly as the engine will:
    java.util.Properties.load(InputStream) semantics — ISO-8859-1
    bytes, continuations, escapes, duplicate keys last-wins.
    Raises ValueError on a malformed \\uXXXX escape."""
    props = {}
    for line in _properties_logical_lines(data.decode('iso-8859-1')):
        limit = len(line)
        key_len = 0
        value_start = limit
        has_separator = False
        preceding_backslash = False
        while key_len < limit:
            char = line[key_len]
            if char in '=:' and not preceding_backslash:
                value_start = key_len + 1
                has_separator = True
                break
            if char in ' \t\f' and not preceding_backslash:
                value_start = key_len + 1
                break
            preceding_backslash = (
                char == '\\' and not preceding_backslash)
            key_len += 1
        while value_start < limit:
            char = line[value_start]
            if char not in ' \t\f':
                if not has_separator and char in '=:':
                    has_separator = True
                else:
                    break
            value_start += 1
        key = _properties_load_convert(line[:key_len])
        value = _properties_load_convert(line[value_start:])
        props[key] = value
    return props


def _manifest_has_class_path(data):
    """True if a MANIFEST.MF declares Class-Path in any section.

    URLClassLoader honours manifest Class-Path (including https:
    URLs and paths to other jars), which would load unscanned code.
    Continuation lines (a single leading space) are joined first,
    so a split attribute name or value still counts; the attribute
    name match is case-insensitive, as in java.util.jar.Manifest.
    """
    logical_lines = []
    for line in data.decode('iso-8859-1').splitlines():
        if line.startswith(' ') and logical_lines:
            logical_lines[-1] += line[1:]
        else:
            logical_lines.append(line)
    for line in logical_lines:
        name, sep, _value = line.partition(':')
        if sep and name.strip().lower() == 'class-path':
            return True
    return False


def _find_robot_properties(zf, infos_by_name=None, budget=None,
                           contents=None):
    """(name, props, bytes_read) of the one .properties declaring
    robot.classname, else (None, count, bytes_read).

    Every .properties entry counts, including ones under a
    <Robot>.data/ directory: the engine considers them all, so the
    scanner must too, or a second declaration could make the engine
    instantiate a different class than the one validated. Jars
    legitimately carry other .properties files (Tomcat bundles a
    Gradle cache.properties); only files declaring a non-blank
    robot.classname count. Raises ValueError on a malformed
    .properties file, as the engine's Properties.load would throw.
    """
    found = []
    used_total = 0
    for name in zf.namelist():
        if not name.endswith('.properties'):
            continue
        if contents is not None:
            data = contents[name]
        elif infos_by_name is not None:
            data, used = _read_entry_capped(
                zf, infos_by_name[name], budget - used_total)
            used_total += used
        else:
            try:
                data = zf.read(name)
            except (zipfile.BadZipFile, RuntimeError,
                    NotImplementedError, EOFError, OSError,
                    zlib.error, KeyError) as err:
                raise ValueError(
                    f'unreadable jar entry {name!r}') from err
        try:
            props = _parse_properties(data)
        except ValueError as err:
            raise ValueError(f'invalid .properties file {name}: {err}')
        classname = props.get('robot.classname')
        if classname is not None and _java_trim(classname):
            found.append((name, props))
    if len(found) != 1:
        return None, len(found), used_total
    return found[0][0], found[0][1], used_total


MAX_FINDINGS = 50
# The engine runs Java 21; a newer (or preview) class file passes
# upload only to fail at battle time.
MAX_CLASS_MAJOR = 65
_NATIVE_EXTENSIONS = ('.so', '.dll', '.dylib', '.jnilib')


def scan_jar_bytes(data, legacy_import=False):
    """Scan jar bytes; return a list of rejection reasons (empty = pass).

    Never executes jar code. Only reads the bytes given. Findings
    are capped: entry names flow into logs and error responses, and
    a 5000-class jar must not produce an unbounded list.
    """
    findings = _scan_jar_bytes(data, legacy_import=legacy_import)
    if len(findings) > MAX_FINDINGS:
        findings = findings[:MAX_FINDINGS] + [
            f'... and {len(findings) - MAX_FINDINGS} more findings']
    return findings


def _scan_jar_bytes(data, legacy_import=False):
    deadline = time.monotonic() + MAX_SCAN_SECONDS

    def _over_time_budget():
        return time.monotonic() > deadline

    def _time_budget_finding():
        return [f'jar scan exceeded the {MAX_SCAN_SECONDS:g} second '
                'time budget']

    if len(data) > MAX_JAR_BYTES:
        return [f'jar size {len(data)} exceeds the {MAX_JAR_BYTES} byte limit']
    try:
        zf = zipfile.ZipFile(io.BytesIO(data))
    except zipfile.BadZipFile:
        return ['not a valid jar file']

    with zf:
        infos = zf.infolist()
        # Mega bots legitimately bundle many classes/data files
        # (Hadur 316 entries, Saguaro 1489); size caps below are
        # the real zip-bomb guard, entry count is just sanity.
        max_entries = MAX_ENTRIES
        if len(infos) > max_entries:
            return [f'jar has {len(infos)} entries, over the {max_entries} limit']

        names = [info.filename for info in infos]
        seen_names = set()
        dupes = set()
        for name in names:
            if name in seen_names:
                dupes.add(name)
            seen_names.add(name)
        if dupes:
            return [f'duplicate entries: {", ".join(sorted(dupes))}']

        findings = []
        for name in names:
            if name.startswith('/') or '\\' in name or '..' in name.split('/'):
                findings.append(f"entry {name!r} is an absolute or parent path")
            if name.lower().endswith('.jar'):
                findings.append(f'nested jar entry {name!r}')
            if name.startswith('META-INF/services/') \
                    and not name.endswith('/'):
                # JDK SPI: trusted code (ServiceLoader, charset /
                # image providers) instantiates providers by name.
                findings.append(f'SPI service entry {name!r}')
            if name.lower() == 'meta-inf/index.list':
                # Jar index: URLClassLoader historically honoured
                # it by adding the indexed (sibling/absolute) jars
                # to the search path — unscanned code, same as
                # manifest Class-Path. Ignored at runtime since
                # JDK 18 (probe-verified on Temurin 21), but the
                # jar-only invariant should not depend on that.
                findings.append(
                    f'jar index entry {name!r} would load '
                    'unscanned code')
            if name.lower().endswith(_NATIVE_EXTENSIONS):
                findings.append(f'native library entry {name!r}')
            if name.startswith((
                'java/', 'javax/', 'jdk/', 'sun/', 'com/sun/',
                'robocode/', 'lucasslf/battle_engine/',
            )):
                findings.append(f"entry {name!r} shadows a JDK or engine class")
        if findings:
            return findings

        total_uncompressed = sum(info.file_size for info in infos)
        if total_uncompressed > MAX_TOTAL_UNCOMPRESSED_BYTES:
            return [
                'total uncompressed size '
                f'{total_uncompressed} exceeds the '
                f'{MAX_TOTAL_UNCOMPRESSED_BYTES} byte limit'
            ]

        budget = MAX_TOTAL_UNCOMPRESSED_BYTES
        # Stream-verify EVERY entry against the uncompressed
        # budget, not just classes/properties/manifest: the
        # central-directory file_size header can lie, and a data
        # entry that inflates huge is a runtime zip bomb when the
        # robot reads it as a resource. Contents are kept (the
        # budget bounds them at 10 MiB) and reused below.
        contents = {}
        for info in infos:
            if _over_time_budget():
                return _time_budget_finding()
            if info.filename.endswith('/'):
                continue
            try:
                entry_data, used = _read_entry_capped(
                    zf, info, budget)
            except _OverBudget:
                return ['total uncompressed size exceeds the '
                        f'{MAX_TOTAL_UNCOMPRESSED_BYTES} byte limit']
            except (zipfile.BadZipFile, RuntimeError,
                    NotImplementedError, EOFError, OSError,
                    zlib.error):
                # Corrupt deflate stream, bad CRC, encrypted entry,
                # or an unsupported compression method: a malformed
                # jar is a client error (400), not a 500.
                return [f'unreadable jar entry {info.filename!r}']
            budget -= used
            contents[info.filename] = entry_data

        # Manifest Class-Path would make URLClassLoader load
        # unscanned code (https: URLs, other jars on disk). The
        # manifest entry name match is case-insensitive.
        for name in names:
            if name.lower() != 'meta-inf/manifest.mf':
                continue
            if _manifest_has_class_path(contents[name]):
                findings.append(
                    f'manifest {name} declares Class-Path, which '
                    'would load unscanned code')
        if findings:
            return findings

        try:
            _, props, _used = _find_robot_properties(
                zf, contents=contents)
        except ValueError as err:
            return [str(err)]
        if props is None or isinstance(props, int):
            return [
                'jar must contain exactly one .properties file with '
                f'robot.classname, found {props}'
            ]
        # The engine trims the classname (String.trim); do the same
        # so both validate/instantiate the identical class.
        classname = _java_trim(props.get('robot.classname'))
        if len(classname) > MAX_CLASSNAME_CHARS:
            return [f'robot.classname over {MAX_CLASSNAME_CHARS} chars']
        version = _java_trim(props.get('robot.version') or '')
        if len(version) > MAX_VERSION_CHARS:
            return [f'robot.version over {MAX_VERSION_CHARS} chars']

        class_names = {
            name for name in names
            if name.endswith('.class') and not name.endswith('/')
        }
        robot_path = classname.replace('.', '/') + '.class'
        if robot_path not in class_names:
            return [
                f'robot.classname {classname} has no matching class '
                f'{robot_path} in the jar'
            ]

        # Parse every class once; the parsed info feeds the name check,
        # the superclass-chain check and the denylist scan.
        parsed = {}
        for entry in sorted(class_names):
            if _over_time_budget():
                return _time_budget_finding()
            try:
                parsed[entry] = _parse_class(contents[entry])
            except ValueError as err:
                findings.append(f'invalid class file {entry}: {err}')
        if findings:
            return findings

        for entry, info in parsed.items():
            expected = entry[:-len('.class')]
            if info.name != expected:
                findings.append(
                    f'class file {entry} declares class {info.name}'
                )
            if info.major > MAX_CLASS_MAJOR or info.minor == 0xFFFF:
                findings.append(
                    f'class file {entry} has class-file version '
                    f'{info.major}.{info.minor}, over the Java 21 '
                    f'({MAX_CLASS_MAJOR}) limit or a preview class')
        if findings:
            return findings

        # The engine instantiates the robot reflectively with no
        # setAccessible: it must be a public, concrete class with
        # a public no-arg constructor, or it passes upload and
        # fails at battle time.
        robot_info = parsed[robot_path]
        if robot_info.access_flags & 0x0400:  # ACC_ABSTRACT
            findings.append(f'robot class {classname} is abstract')
        if not robot_info.access_flags & 0x0001:  # ACC_PUBLIC
            findings.append(f'robot class {classname} is not public')
        if not any(name == '<init>' and descriptor == '()V'
                   and access & 0x0001
                   for access, name, descriptor in robot_info.methods):
            findings.append(
                f'robot class {classname} has no public '
                'no-arg constructor')
        if findings:
            return findings

        # The robot class must extend a Robocode robot base class,
        # directly or through intermediate classes inside the jar.
        current = robot_path
        seen = set()
        while True:
            if current in seen:
                findings.append(f'superclass cycle involving {current}')
                break
            seen.add(current)
            info = parsed[current]
            if info.super_name is None:
                findings.append(
                    f'robot class {classname} does not extend a '
                    'Robocode robot class'
                )
                break
            if info.super_name in _ROBOT_BASE_CLASSES:
                break
            super_path = info.super_name + '.class'
            if super_path not in parsed:
                findings.append(
                    f'robot class {classname} extends {info.super_name}, '
                    'which is not a Robocode robot class'
                )
                break
            current = super_path
        if findings:
            return findings

        parsed_by_name = {info.name: info for info in parsed.values()}
        for entry, info in sorted(parsed.items()):
            if _over_time_budget():
                return _time_budget_finding()
            for cls in sorted(info.classes):
                if legacy_import and cls.split('$', 1)[0] \
                        in _LEGACY_IMPORT_WAIVED_CLASSES:
                    continue
                if _is_denied_class(cls):
                    findings.append(f'references {cls}')
            for cls, member, descriptor in sorted(info.members):
                if legacy_import and (
                        (cls, member) in _LEGACY_IMPORT_WAIVED_MEMBERS
                        or (cls, member, descriptor)
                        in _LEGACY_IMPORT_WAIVED_MEMBER_DESCRIPTORS):
                    continue
                denied = _denied_member(cls, member, descriptor)
                if not denied \
                        and _is_chm_bulk_member(member, descriptor) \
                        and _inherits_concurrent_hash_map(
                            cls, parsed_by_name):
                    denied = True
                if denied == 'descriptor':
                    findings.append(
                        f'references {cls}.{member}{descriptor}')
                elif denied:
                    findings.append(f'references {cls}.{member}')
            for native in info.native_methods:
                findings.append(
                    f'declares native method {native} in {info.name}'
                )
            # A declared finalize() runs on the JVM Finalizer
            # thread — robot code outside its thread group and
            # CPU accounting, persisting across turns. Never
            # waived for legacy imports (thread escape, not a
            # data-file use).
            if any(name == 'finalize' and descriptor == '()V'
                   for _access, name, descriptor in info.methods):
                findings.append(
                    f'declares finalize() in {info.name}')
        return findings


# --- Scan process pool (#247) -------------------------------------
# The scan is pure-Python CPU work on attacker-supplied bytes; on a
# request thread it held the GIL against logins and jar downloads.
# It now runs in spawn-context child processes (spawn, not fork: the
# request process carries Kafka/DB threads whose locks a forked
# child must never inherit; the child imports only this module,
# which is stdlib-only). The waiting request thread releases the
# GIL, so other threads keep serving. scan_jar_bytes stays the pure
# function the pool (and unit tests) call directly.
_scan_pool = None
_scan_slots = None
_scan_pool_lock = threading.Lock()


def _scan_workers():
    try:
        workers = int(os.environ.get(
            'JAR_SCAN_WORKERS', DEFAULT_SCAN_WORKERS))
    except ValueError:
        workers = DEFAULT_SCAN_WORKERS
    return max(0, min(workers, MAX_SCAN_WORKERS))


def _scan_timeout_seconds():
    try:
        timeout = float(os.environ.get(
            'JAR_SCAN_TIMEOUT_SECONDS', MAX_SCAN_SECONDS + 5))
    except ValueError:
        timeout = MAX_SCAN_SECONDS + 5
    return max(0.0, timeout)


def _get_scan_pool(workers):
    global _scan_pool, _scan_slots
    with _scan_pool_lock:
        if _scan_pool is None:
            _scan_pool = ProcessPoolExecutor(
                max_workers=workers,
                mp_context=multiprocessing.get_context('spawn'))
            _scan_slots = threading.BoundedSemaphore(
                workers * SCAN_QUEUE_PER_WORKER)
        return _scan_pool, _scan_slots


def _reset_scan_pool(pool):
    global _scan_pool, _scan_slots
    with _scan_pool_lock:
        if _scan_pool is pool:
            _scan_pool = None
            _scan_slots = None
    try:
        pool.shutdown(wait=False, cancel_futures=True)
    except Exception:  # already broken; nothing to salvage
        pass


def _scan_jar_bytes_isolated(data, legacy_import=False):
    """scan_jar_bytes in the pool; ScanBusyError when the bounded
    queue is full, ScanTimeoutError past the pool timeout."""
    workers = _scan_workers()
    if workers <= 0:
        return scan_jar_bytes(data, legacy_import=legacy_import)
    pool, slots = _get_scan_pool(workers)
    if not slots.acquire(blocking=False):
        raise ScanBusyError('jar scanner queue is full')
    try:
        future = pool.submit(
            scan_jar_bytes, data, legacy_import=legacy_import)
        try:
            return future.result(timeout=_scan_timeout_seconds())
        except TimeoutError as error:
            # Fail closed: the jar was not cleared. The child keeps
            # its internal MAX_SCAN_SECONDS deadline, so the pool
            # slot frees shortly even if this scan is pathological.
            future.cancel()
            raise ScanTimeoutError(
                'jar scan exceeded its time budget') from error
        except BrokenProcessPool:
            # A child died (e.g. OOM-killed). Recreate the pool for
            # the next upload and scan this jar in-process once
            # rather than rejecting a possibly-legitimate upload;
            # the scan itself is unchanged and still time-bounded.
            logger.exception(
                'jar scan pool broke; falling back to in-process scan')
            _reset_scan_pool(pool)
            return scan_jar_bytes(data, legacy_import=legacy_import)
    finally:
        slots.release()


def scan_robot_jar(file, legacy_import=False):
    """Scan an uploaded jar (a Werkzeug FileStorage); reject it on hits.

    Reads at most MAX_JAR_BYTES + 1 bytes, then rewinds the stream so
    the caller can still save the file. Raises RejectedJarError with
    the flagged references on any finding.
    """
    data = file.read(MAX_JAR_BYTES + 1)
    try:
        file.seek(0)
    except (OSError, ValueError):
        raise RejectedJarError('uploaded file could not be re-read after scanning')
    if len(data) > MAX_JAR_BYTES:
        raise RejectedJarError(
            f'rejected: jar size exceeds the {MAX_JAR_BYTES} byte limit'
        )
    findings = _scan_jar_bytes_isolated(
        data, legacy_import=legacy_import)
    if findings:
        logger.warning(
            'rejected robot jar %s: %s', file.filename, '; '.join(findings)
        )
        raise RejectedJarError('rejected: ' + '; '.join(findings))
    if legacy_import:
        logger.warning(
            'legacy import scan accepted %s with data-file exception',
            file.filename)


def extract_robot_metadata(file):
    """Return {'classname', 'version_label', 'name'} from the jar's
    .properties file. Call after scan_robot_jar has passed; rewinds
    the stream so the caller can still save the file. Never executes
    jar code."""
    data = file.read(MAX_JAR_BYTES + 1)
    try:
        file.seek(0)
    except (OSError, ValueError):
        raise RejectedJarError('uploaded file could not be re-read')
    try:
        zf = zipfile.ZipFile(io.BytesIO(data))
    except zipfile.BadZipFile:
        raise RejectedJarError('not a valid jar file')
    with zf:
        _, props, _ = _find_robot_properties(zf)
        if props is None or isinstance(props, int):
            raise RejectedJarError(
                'jar must contain exactly one .properties file with '
                'robot.classname')
    classname = _java_trim(props.get('robot.classname') or '')
    if not classname:
        raise RejectedJarError('the .properties file has no robot.classname')
    if len(classname) > MAX_CLASSNAME_CHARS:
        raise RejectedJarError(
            f'robot.classname over {MAX_CLASSNAME_CHARS} chars')
    if len(_java_trim(props.get('robot.version') or '')) \
            > MAX_VERSION_CHARS:
        raise RejectedJarError(f'robot.version over {MAX_VERSION_CHARS} chars')
    return {
        'classname': classname,
        'version_label': _java_trim(props.get('robot.version') or '') or None,
        # Display name inferred from the class; owner can rename later.
        'name': classname.rsplit('.', 1)[-1],
    }
