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
- Pure-computation abuse (spin loops, thread creation, huge plain
  allocations) is not detectable here; ``java/lang/Thread`` is
  deliberately NOT denylisted in this slice.
- Logic-level cheating that stays inside the public Robocode API is
  out of scope.
Runtime sandboxing is a separate, later slice before the public ladder;
do not let this check's existence delay it.
"""

import io
import logging
import struct
import zipfile

logger = logging.getLogger(__name__)

MAX_JAR_BYTES = 1_048_576
MAX_TOTAL_UNCOMPRESSED_BYTES = 10 * 1_048_576
MAX_ENTRIES = 5000

_ROBOT_BASE_CLASSES = frozenset({
    'robocode/Robot',
    'robocode/AdvancedRobot',
    'robocode/JuniorRobot',
    'robocode/TeamRobot',
    'robocode/Droid',
    'robocode/BorderSentry',
})

# Exact class names whose mere reference is a rejection.
# Legacy data-file classes waived only for admin legacy imports:
# curated RoboRumble bots read/write their Robocode data directory
# with these. Public uploads stay strict.
_LEGACY_IMPORT_WAIVED_CLASSES = frozenset({
    'java/io/File',
    'java/io/FileInputStream',
    'java/io/FileOutputStream',
    'java/io/ObjectInputStream',
    'java/io/ObjectOutputStream',
})

_DENYLIST_CLASSES = frozenset({
    'java/io/File',
    'java/io/FileInputStream',
    'java/io/FileOutputStream',
    'java/io/RandomAccessFile',
    'java/io/ObjectInputStream',
    'java/lang/ProcessBuilder',
    'java/lang/ClassLoader',
    'sun/misc/Unsafe',
    'jdk/internal/misc/Unsafe',
})

# Any referenced class under one of these packages is a rejection.
_DENYLIST_CLASS_PREFIXES = (
    'java/net/',
    'java/nio/file/',
    'java/lang/reflect/',
)

# (class, member) pairs whose reference is a rejection. System.out /
# System.err printing stays allowed — only exit/halt/load are blocked.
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
    ('java/lang/Class', 'forName'),
    ('java/lang/ClassLoader', 'defineClass'),
    ('java/lang/invoke/MethodHandles', 'lookup'),
    ('java/lang/invoke/MethodHandles', 'publicLookup'),
    ('java/lang/invoke/MethodHandles', 'privateLookupIn'),
    # Runtime is member-level: legit bots query freeMemory() etc.
    # (SilverSurfer, X2); only process/native/shutdown hooks are out.
    ('java/lang/Runtime', 'exec'),
    ('java/lang/Runtime', 'halt'),
    ('java/lang/Runtime', 'load'),
    ('java/lang/Runtime', 'loadLibrary'),
    ('java/lang/Runtime', 'addShutdownHook'),
})

# reflect/Array is a benign dynamic-array utility (PulsarMax);
# the rest of java/lang/reflect/ stays denied.
_ALLOWED_REFLECT_CLASSES = frozenset({'java/lang/reflect/Array'})

_NATIVE_FLAG = 0x0100
_READ_CHUNK = 65536


class RejectedJarError(ValueError):
    """Raised when a submitted jar fails the security scan."""


class _ClassInfo:
    """What one .class file references, from its constant pool."""

    __slots__ = ('name', 'super_name', 'classes', 'members', 'native_methods')

    def __init__(self, name, super_name, classes, members, native_methods):
        self.name = name
        self.super_name = super_name
        self.classes = classes
        self.members = members
        self.native_methods = native_methods


def _skip_members(data, pos):
    """Skip a fields/methods table; return the position after it."""
    (count,) = struct.unpack_from('>H', data, pos)
    pos += 2
    for _ in range(count):
        pos += 6  # access_flags, name_index, descriptor_index
        (attr_count,) = struct.unpack_from('>H', data, pos)
        pos += 2
        for _ in range(attr_count):
            pos += 2  # attribute_name_index
            (attr_len,) = struct.unpack_from('>I', data, pos)
            pos += 4 + attr_len
    return pos


def _parse_class(data):
    """Parse a .class file far enough to list what it references.

    Returns a _ClassInfo. Raises ValueError on malformed input. Never
    executes anything.
    """
    try:
        return _parse_class_unsafe(data)
    except (struct.error, IndexError, UnicodeDecodeError) as err:
        raise ValueError(f'invalid class file ({err})')


def _parse_class_unsafe(data):
    if len(data) < 10 or data[:4] != b'\xca\xfe\xba\xbe':
        raise ValueError('invalid class file (bad magic)')
    pos = 4
    _minor, _major, cp_count = struct.unpack_from('>HHH', data, pos)
    pos += 6

    utf8 = {}
    classes = {}  # constant-pool index -> name index
    refs = []  # (class index, name-and-type index)
    name_and_type = {}  # constant-pool index -> (name index, descriptor index)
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
        elif tag == 12:  # NameAndType
            (name_index, desc_index) = struct.unpack_from('>HH', data, pos)
            pos += 4
            name_and_type[i] = (name_index, desc_index)
        elif tag in (3, 4):  # Integer / Float
            pos += 4
        elif tag in (5, 6):  # Long / Double: occupy two slots
            pos += 8
            i += 1
        elif tag == 15:  # MethodHandle
            pos += 3
        elif tag == 16:  # MethodType
            pos += 2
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

    _access, this_class, super_class = struct.unpack_from('>HHH', data, pos)
    pos += 6
    class_name = _class_name(this_class)
    super_name = _class_name(super_class) if super_class else None

    (iface_count,) = struct.unpack_from('>H', data, pos)
    pos += 2 + 2 * iface_count

    pos = _skip_members(data, pos)  # fields

    (method_count,) = struct.unpack_from('>H', data, pos)
    pos += 2
    native_methods = []
    for _ in range(method_count):
        (m_access, m_name_index, m_desc_index) = struct.unpack_from('>HHH', data, pos)
        pos += 6
        if m_access & _NATIVE_FLAG:
            native_methods.append(_utf(m_name_index) + _utf(m_desc_index))
        (attr_count,) = struct.unpack_from('>H', data, pos)
        pos += 2
        for _ in range(attr_count):
            pos += 2
            (attr_len,) = struct.unpack_from('>I', data, pos)
            pos += 4 + attr_len

    referenced_classes = {_class_name(index) for index in classes}
    members = set()
    for class_index, nt_index in refs:
        nt = name_and_type.get(nt_index)
        if nt:
            members.add((_class_name(class_index), _utf(nt[0])))

    return _ClassInfo(class_name, super_name, referenced_classes, members, native_methods)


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


def _parse_properties(data):
    props = {}
    for line in data.decode('utf-8', errors='replace').splitlines():
        line = line.strip()
        if not line or line.startswith('#') or line.startswith('!'):
            continue
        for sep in ('=', ':'):
            if sep in line:
                key, _, value = line.partition(sep)
                props[key.strip()] = value.strip()
                break
        else:
            props[line] = ''
    return props


def _robot_properties_names(names):
    # Robot data files live under <Robot>.data/ and may include
    # .properties files; only the robot's own properties file counts.
    return [
        name for name in names
        if name.endswith('.properties')
        and not any(part.endswith('.data') for part in name.split('/')[:-1])
    ]


def _find_robot_properties(zf, infos_by_name=None, budget=None):
    """(name, props, bytes_read) of the one .properties declaring
    robot.classname, else (None, count, bytes_read).

    Jars legitimately carry other .properties files (Tomcat bundles
    a Gradle cache.properties); only robot declarations count.
    """
    found = []
    used_total = 0
    for name in _robot_properties_names(zf.namelist()):
        if infos_by_name is not None:
            data, used = _read_entry_capped(
                zf, infos_by_name[name], budget - used_total)
            used_total += used
        else:
            data = zf.read(name)
        props = _parse_properties(data)
        if props.get('robot.classname'):
            found.append((name, props))
    if len(found) != 1:
        return None, len(found), used_total
    return found[0][0], found[0][1], used_total


def scan_jar_bytes(data, legacy_import=False):
    """Scan jar bytes; return a list of rejection reasons (empty = pass).

    Never executes jar code. Only reads the bytes given.
    """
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
        if len(set(names)) != len(names):
            dupes = sorted({name for name in names if names.count(name) > 1})
            return [f'duplicate entries: {", ".join(dupes)}']

        findings = []
        for name in names:
            if name.startswith('/') or '\\' in name or '..' in name.split('/'):
                findings.append(f"entry {name!r} is an absolute or parent path")
            if name.lower().endswith('.jar'):
                findings.append(f'nested jar entry {name!r}')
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
        infos_by_name = {info.filename: info for info in infos}
        try:
            _, props, used = _find_robot_properties(
                zf, infos_by_name, budget)
        except _OverBudget:
            return ['total uncompressed size exceeds the '
                    f'{MAX_TOTAL_UNCOMPRESSED_BYTES} byte limit']
        budget -= used
        if props is None or isinstance(props, int):
            return [
                'jar must contain exactly one .properties file with '
                f'robot.classname, found {props}'
            ]
        classname = props.get('robot.classname')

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
            try:
                entry_data, used = _read_entry_capped(
                    zf, infos_by_name[entry], budget
                )
            except _OverBudget:
                return ['total uncompressed size exceeds the '
                        f'{MAX_TOTAL_UNCOMPRESSED_BYTES} byte limit']
            budget -= used
            try:
                parsed[entry] = _parse_class(entry_data)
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

        for entry, info in sorted(parsed.items()):
            for cls in sorted(info.classes):
                if legacy_import and cls in _LEGACY_IMPORT_WAIVED_CLASSES:
                    continue
                if cls in _DENYLIST_CLASSES:
                    findings.append(f'references {cls}')
                elif cls in _ALLOWED_REFLECT_CLASSES:
                    continue
                elif any(cls.startswith(prefix) for prefix in _DENYLIST_CLASS_PREFIXES):
                    findings.append(f'references {cls}')
            for cls, member in sorted(info.members):
                if (cls, member) in _DENYLIST_MEMBERS:
                    findings.append(f'references {cls}.{member}')
            for native in info.native_methods:
                findings.append(
                    f'declares native method {native} in {info.name}'
                )
        return findings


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
        raise ValueError('uploaded file could not be re-read after scanning')
    if len(data) > MAX_JAR_BYTES:
        raise RejectedJarError(
            f'rejected: jar size exceeds the {MAX_JAR_BYTES} byte limit'
        )
    findings = scan_jar_bytes(data, legacy_import=legacy_import)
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
        raise ValueError('uploaded file could not be re-read')
    try:
        zf = zipfile.ZipFile(io.BytesIO(data))
    except zipfile.BadZipFile:
        raise ValueError('not a valid jar file')
    with zf:
        _, props, _ = _find_robot_properties(zf)
        if props is None or isinstance(props, int):
            raise ValueError(
                'jar must contain exactly one .properties file with '
                'robot.classname')
    classname = props.get('robot.classname')
    if not classname:
        raise ValueError('the .properties file has no robot.classname')
    return {
        'classname': classname,
        'version_label': props.get('robot.version') or None,
        # Display name inferred from the class; owner can rename later.
        'name': classname.rsplit('.', 1)[-1],
    }
