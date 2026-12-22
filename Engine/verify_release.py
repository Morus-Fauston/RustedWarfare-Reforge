"""Check shipped class definitions, including nested desktop jars and every APK dex."""
import argparse
import hashlib
from io import BytesIO
from pathlib import Path
import re
import struct
from zipfile import ZipFile

PROJECT = 'com/rustedwarfare/reforge/'
FORBIDDEN = ('org/junit/', 'junit/', 'org/opentest4j/', 'org/testng/', 'org/mockito/',
             'kotlin/test/', 'io/kotest/', 'org/hamcrest/', 'verification/',
             PROJECT+'testing/', PROJECT+'fixtures/')
ENTRY = re.compile(r'test[-_]?fixtures|scenario[-_]test|(?:^|/)(?:junit|opentest4j|testng|mockito|kotlin-test)(?:[./_-]|$)', re.I)


def dex_classes(data):
    if len(data) < 112 or data[:4] != b'dex\n' or data[7] or struct.unpack_from('<I', data, 32)[0] != len(data):
        raise ValueError('Invalid DEX header')
    strings, string_offset, types, type_offset = struct.unpack_from('<4I', data, 56)
    count, offset = struct.unpack_from('<2I', data, 96)
    for i in range(count):
        type_id, = struct.unpack_from('<I', data, offset+32*i)
        if type_id >= types:
            raise ValueError('Invalid DEX class index')
        name_id, = struct.unpack_from('<I', data, type_offset+4*type_id)
        if name_id >= strings:
            raise ValueError('Invalid DEX string index')
        pos, = struct.unpack_from('<I', data, string_offset+4*name_id)
        for _ in range(5):
            pos += 1
            if data[pos-1] < 128:
                break
        end = data.index(b'\0', pos)
        if data[pos] != ord('L') or data[end-1] != ord(';'):
            raise ValueError('Invalid DEX class descriptor')
        yield data[pos+1:end-1].decode('utf8','surrogatepass')


def check_names(names, fixtures):
    unexpected = sorted(n for n in names if n in fixtures or n.startswith(FORBIDDEN) or
                        (n.startswith(PROJECT) and re.search('Assertions|SceneChecks', n)))
    if unexpected:
        raise ValueError(f'forbidden classes: {unexpected[:10]}')


def definitions(source, level=0):
    if level > 8:
        raise ValueError('Excessive archive nesting')
    with ZipFile(source) as archive:
        for entry in archive.infolist():
            name = entry.filename.replace('\\','/')
            if ENTRY.search(name):
                raise ValueError('forbidden entry '+name)
            if name.endswith('.class'):
                yield re.sub(r'^META-INF/versions/\d+/', '', name[:-6])
            elif name.lower().endswith(('.jar', '.zip', '.aar', '.apk')):
                yield from definitions(BytesIO(archive.read(entry)), level+1)
            elif name.lower().endswith('.dex'):
                yield from dex_classes(archive.read(entry))


def read_uleb(data, offset):
    value = 0
    for i in range(5):
        byte = data[offset]
        offset += 1
        value |= (byte & 127) << (7 * i)
        if not byte & 128:
            return value, offset
    raise ValueError("Invalid DEX variable-length integer")


POOL_CLASSES = frozenset({
    "com/badlogic/gdx/graphics/g2d/GlyphLayout",
    "com/badlogic/gdx/graphics/g2d/GlyphLayout$GlyphRun",
    "com/badlogic/gdx/math/Rectangle",
    "com/badlogic/gdx/scenes/scene2d/Stage$TouchFocus",
    "com/badlogic/gdx/scenes/scene2d/InputEvent",
    "com/badlogic/gdx/scenes/scene2d/utils/FocusListener$FocusEvent",
    "com/badlogic/gdx/scenes/scene2d/utils/ChangeListener$ChangeEvent",
    "com/badlogic/gdx/scenes/scene2d/ui/Table$DebugRect",
    "com/badlogic/gdx/utils/Array",
    "com/badlogic/gdx/scenes/scene2d/Event",
})


def gdx_methods(data, constructors=False):
    """Visit method definitions in class_data, never references in the string pool alone."""
    def u32(offset):
        return struct.unpack_from('<I', data, offset)[0]

    def string(index):
        start = read_uleb(data, u32(u32(60) + index * 4))[1]
        return data[start:data.index(b'\0', start)].decode("utf8", "surrogatepass")

    def descriptor(index):
        return string(u32(u32(68) + index * 4))

    for i in range(u32(96)):
        base = u32(100) + 32 * i
        owner = descriptor(u32(base))[1:-1]
        pos = u32(base + 24)
        if not pos or not owner.startswith("com/badlogic/gdx/"):
            continue
        counts = []
        for _ in range(4):
            count, pos = read_uleb(data, pos)
            counts.append(count)
        for _ in range((counts[0] + counts[1]) * 2):
            _, pos = read_uleb(data, pos)
        for kind, count in enumerate(counts[2:]):
            method = 0
            for _ in range(count):
                delta, pos = read_uleb(data, pos)
                flags, pos = read_uleb(data, pos)
                code, pos = read_uleb(data, pos)
                method += delta
                if constructors:
                    if kind or flags & (0x8 | 0x100 | 0x400) or not flags & 0x10000 or u32(base + 4) & 0x600:
                        continue
                    if not code or code % 4 or code + 16 > len(data):
                        continue
                    size = u32(code + 12)
                    if not size or code + 16 + 2 * size > len(data):
                        continue
                elif not flags & 0x100:
                    continue
                class_id, proto, name = struct.unpack_from('<HHI', data, u32(92) + method * 8)
                if class_id != u32(base):
                    raise ValueError("DEX method owner mismatch")
                result = descriptor(u32(u32(76) + proto * 12 + 4))
                args = u32(u32(76) + proto * 12 + 8)
                params = ''.join(descriptor(n) for n in struct.unpack_from(
                    '<' + str(u32(args)) + 'H', data, args + 4)) if args else ''
                yield owner, string(name), params, result


def verify_pool_constructors(dex_files, required=POOL_CLASSES):
    found = {owner for data in dex_files for owner, name, params, result in gdx_methods(data, constructors=True)
             if name == "<init>" and not params and result == "V"}
    missing = required - found
    if missing:
        raise ValueError(f"Missing executable ReflectionPool <init>()V: {sorted(missing)}")


def native_symbols(data):
    def encode(name):
        return (name.replace("_", "_1").replace(";", "_2").replace("[", "_3")
                .replace("$", "_00024").replace("/", "_"))

    for owner, name, params, _ in gdx_methods(data):
        short = 'Java_' + encode(owner) + '_' + encode(name)
        yield short, short + '__' + encode(params)


def check_profiles(archive):
    """Read the AGP 9.1 ART P profile and its v002 metadata, bound to this APK's DEX files."""
    import zlib

    def unpack(path, header, count_width):
        data = archive.read('assets/dexopt/' + path)
        start = len(header) + count_width
        if len(data) < start + 8:
            raise ValueError("Truncated ART profile " + path)
        count = int.from_bytes(data[len(header):start], 'little')
        size, compressed = struct.unpack_from('<II', data, start)
        if not data.startswith(header) or count == 0 or compressed != len(data) - start - 8 or size > 16 << 20:
            raise ValueError("Invalid ART profile header " + path)
        stream = zlib.decompressobj()
        body = stream.decompress(data[start + 8:], size + 1)
        if not stream.eof or stream.unused_data or len(body) != size:
            raise ValueError("Corrupt ART profile " + path)
        return count, body

    count, profile = unpack('baseline.prof', b'pro\0' + b'010\0', 1)
    meta_count, metadata = unpack('baseline.profm', b'prm\0' + b'002\0', 2)
    if count != meta_count:
        raise ValueError("Mismatched ART profile counts")
    pos = mpos = payload = 0
    keys = set()
    sections = []
    for index in range(count):
        length, classes, hot, checksum, methods = struct.unpack_from('<HHIII', profile, pos)
        pos += 16
        key = profile[pos:pos + length].decode('utf8')
        pos += length
        dex = archive.read(key)
        if (key in keys or not re.fullmatch(r'classes\d*\.dex', key) or archive.getinfo(key).CRC != checksum
                or methods != struct.unpack_from('<I', dex, 88)[0]):
            raise ValueError("ART profile does not match " + key)
        keys.add(key)
        sections.append((key, hot, classes, methods))
        payload += hot + 2 * classes + (methods * 2 + 7) // 8
        ordinal, key_size = struct.unpack_from('<HH', metadata, mpos)
        mpos += 4
        if ordinal != index or metadata[mpos:mpos + key_size].decode('utf8') != key:
            raise ValueError("Mismatched ART metadata key")
        mpos += key_size
        types, class_count = struct.unpack_from('<IH', metadata, mpos)
        if types != struct.unpack_from('<I', dex, 64)[0]:
            raise ValueError("Mismatched ART type count")
        mpos += 6 + class_count * 2
    if not payload or pos + payload != len(profile) or mpos != len(metadata):
        raise ValueError("Incomplete ART profile data")
    # Static AGP profiles contain no inline caches. Match hot method IDs to actual DEX owners.
    missing = {PROJECT + prefix + '/' for prefix in (
        "android", "client/outgame", "client/render", "client/session", "client/overlay",
        "core/sim", "core/knowledge", "core/content", "core/navigation", "core/ai")}
    for key, hot, classes, methods in sections:
        dex = archive.read(key)
        strings, types, method_ids = (struct.unpack_from('<I', dex, i)[0] for i in (60, 68, 92))
        end = pos + hot
        method = 0
        while pos < end:
            delta, caches = struct.unpack_from('<HH', profile, pos)
            method += delta
            pos += 4
            if caches or method >= methods or pos > end:
                raise ValueError("Invalid static ART hot method entry")
            owner, = struct.unpack_from('<H', dex, method_ids + method * 8)
            string_id, = struct.unpack_from('<I', dex, types + owner * 4)
            offset, = struct.unpack_from('<I', dex, strings + string_id * 4)
            start = read_uleb(dex, offset)[1]
            name = dex[start + 1:dex.index(0, start)].decode('utf8', 'surrogatepass')
            missing.difference_update(prefix for prefix in tuple(missing) if name.startswith(prefix))
        pos += classes * 2 + (methods * 2 + 7) // 8
    if missing:
        raise ValueError(f"Missing ART hot paths: {sorted(missing)}")
    return count


def verify_android(archive, optimized):
    gdx = 'com/badlogic/gdx/'
    required = {PROJECT + name for name in (
        'android/AndroidLauncher', 'android/AndroidPlatformBridge', 'client/BootstrapScreen', 'core/sim/SimulationContext')}
    required.update(gdx + name for name in (
        'backends/android/AndroidApplication', 'backends/android/AndroidGraphics', 'backends/android/AndroidGL20',
        'graphics/g2d/Gdx2DPixmap', 'graphics/g2d/freetype/FreeType', 'graphics/g2d/freetype/FreeType$Face',
        'graphics/g2d/freetype/FreeType$Library', 'utils/BufferUtils', 'math/Matrix4'))
    declarations = set()
    native = set()
    for name in archive.namelist():
        if re.fullmatch(r'classes\d*\.dex', name):
            data = archive.read(name)
            if optimized and name == 'classes.dex' and not re.search(rb'~~R8\{[^}]*"r8-mode":"full"', data):
                raise ValueError('Missing R8 full-mode marker')
            declarations.update(dex_classes(data))
            native.update(native_symbols(data))
    if required - declarations:
        raise ValueError(f'Missing Android DEX definitions: {required - declarations}')
    abis = {name.split('/')[1] for name in archive.namelist() if name.startswith('lib/') and name.endswith('.so')}
    if not abis or not native:
        raise ValueError('Missing native libraries or declarations')
    for abi in abis:
        exports = set()
        for lib in ('libgdx.so', 'libgdx-freetype.so'):
            so = archive.read('lib/' + abi + '/' + lib)
            exports.update(x.decode() for x in re.findall(rb'Java_com_badlogic_gdx_[A-Za-z0-9_]+', so))
        missing = exports - {symbol for pair in native for symbol in pair}
        unresolved = [pair[0] for pair in native if not exports.intersection(pair)]
        if missing or unresolved:
            raise ValueError(f'JNI mismatch {abi}: {sorted(missing)[:5]} {unresolved[:5]}')
    if optimized:
        verify_pool_constructors(archive.read(n) for n in archive.namelist() if re.fullmatch(r'classes(?:[2-9]|[1-9]\d+)?\.dex', n))
        check_profiles(archive)
    return len(native)


def fixture_classes():
    fixtures = set()
    for module in ('core', 'client'):
        jar = Path(__file__).resolve().parent/module/'build/libs'/f'{module}-test-fixtures.jar'
        with ZipFile(jar) as lib:
            classes = {s[:-6] for s in lib.namelist() if s.endswith('.class')}
        if not classes:
            raise ValueError(f'Empty fixture jar: {jar}')
        fixtures.update(classes)
    return fixtures


def check_archive(source, fixtures, kind, *, optimized=True):
    names = set(definitions(source))
    check_names(names, fixtures)
    launcher = 'android/AndroidLauncher' if kind == 'apk' else 'pc/WindowsLauncherKt'
    required = {PROJECT+x for x in ('core/sim/SimulationContext', 'client/BootstrapScreen', launcher)}
    if required - names:
        raise ValueError(f'Missing production classes: {required - names}')
    if kind == "apk":
        with ZipFile(source) as archive:
            verify_android(archive, optimized)
    return len(names)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--desktop', type=Path)
    parser.add_argument('--apk', type=Path)
    parser.add_argument("--debug", action="store_true", help="Check a debug APK without R8 or ART profiles")
    args = parser.parse_args()
    if not args.desktop and not args.apk:
        parser.error('Provide a desktop archive or APK')
    fixtures = fixture_classes()
    for kind, path in (('desktop', args.desktop), ('apk', args.apk)):
        if path:
            count = check_archive(path, fixtures, kind, optimized=not args.debug)
            print(kind, path.name, hashlib.sha256(path.read_bytes()).hexdigest(),
                  'classes', count, 'excluded fixtures', len(fixtures))


if __name__ == '__main__':
    main()
