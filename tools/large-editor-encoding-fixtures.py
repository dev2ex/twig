#!/usr/bin/env python3
"""Generate disposable encoding/recovery fixtures and strict UTF-8-copy reference hashes."""
import argparse
import codecs
import hashlib
import json
from pathlib import Path


def digest(path):
    value = hashlib.sha256()
    with path.open('rb') as source:
        for chunk in iter(lambda: source.read(65536), b''):
            value.update(chunk)
    return value.hexdigest()


def utf8_digest(path, encoding, bom):
    decoder = codecs.getincrementaldecoder(encoding)(errors='strict')
    value = hashlib.sha256()
    with path.open('rb') as source:
        source.read(bom)
        for chunk in iter(lambda: source.read(65536), b''):
            value.update(decoder.decode(chunk).encode('utf-8'))
        value.update(decoder.decode(b'', final=True).encode('utf-8'))
    return value.hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('directory', type=Path)
    args = parser.parse_args()
    rows = []
    fixtures = []

    def add(name, encoding, data, expected, bom=0, invalid=None):
        fixtures.append((name, data))
        rows.append(dict(file=name, encoding=encoding, bom_bytes=bom, expected=expected,
                         first_invalid_offset=invalid))

    mixed = 'head=ORIGINAL\n中文 😀 é العربية 日本語\nitem=123 value=ORIGINAL\nblank follows:\n\n'
    add('01-utf8-lf.txt', 'UTF-8', (mixed * 300 + 'tail=ORIGINAL\n').encode(), 'Editable; Unicode, LF, search, regex, undo.')
    add('02-utf8-bom-crlf.txt', 'UTF-8', codecs.BOM_UTF8 + (mixed.replace('\n', '\r\n') * 300).encode(),
        'Editable; retain source BOM and CRLF on ordinary Save.', bom=3)
    for number, encoding, bom in [(3, 'utf-16-le', codecs.BOM_UTF16_LE), (4, 'utf-16-be', codecs.BOM_UTF16_BE)]:
        add(f'{number:02d}-{encoding}-bom.txt', encoding, bom + (mixed * 300).encode(encoding),
            'Editable; BOM detection, supplementary characters and embedded byte offsets.', bom=2)
    gbk = 'head=ORIGINAL\r\n中文编码测试，丂的尾字节含有 @ 的编码值。\r\nitem=123 value=ORIGINAL\r\nliteral=@\r\n'
    add('05-gbk-crlf.txt', 'GBK', (gbk * 500 + 'tail=ORIGINAL\r\n').encode('gbk'),
        'Editable; automatic GB18030 is expected. Select GBK explicitly to test rejected emoji input. Search @ must match real text only.')
    add('06-gb18030-emoji.txt', 'GB18030', ('head=ORIGINAL\n中文 😀 🚀 𠀀\nitem=123 value=ORIGINAL\n' * 500).encode('gb18030'),
        'Editable; emoji accepted, regex captures and byte offsets preserved.')
    for number, name, encoding, text in [
        (7, 'windows-1252', 'cp1252', 'café € £ Œ ß —'),
        (8, 'windows-1251', 'cp1251', 'Привет мир Ёжик'),
        (9, 'iso-8859-1', 'latin-1', 'café £ Å Ä Ö ÿ'),
        (10, 'ascii', 'ascii', 'plain ASCII 0123456789'),
    ]:
        add(f'{number:02d}-{name}.txt', name, (f'head=ORIGINAL\r\n{text}\r\nitem=123 value=ORIGINAL\r\n' * 500).encode(encoding),
            'Select the named encoding explicitly. Editable; characters outside its repertoire must be rejected.')
    for number, name, encoding, text in [
        (11, 'big5', 'big5', '繁體中文：檔案編輯測試。'),
        (12, 'shift-jis', 'shift_jis', '日本語の編集テスト。こんにちは。'),
        (13, 'iso-2022-jp', 'iso2022_jp', '日本語の編集テスト。こんにちは。'),
    ]:
        add(f'{number:02d}-{name}.txt', name, (f'head=ORIGINAL\r\n{text}\r\nitem=123 value=ORIGINAL\r\n' * 2500).encode(encoding),
            'Select this encoding explicitly. Read-only sequential preview; create UTF-8 copy, then edit the copy.')
    add('14-iso-2022-jp-escapes.txt', 'iso-2022-jp', b'\x1b(B' * 43692 + b'VISIBLE_TAIL\n',
        'Select ISO-2022-JP. Initial pages are deliberately empty; Next must stay responsive and eventually show VISIBLE_TAIL.')
    add('15-utf8-sample-split.txt', 'UTF-8', b'A' * 65535 + '中文 tail=ORIGINAL\n'.encode(),
        'UTF-8 automatic detection; the 64-KiB sample ends inside a Chinese character. Editable, no false invalid-byte error.')
    add('16-gb18030-sample-split.txt', 'GB18030', b'A' * 65535 + '😀中文 tail=ORIGINAL\n'.encode('gb18030'),
        'GB18030 automatic detection; the sample splits a four-byte character. Editable, no false single-byte fallback.')
    add('17-utf8-invalid-head.txt', 'UTF-8', b'valid\xfftail\n',
        'Select UTF-8. Invalid-byte recovery at offset 5. UTF-8 conversion fails and removes its partial file; raw Save as preserves all bytes.', invalid=5)
    prefix = b'head=ORIGINAL\n' + b'line=OK\n' * 32768
    add('18-utf8-invalid-late.txt', 'UTF-8', prefix + b'\xff\nneedle\ntail=ORIGINAL\n',
        'Select UTF-8. Edit the prefix, then search needle or jump to EOF. Enter recovery and retain accepted edits and the bad byte.', invalid=len(prefix))
    add('19-utf8-invalid-window-edge.txt', 'UTF-8', b'A' * 81919 + b'\xfftail\n',
        'Select UTF-8. Byte 81919 is malformed, not an incomplete suffix; it must not be trimmed away.', invalid=81919)
    prefix = ('valid 中文\n' * 100).encode()
    add('20-utf8-incomplete-eof.txt', 'UTF-8', prefix + b'\xe4\xb8',
        'Select UTF-8. Incomplete final character is an error; EOF must not be repaired by trimming.', invalid=len(prefix))
    add('21-unknown-default-priority.txt', None, b'head=ORIGINAL\n\x81\x7f\xff\ntail=ORIGINAL\n',
        'With default UTF-8 then GB18030 detection, expect Unknown encoding. UTF-8 copy disabled until an encoding is chosen; raw Save as stays available.')

    names = [name for name, _ in fixtures] + ['manifest.json', 'README.txt']
    args.directory.mkdir(parents=True, exist_ok=True)
    existing = [name for name in names if (args.directory / name).exists()]
    if existing:
        parser.error('Refusing to overwrite existing files: ' + ', '.join(existing))
    for name, data in fixtures:
        with (args.directory / name).open('xb') as out:
            out.write(data)
    for row in rows:
        path = args.directory / row['file']
        row.update(bytes=path.stat().st_size, sha256=digest(path))
        if row['encoding'] and row['first_invalid_offset'] is None:
            row['utf8_copy_sha256'] = utf8_digest(path, row['encoding'], row['bom_bytes'])
        elif row['encoding']:
            try:
                path.read_bytes()[row['bom_bytes']:].decode(row['encoding'], errors='strict')
            except UnicodeDecodeError as error:
                assert error.start + row['bom_bytes'] == row['first_invalid_offset'], row['file']
            else:
                raise AssertionError('Malformed fixture decoded successfully: ' + row['file'])
    with (args.directory / 'manifest.json').open('x', encoding='utf-8') as out:
        json.dump(rows, out, ensure_ascii=False, indent=2)
        out.write('\n')
    guide = [
        'Twig large-editor encoding and recovery fixtures',
        '',
        'Use disposable copies for editing. Baseline file hashes are in manifest.json.',
        'All offsets are zero-based byte offsets BEFORE edits. Insertion before an error shifts its document offset.',
        'Automatic detection is ambiguous; select the specified encoding for deterministic checks.',
        'utf8_copy_sha256 is the expected complete strict UTF-8 copy, without a leading BOM, BEFORE edits.',
        'After edits the reference hash no longer applies. Raw Save as must preserve malformed original bytes.',
        'Big5, Shift-JIS and ISO-2022-JP currently use read-only recovery in this experimental editor.',
        'These hashes use Python codecs; unusual historical mapping variants may differ from Android ICU.',
        '',
    ]
    for row in rows:
        guide += [f"{row['file']} ({row['bytes']} bytes, {row['encoding'] or 'unknown'})", row['expected'], '']
    with (args.directory / 'README.txt').open('x', encoding='utf-8') as out:
        out.write('\n'.join(guide))
    print(f'Created {len(rows)} fixtures in {args.directory}; strict decoding, malformed offsets and UTF-8-copy hashes checked.')


if __name__ == '__main__':
    main()
