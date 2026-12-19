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


def check_archive(source, fixtures, kind):
    names = set(definitions(source))
    check_names(names, fixtures)
    launcher = 'android/AndroidLauncher' if kind == 'apk' else 'pc/WindowsLauncherKt'
    required = {PROJECT+x for x in ('core/sim/SimulationContext', 'client/BootstrapScreen', launcher)}
    if required - names:
        raise ValueError(f'Missing production classes: {required - names}')
    return len(names)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--desktop', type=Path)
    parser.add_argument('--apk', type=Path)
    args = parser.parse_args()
    if not args.desktop and not args.apk:
        parser.error('Provide a desktop archive or APK')
    fixtures = set()
    for module in ('core', 'client'):
        jar = Path(__file__).resolve().parent/module/'build/libs'/f'{module}-test-fixtures.jar'
        with ZipFile(jar) as lib:
            classes = {s[:-6] for s in lib.namelist() if s.endswith('.class')}
        if not classes:
            raise ValueError(f'Empty fixture jar: {jar}')
        fixtures.update(classes)
    for kind, path in vars(args).items():
        if path:
            count = check_archive(path, fixtures, kind)
            print(kind, path.name, hashlib.sha256(path.read_bytes()).hexdigest(),
                  'classes', count, 'excluded fixtures', len(fixtures))


if __name__ == '__main__':
    main()
