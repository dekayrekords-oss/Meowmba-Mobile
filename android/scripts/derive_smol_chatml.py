#!/usr/bin/env python3
"""Create/verify a separate metadata-only QA derivative of one pinned export.

No imported publisher code, native model execution, tools installation or
container section movement. The original published model is never modified.
"""
import argparse
import datetime
import hashlib
import json
import pathlib
import shutil
import struct

if not __debug__:
    raise SystemExit('Refusing optimized Python: pinned-format verification requires assertions')

PIN = 'ccdc5c85735743f081b7d44ca309cab569f76c0f2f0e8e163449a63721969c37'
SIZE = 142819328
REVISION = '8111e0a65fda719f0a6855e8e1a8ec8c3f9ccb22'


def sha(path, begin=0, end=None):
    h = hashlib.sha256()
    with path.open('rb') as source:
        source.seek(begin)
        remaining = path.stat().st_size - begin if end is None else end - begin
        while remaining:
            chunk = source.read(min(4 * 1024 * 1024, remaining))
            if not chunk:
                raise ValueError('Unexpected EOF')
            h.update(chunk)
            remaining -= len(chunk)
    return h.hexdigest()


def varint(data, position):
    value = shift = 0
    while True:
        byte = data[position]
        position += 1
        value |= (byte & 127) << shift
        if not byte & 128:
            return value, position
        shift += 7
        if shift >= 70:
            raise ValueError('Invalid protobuf varint')


def encode_varint(value):
    result = bytearray()
    while value >= 128:
        result.append((value & 127) | 128)
        value >>= 7
    result.append(value)
    return bytes(result)


def fields(data):
    position = 0
    while position < len(data):
        start = position
        key, position = varint(data, position)
        number, wire = key >> 3, key & 7
        if wire == 0:
            value, position = varint(data, position)
        elif wire == 2:
            size, position = varint(data, position)
            value = data[position:position + size]
            position += size
        elif wire in (1, 5):
            size = 8 if wire == 1 else 4
            value = data[position:position + size]
            position += size
        else:
            raise ValueError('Unsupported protobuf wire type')
        if position > len(data):
            raise ValueError('Truncated protobuf field')
        yield number, wire, value, data[start:position]


def get_bytes(data, number):
    matches = [value for n, wire, value, _ in fields(data) if n == number and wire == 2]
    if len(matches) != 1:
        raise ValueError('Expected exactly one bytes/message field ' + str(number))
    return matches[0]


def replace_bytes(data, number, replacement):
    result = bytearray()
    matches = 0
    for n, wire, _, raw in fields(data):
        if n == number:
            if wire != 2:
                raise ValueError('Wrong field wire type')
            matches += 1
            result += encode_varint((number << 3) | 2) + encode_varint(len(replacement)) + replacement
        else:
            result += raw
    if matches != 1:
        raise ValueError('Expected one replacement field')
    return bytes(result)


def sections(path):
    with path.open('rb') as source:
        b = source.read(16384)
    def u16(p): return struct.unpack_from('<H', b, p)[0]
    def u32(p): return struct.unpack_from('<I', b, p)[0]
    def i32(p): return struct.unpack_from('<i', b, p)[0]
    def field(table, slot):
        vtable = table - i32(table)
        offset = u16(vtable + 4 + 2 * slot) if 4 + 2 * slot < u16(vtable) else 0
        return table + offset if offset else None
    def indirect(p): return p + u32(p)
    assert b[:8] == b'LITERTLM' and struct.unpack_from('<III', b, 8) == (1, 5, 0)
    root = 32 + u32(32)
    table = indirect(field(root, 1))
    vector = indirect(field(table, 0))
    result = []
    for index in range(u32(vector)):
        item = indirect(vector + 4 + 4 * index)
        end_field = field(item, 2)
        result.append({'index': index, 'type_enum': b[field(item, 3)],
                       'begin': struct.unpack_from('<Q', b, field(item, 1))[0],
                       'end': struct.unpack_from('<Q', b, end_field)[0], 'end_field_offset': end_field})
    return result


def diff_ranges(source, output):
    changed = []
    offset = 0
    with source.open('rb') as before, output.open('rb') as after:
        while True:
            a, b = before.read(1024 * 1024), after.read(1024 * 1024)
            if not a and not b:
                break
            assert len(a) == len(b)
            if a != b:
                changed.extend(offset + i for i, (x, y) in enumerate(zip(a, b)) if x != y)
            offset += len(a)
    result = []
    for value in changed:
        if result and result[-1][1] == value:
            result[-1][1] += 1
        else:
            result.append([value, value + 1])
    return result


def run():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source', type=pathlib.Path, required=True, help='Unmodified, exact pinned publisher artifact')
    parser.add_argument('--output', type=pathlib.Path, required=True, help='Separate derivative in an existing output directory')
    parser.add_argument('--verify-only', action='store_true')
    args = parser.parse_args()
    assert not args.source.is_symlink() and not args.output.is_symlink()
    source, output = args.source.resolve(strict=True), args.output.resolve()
    assert source.is_file() and source.stat().st_size == SIZE and sha(source) == PIN
    assert output.parent.is_dir() and output.parent != source.parent
    assert output != source and output.suffix == '.litertlm'
    before = sections(source)
    assert len(before) == 3 and [s['type_enum'] for s in before] == [5, 6, 3]
    metadata = before[0]
    assert (metadata['begin'], metadata['end']) == (16384, 16497)
    with source.open('rb') as f:
        f.seek(metadata['begin']); old = f.read(metadata['end'] - metadata['begin'])
        padding = f.read(before[1]['begin'] - metadata['end'])
    assert not any(padding)
    templates = get_bytes(old, 3)
    system = get_bytes(templates, 3)
    assert get_bytes(system, 1) == b'system\n' and get_bytes(system, 2) == b'<|im_end|>\n'
    new_system = replace_bytes(system, 1, b'<|im_start|>system\n')
    new = replace_bytes(old, 3, replace_bytes(templates, 3, new_system))
    assert len(old) == 113 and len(new) == 125
    end = metadata['begin'] + len(new)
    assert end < before[1]['begin']
    if not args.verify_only:
        assert not output.exists(), 'Refusing to overwrite an existing candidate'
        for name in ('SMOL_DERIVED_PROVENANCE.json', 'SMOL_LICENSE.txt', 'SMOL_DERIVED_NOTICE.txt'):
            assert not (output.parent / name).exists() and not (output.parent / name).is_symlink(), 'Refusing to overwrite existing metadata'
        assert (source.parent / 'SMOL_LICENSE.txt').is_file()
        shutil.copyfile(source, output)
        with output.open('r+b') as f:
            f.seek(metadata['end_field_offset']); f.write(struct.pack('<Q', end))
            f.seek(metadata['begin']); f.write(new)
    assert output.exists() and output.stat().st_size == SIZE
    after = sections(output)
    expected = [dict(item) for item in before]
    expected[0]['end'] = end
    assert after == expected
    with output.open('rb') as f:
        f.seek(metadata['begin']); assert f.read(len(new)) == new
    # Other protobuf fields, all affixes except system prefix, and EOS remain exact.
    assert replace_bytes(new, 3, templates) == old
    new_templates = get_bytes(new, 3)
    for slot in (1, 2): assert get_bytes(new_templates, slot) == get_bytes(templates, slot)
    allowed = [(metadata['end_field_offset'], metadata['end_field_offset'] + 8), (metadata['begin'], end)]
    changes = diff_ranges(source, output)
    assert changes and all(any(lo <= first and last <= hi for lo, hi in allowed) for first, last in changes)
    hashes = []
    for old_section, new_section in zip(before, after):
        old_hash = sha(source, old_section['begin'], old_section['end'])
        new_hash = sha(output, new_section['begin'], new_section['end'])
        assert old_section['index'] == 0 or old_hash == new_hash
        hashes.append({'index': old_section['index'], 'type_enum': old_section['type_enum'],
                       'original_sha256': old_hash, 'derived_sha256': new_hash,
                       'unchanged': old_hash == new_hash, 'original_begin': old_section['begin'],
                       'derived_begin': new_section['begin'], 'original_end': old_section['end'],
                       'derived_end': new_section['end']})
    assert sha(source) == PIN
    result = {'original_publisher': 'litert-community/SmolLM2-135M-Instruct', 'publisher_revision': REVISION,
              'original_file': str(source), 'original_sha256': PIN, 'original_unchanged': True,
              'derived_file': str(output), 'derived_sha256': sha(output), 'bytes': SIZE,
              'transformation': 'Prefix the embedded GenericModel legacy system prompt affix with <|im_start|>; no other protobuf fields changed',
              'metadata_old_bytes': len(old), 'metadata_new_bytes': len(new),
              'sections': hashes, 'changed_byte_ranges_half_open': changes,
              'allowed_changed_ranges_half_open': allowed, 'tokenizer_and_graph_sections_unchanged': True,
              'offsets_and_file_size_unchanged_except_metadata_end': True,
              'native_compatibility_verified': False, 'model_quality_verified': False,
              'transform_script_sha256': sha(pathlib.Path(__file__).resolve()),
              'created_utc': datetime.datetime.now(datetime.timezone.utc).isoformat(),
              'license': 'Apache-2.0', 'license_file': 'SMOL_LICENSE.txt',
              'scope': 'Metadata-only derived QA candidate, not publisher-signed or publisher-hash-identical; requires root review and device tests'}
    notice = ('Meow QA metadata-only derivative of SmolLM2-135M-Instruct.\n'
              'Publisher export revision: ' + REVISION + '\nOriginal publisher SHA256: ' + PIN + '\n'
              'Derived SHA256: ' + result['derived_sha256'] + '\n'
              'Modification: corrected the legacy system-role prefix to <|im_start|>system\\n.\n'
              'Tokenizer and TFLite graph sections are byte-identical to the unmodified publisher artifact.\n'
              'The original publisher artifact remains unchanged in the sibling smol135-assets folder.\n'
              'Base model: HuggingFaceTB/SmolLM2-135M-Instruct. Both model cards declare Apache-2.0.\n'
              'Canonical Apache-2.0 text is included as SMOL_LICENSE.txt.\n'
              'This derived file is application-authored QA metadata, not a publisher release or verified runtime result.\n')
    if not args.verify_only:
        (output.parent / 'SMOL_DERIVED_PROVENANCE.json').write_text(json.dumps(result, indent=2) + '\n')
        shutil.copyfile(source.parent / 'SMOL_LICENSE.txt', output.parent / 'SMOL_LICENSE.txt')
        (output.parent / 'SMOL_DERIVED_NOTICE.txt').write_text(notice)
    print(json.dumps(result, indent=2))


if __name__ == '__main__':
    run()
