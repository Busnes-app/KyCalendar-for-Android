#!/usr/bin/env python3
"""Release artifact inspection, canonical ZIP validation, digest staging, and post-sign checks.

This module is the canonical source for the three verification blocks embedded inline in
`.github/workflows/release.yml` (kept inline there so `inspect-unsigned` and `sign-and-publish`
run zero repository code from a checkout). Each block exposes a single CLI entry point so
`release.yml` contains no hand-maintained artifact lists outside the verified blocks.
`scripts/test_release_verify.py` enforces exact parity between this module and the entire Python
heredocs in `.github/workflows/release.yml` and tests every refusal against hostile fixtures in CI.
"""

# === BEGIN INSPECT_UNSIGNED ===
import hashlib
import re
import struct
import subprocess
import sys
import xml.etree.ElementTree as ET
import zlib
from pathlib import Path

ANDROID_NS = '{http://schemas.android.com/apk/res/android}'
FIXTURE_SUFFIXES = {'.pem', '.key', '.crt', '.p12', '.jks'}
SIG_ENTRY_RE = re.compile(r'^META-INF/[^/]+\.(SF|RSA|DSA|EC)$', re.IGNORECASE)
BRAND_META_KEY = 'org.kysecurity.release.brand'
CHANNEL_META_KEY = 'org.kysecurity.release.channel'
XMLTREE_ELEM_RE = re.compile(r'^(\s*)E:\s+([^\s(]+)')
XMLTREE_ATTR_STR_RE = re.compile(
    r'^\s*A:\s+(?:http://schemas\.android\.com/apk/res/android:|android:)(name|value)\([^)]*\)="([^"]*)"'
)
# `aapt2 optimize` legitimately shortens resource paths under res/ using mixed-case base-62 names
# (e.g. res/9N.9.png and res/9n.9.png in real Gradle release APKs); case-only collisions anywhere
# else (AndroidManifest.xml, META-INF/, lib/, classes*.dex, assets/, etc.) are refused.
AAPT2_OPTIMIZED_RES_RE = re.compile(r'^(?:base/)?res/[A-Za-z0-9_-]+(?:\.[A-Za-z0-9]+)+$')

EXPECTED_NATIVE_LIB_NAMES = (
    'libandroidx.graphics.path.so',
    'libgojni.so',
)

MAX_ZIP_ENTRIES = 10_000
MAX_ENTRY_UNCOMPRESSED_BYTES = 128 * 1024 * 1024
MAX_TOTAL_UNCOMPRESSED_BYTES = 512 * 1024 * 1024
MAX_COMPRESSION_RATIO = 200.0
MIN_RATIO_CHECK_BYTES = 64 * 1024
MAX_LOCAL_EXTRA_BYTES = 16_384


def parse_bool_or_int(raw):
    if raw is None:
        return False
    s = raw.strip().lower()
    if s in ('', 'false'):
        return False
    if s == 'true':
        return True
    try:
        return int(s, 0) != 0
    except ValueError:
        raise SystemExit(f'Unrecognized debuggable attribute value: {raw!r}')


def parse_xmltree_app_metadata(xmltree: str, artifact_label: str):
    """Extract direct <application>/<meta-data> string entries from `aapt2 dump xmltree`."""
    stack = []
    app_count = 0
    in_app_meta = False
    meta_indent = None
    cur_name = None
    cur_value = None
    metadata = {}

    def flush_meta():
        nonlocal in_app_meta, meta_indent, cur_name, cur_value
        if in_app_meta and cur_name in (BRAND_META_KEY, CHANNEL_META_KEY):
            if cur_name in metadata:
                raise SystemExit(f'{artifact_label} has duplicate <meta-data> for {cur_name}')
            if not cur_value:
                raise SystemExit(f'{artifact_label} has missing or empty value for {cur_name}')
            metadata[cur_name] = cur_value
        in_app_meta = False
        meta_indent = None
        cur_name = None
        cur_value = None

    for line in xmltree.splitlines():
        em = XMLTREE_ELEM_RE.match(line)
        if em:
            indent = len(em.group(1))
            tag = em.group(2)
            if in_app_meta and indent <= meta_indent:
                flush_meta()
            while stack and stack[-1][0] >= indent:
                stack.pop()
            parent = stack[-1][1] if stack else None
            if tag == 'application' and parent == 'manifest':
                app_count += 1
            elif tag == 'meta-data' and parent == 'application':
                in_app_meta = True
                meta_indent = indent
                cur_name = None
                cur_value = None
            stack.append((indent, tag))
            continue

        if in_app_meta:
            am = XMLTREE_ATTR_STR_RE.match(line)
            if am:
                attr_key, attr_val = am.group(1), am.group(2)
                if attr_key == 'name':
                    cur_name = attr_val
                elif attr_key == 'value':
                    cur_value = attr_val

    flush_meta()
    if app_count != 1:
        raise SystemExit(f'{artifact_label} expected exactly 1 <application> element, found {app_count}')
    return metadata


def validate_canonical_zip(
    path: Path,
    *,
    max_entries: int = MAX_ZIP_ENTRIES,
    max_entry_bytes: int = MAX_ENTRY_UNCOMPRESSED_BYTES,
    max_total_bytes: int = MAX_TOTAL_UNCOMPRESSED_BYTES,
    max_ratio: float = MAX_COMPRESSION_RATIO,
):
    """Strictly validate unsigned Gradle APK/AAB ZIP structure, names, headers, CRCs, and bounds.

    Rejects prepended/trailing data, unexplained gaps, ZIP64, archive comments, local-vs-central
    header mismatches, encrypted entries, methods other than stored/deflated, unsafe or case-
    colliding names (outside aapt2-optimized res/ short names), and zip bombs.
    """
    raw = path.read_bytes()
    if len(raw) < 22:
        raise SystemExit(f'{path} is too small to be a valid ZIP archive')

    # Require EOCD directly at EOF with zero archive comment and zero trailing bytes.
    eocd_pos = len(raw) - 22
    if raw[eocd_pos:eocd_pos + 4] != b'PK\x05\x06':
        if raw.rfind(b'PK\x05\x06') != -1:
            raise SystemExit(f'{path} has trailing data or non-empty archive comment after EOCD')
        raise SystemExit(f'{path} is missing ZIP End of Central Directory record')

    disk, cd_disk, n_disk, n_tot, cd_size, cd_off, com_len = struct.unpack_from('<HHHHIIH', raw, eocd_pos + 4)
    if com_len != 0:
        raise SystemExit(f'{path} has non-empty ZIP archive comment ({com_len} bytes)')
    if disk != 0 or cd_disk != 0 or n_disk != n_tot:
        raise SystemExit(f'{path} uses unsupported multi-disk ZIP fields')
    if n_tot == 0xFFFF or cd_size == 0xFFFFFFFF or cd_off == 0xFFFFFFFF:
        raise SystemExit(f'{path} uses unsupported ZIP64 EOCD sentinels')
    if eocd_pos >= 20 and raw[eocd_pos - 20:eocd_pos - 16] == b'PK\x06\x07':
        raise SystemExit(f'{path} contains unsupported ZIP64 EOCD locator')
    if n_tot == 0:
        raise SystemExit(f'{path} contains zero ZIP entries')
    if n_tot > max_entries:
        raise SystemExit(f'{path} exceeds max ZIP entry count: {n_tot} > {max_entries}')
    if cd_off + cd_size != eocd_pos:
        raise SystemExit(
            f'{path} has gap or overlap between Central Directory and EOCD: '
            f'cd_end={cd_off + cd_size} != eocd={eocd_pos}'
        )

    cd_entries = []
    seen_exact = set()
    seen_lower = {}
    pos = cd_off
    for _ in range(n_tot):
        if pos + 46 > eocd_pos or raw[pos:pos + 4] != b'PK\x01\x02':
            raise SystemExit(f'{path} has invalid Central Directory header at offset {pos}')
        (
            _ver_made, _ver_need, flags, method, _mtime, _mdate,
            crc, comp_size, uncomp_size, name_len, extra_len, comment_len,
            disk_start, _iattr, _eattr, local_off,
        ) = struct.unpack_from('<HHHHHHIIIHHHHHII', raw, pos + 4)
        name_end = pos + 46 + name_len
        rec_end = name_end + extra_len + comment_len
        if rec_end > eocd_pos:
            raise SystemExit(f'{path} Central Directory record overflows CD bounds at offset {pos}')
        if disk_start != 0:
            raise SystemExit(f'{path} Central Directory entry specifies non-zero disk {disk_start}')
        if comp_size == 0xFFFFFFFF or uncomp_size == 0xFFFFFFFF or local_off == 0xFFFFFFFF:
            raise SystemExit(f'{path} uses unsupported ZIP64 entry sentinel')
        if flags & 0x0041:
            raise SystemExit(f'{path} contains encrypted ZIP entry (flags=0x{flags:04x})')
        if method not in (0, 8):
            raise SystemExit(f'{path} uses unsupported ZIP compression method {method}')

        name_bytes = raw[pos + 46:name_end]
        try:
            name = name_bytes.decode('utf-8')
        except UnicodeDecodeError:
            raise SystemExit(f'{path} contains non-UTF-8 ZIP entry name: {name_bytes!r}')

        if not name:
            raise SystemExit(f'{path} contains empty ZIP entry name')
        if name.startswith('/'):
            raise SystemExit(f'{path} contains absolute ZIP entry name: {name!r}')
        if '\\' in name:
            raise SystemExit(f'{path} contains backslash in ZIP entry name: {name!r}')
        if any(ord(ch) < 0x20 or ord(ch) == 0x7F for ch in name):
            raise SystemExit(f'{path} contains control character in ZIP entry name: {name!r}')
        segments = name.rstrip('/').split('/') if name != '/' else ['']
        if any(seg in ('', '.', '..') for seg in segments):
            raise SystemExit(f'{path} contains unsafe path segment in ZIP entry name: {name!r}')
        if name in seen_exact:
            raise SystemExit(f'{path} contains duplicate ZIP entries: [{name!r}]')
        seen_exact.add(name)

        lower = name.lower()
        if lower in seen_lower:
            prev = seen_lower[lower]
            if not (AAPT2_OPTIMIZED_RES_RE.match(name) and AAPT2_OPTIMIZED_RES_RE.match(prev)):
                raise SystemExit(f'{path} contains case-colliding ZIP entry names: {prev!r} vs {name!r}')
        else:
            seen_lower[lower] = name

        cd_entries.append((local_off, name_bytes, name, flags, method, crc, comp_size, uncomp_size))
        pos = rec_end

    if pos != eocd_pos:
        raise SystemExit(f'{path} Central Directory trailing bytes before EOCD: {pos} != {eocd_pos}')

    cd_entries.sort(key=lambda item: item[0])
    if cd_entries[0][0] != 0:
        raise SystemExit(f'{path} has prepended data before first ZIP entry ({cd_entries[0][0]} bytes)')

    cursor = 0
    total_uncomp = 0
    names = []
    for local_off, cd_name_bytes, name, cd_flags, cd_method, cd_crc, cd_csize, cd_usize in cd_entries:
        if local_off < cursor:
            raise SystemExit(f'{path} has overlapping ZIP local entries at offset {local_off} < {cursor}')
        if local_off > cursor:
            raise SystemExit(f'{path} has unexplained gap of {local_off - cursor} bytes before {name!r}')
        if local_off + 30 > cd_off or raw[local_off:local_off + 4] != b'PK\x03\x04':
            raise SystemExit(f'{path} has invalid Local File Header for {name!r} at offset {local_off}')

        (
            _lver, lflags, lmethod, _lmtime, _lmdate,
            lcrc, lcsize, lusize, lnlen, lelen,
        ) = struct.unpack_from('<HHHHHIIIHH', raw, local_off + 4)
        if lelen > MAX_LOCAL_EXTRA_BYTES:
            raise SystemExit(f'{path} local header extra field too large for {name!r}: {lelen} bytes')
        lname_start = local_off + 30
        lname_end = lname_start + lnlen
        data_start = lname_end + lelen
        data_end = data_start + cd_csize
        if data_end > cd_off:
            raise SystemExit(f'{path} local entry data overflows into Central Directory for {name!r}')

        lname_bytes = raw[lname_start:lname_end]
        if lname_bytes != cd_name_bytes:
            raise SystemExit(f'{path} local/central filename mismatch for {name!r}')
        if lflags != cd_flags:
            raise SystemExit(f'{path} local/central flags mismatch for {name!r}: 0x{lflags:04x} != 0x{cd_flags:04x}')
        if lmethod != cd_method:
            raise SystemExit(f'{path} local/central method mismatch for {name!r}: {lmethod} != {cd_method}')

        if lflags & 0x0008:
            if lcrc != 0 or lcsize != 0 or lusize != 0:
                raise SystemExit(f'{path} bit-3 local header must zero crc/sizes for {name!r}')
            if data_end + 16 <= cd_off and raw[data_end:data_end + 4] == b'PK\x07\x08':
                dd_crc, dd_csize, dd_usize = struct.unpack_from('<III', raw, data_end + 4)
                next_cursor = data_end + 16
            elif data_end + 12 <= cd_off:
                dd_crc, dd_csize, dd_usize = struct.unpack_from('<III', raw, data_end)
                next_cursor = data_end + 12
            else:
                raise SystemExit(f'{path} truncated data descriptor for {name!r}')
            if (dd_crc, dd_csize, dd_usize) != (cd_crc, cd_csize, cd_usize):
                raise SystemExit(f'{path} data descriptor/central header mismatch for {name!r}')
        else:
            if (lcrc, lcsize, lusize) != (cd_crc, cd_csize, cd_usize):
                raise SystemExit(f'{path} local/central size or CRC header mismatch for {name!r}')
            next_cursor = data_end

        if cd_usize > max_entry_bytes:
            raise SystemExit(f'{path} entry {name!r} exceeds uncompressed limit: {cd_usize} > {max_entry_bytes}')
        total_uncomp += cd_usize
        if total_uncomp > max_total_bytes:
            raise SystemExit(f'{path} exceeds total uncompressed limit: {total_uncomp} > {max_total_bytes}')
        if cd_method == 8 and cd_usize > 0 and cd_csize == 0:
            raise SystemExit(f'{path} deflated entry {name!r} has zero compressed size')
        if cd_method == 8 and cd_usize >= MIN_RATIO_CHECK_BYTES and (cd_usize / cd_csize) > max_ratio:
            raise SystemExit(
                f'{path} entry {name!r} exceeds compression ratio limit: '
                f'{cd_usize / cd_csize:.1f}x > {max_ratio}x'
            )

        comp_bytes = raw[data_start:data_end]
        if cd_method == 0:
            if cd_csize != cd_usize:
                raise SystemExit(f'{path} stored entry {name!r} compressed size != uncompressed size')
            uncomp_bytes = comp_bytes
        else:
            decomp = zlib.decompressobj(-15)
            try:
                uncomp_bytes = decomp.decompress(comp_bytes, max_entry_bytes + 1)
                if not decomp.eof:
                    tail = decomp.flush(max_entry_bytes + 1 - len(uncomp_bytes))
                    uncomp_bytes += tail
            except zlib.error as exc:
                raise SystemExit(f'{path} corrupt deflate stream for {name!r}: {exc}')
            if len(uncomp_bytes) > max_entry_bytes:
                raise SystemExit(f'{path} decompressed stream exceeded entry limit for {name!r}')
            if not decomp.eof or decomp.unused_data:
                raise SystemExit(f'{path} incomplete or trailing deflate stream for {name!r}')
            if len(uncomp_bytes) != cd_usize:
                raise SystemExit(
                    f'{path} decompressed size mismatch for {name!r}: {len(uncomp_bytes)} != {cd_usize}'
                )

        actual_crc = zlib.crc32(uncomp_bytes) & 0xFFFFFFFF
        if actual_crc != cd_crc:
            raise SystemExit(f'{path} CRC-32 mismatch for {name!r}: 0x{actual_crc:08x} != 0x{cd_crc:08x}')

        names.append(name)
        cursor = next_cursor

    if cursor != cd_off:
        raise SystemExit(f'{path} has unexplained gap before Central Directory: {cd_off - cursor} bytes')

    return names


def check_zip_common(path: Path, expected_so, allowed_top_levels=None):
    names = validate_canonical_zip(path)
    presigned = sorted(n for n in names if SIG_ENTRY_RE.match(n))
    if presigned:
        raise SystemExit(f'{path} already contains signature entries before signing: {presigned}')
    if allowed_top_levels is not None:
        top_levels = {n.split('/', 1)[0] for n in names}
        unexpected_tops = sorted(top_levels - allowed_top_levels)
        if unexpected_tops:
            raise SystemExit(f'{path} contains unexpected top-level modules/entries: {unexpected_tops}')
    native_entries = sorted(
        n for n in names
        if not n.endswith('/') and (n.endswith('.so') or '/lib/' in f'/{n}')
    )
    if native_entries != sorted(expected_so):
        raise SystemExit(f'{path} unexpected native library entries: {native_entries} != {sorted(expected_so)}')
    fixtures = [n for n in names if Path(n).suffix.lower() in FIXTURE_SUFFIXES]
    if fixtures:
        raise SystemExit(f'{path} carries test certificate fixtures: {fixtures}')


def verify_unsigned_dist(
    dist: Path,
    tag: str,
    version: str,
    version_code: str,
    app_id: str,
    aapt2: str,
    bundletool_jar: str,
    expected_brand: str = 'krotri',
):
    """Inspect all 3 unsigned artifacts and return their verified SHA-256 digests.

    Note: checking `org.kysecurity.release.brand` and `org.kysecurity.release.channel` is a
    manifest consistency check that catches mislabelled or swapped files; it does not prove which
    flavor produced the code against a compromised build dependency (that protection comes from
    `gradle/verification-metadata.xml`, commit-pinned actions, and code review).
    """
    artifact_keys = {
        'play_aab_sha256': f'krotri-calendar-{tag}-play-unsigned.aab',
        'github_apk_sha256': f'krotri-calendar-{tag}-github-unsigned.apk',
        'fdroid_apk_sha256': f'krotri-calendar-{tag}-fdroid-unsigned.apk',
    }
    expected_artifacts = list(artifact_keys.values())
    expected_files = sorted(expected_artifacts + ['UNSIGNED_SHA256SUMS.txt'])
    actual_entries = sorted(p.name for p in dist.iterdir())
    if actual_entries != expected_files:
        raise SystemExit(f'Unexpected files in {dist}: {actual_entries} != {expected_files}')
    for name in expected_files:
        p = dist / name
        if p.is_symlink() or not p.is_file():
            raise SystemExit(f'Expected regular file in {dist}: {p}')

    sum_lines = [ln for ln in (dist / 'UNSIGNED_SHA256SUMS.txt').read_text().splitlines() if ln.strip()]
    recorded = {}
    for ln in sum_lines:
        parts = ln.split(None, 1)
        if len(parts) != 2:
            raise SystemExit(f'Malformed line in UNSIGNED_SHA256SUMS.txt: {ln!r}')
        digest, fname = parts[0].lower(), parts[1].lstrip('*')
        if fname in recorded:
            raise SystemExit(f'Duplicate entry in UNSIGNED_SHA256SUMS.txt: {fname}')
        recorded[fname] = digest
    if sorted(recorded.keys()) != sorted(expected_artifacts):
        raise SystemExit(f'UNSIGNED_SHA256SUMS.txt file mismatch: {sorted(recorded.keys())}')
    verified_digests = {}
    for out_key, fname in artifact_keys.items():
        actual_digest = hashlib.sha256((dist / fname).read_bytes()).hexdigest()
        if actual_digest != recorded[fname]:
            raise SystemExit(f'Checksum mismatch for {fname}: {actual_digest} != {recorded[fname]}')
        verified_digests[out_key] = actual_digest

    seen_variants = set()
    apk_expected_so = [f'lib/arm64-v8a/{lib}' for lib in EXPECTED_NATIVE_LIB_NAMES]
    aab_expected_so = [f'base/lib/arm64-v8a/{lib}' for lib in EXPECTED_NATIVE_LIB_NAMES]

    # Verify APKs via canonical ZIP validation + pinned aapt2 + manifest consistency metadata.
    for channel in ('github', 'fdroid'):
        apk = dist / f'krotri-calendar-{tag}-{channel}-unsigned.apk'
        check_zip_common(apk, expected_so=apk_expected_so)
        badging = subprocess.check_output([aapt2, 'dump', 'badging', str(apk)], text=True)
        m = re.search(r"^package: name='([^']+)' versionCode='([^']+)' versionName='([^']+)'", badging, re.M)
        if not m:
            raise SystemExit(f'Cannot parse aapt2 badging package header for {apk}')
        if m.group(1) != app_id or m.group(2) != version_code or m.group(3) != version:
            raise SystemExit(
                f'{apk} manifest mismatch: got ({m.group(1)}, {m.group(2)}, {m.group(3)}), '
                f'expected ({app_id}, {version_code}, {version})'
            )
        if re.search(r'^application-debuggable\b', badging, re.M):
            raise SystemExit(f'{apk} is marked debuggable in badging')
        xmltree = subprocess.check_output([aapt2, 'dump', 'xmltree', '--file', 'AndroidManifest.xml', str(apk)], text=True)
        for dm in re.finditer(r'android:debuggable\([^)]*\)=\s*(?:\(type 0x[0-9a-fA-F]+\))?([^\s]+)', xmltree):
            if parse_bool_or_int(dm.group(1)):
                raise SystemExit(f'{apk} has android:debuggable enabled ({dm.group(1)})')
        meta = parse_xmltree_app_metadata(xmltree, str(apk))
        found_brand = meta.get(BRAND_META_KEY)
        found_channel = meta.get(CHANNEL_META_KEY)
        if found_brand != expected_brand:
            raise SystemExit(f'{apk} wrong brand metadata: got {found_brand!r}, expected {expected_brand!r}')
        if found_channel != channel:
            raise SystemExit(f'{apk} wrong channel metadata: got {found_channel!r}, expected {channel!r}')
        variant_id = (m.group(1), found_brand, found_channel)
        if variant_id in seen_variants:
            raise SystemExit(f'Duplicate variant identity encountered: {variant_id}')
        seen_variants.add(variant_id)

    # Verify Play AAB via canonical ZIP validation + pinned Google bundletool + manifest metadata.
    aab = dist / f'krotri-calendar-{tag}-play-unsigned.aab'
    check_zip_common(
        aab,
        expected_so=aab_expected_so,
        allowed_top_levels={'BundleConfig.pb', 'BUNDLE-METADATA', 'base'},
    )
    manifest_xml = subprocess.check_output(
        ['java', '-jar', bundletool_jar, 'dump', 'manifest', '--bundle', str(aab)],
        text=True,
    )
    root = ET.fromstring(manifest_xml)
    if root.tag != 'manifest':
        raise SystemExit(f'{aab} root manifest tag is {root.tag!r}, expected manifest')
    found_pkg = root.attrib.get('package')
    found_vc = root.attrib.get(f'{ANDROID_NS}versionCode')
    found_vn = root.attrib.get(f'{ANDROID_NS}versionName')
    if found_pkg != app_id or found_vc != version_code or found_vn != version:
        raise SystemExit(
            f'{aab} manifest mismatch: got ({found_pkg}, {found_vc}, {found_vn}), '
            f'expected ({app_id}, {version_code}, {version})'
        )
    apps = root.findall('application')
    if len(apps) != 1:
        raise SystemExit(f'{aab} expected exactly 1 <application> element, found {len(apps)}')
    if parse_bool_or_int(apps[0].attrib.get(f'{ANDROID_NS}debuggable')):
        raise SystemExit(f'{aab} has android:debuggable enabled')
    aab_meta = {}
    for elem in apps[0].findall('meta-data'):
        k = elem.attrib.get(f'{ANDROID_NS}name')
        v = elem.attrib.get(f'{ANDROID_NS}value')
        if k in (BRAND_META_KEY, CHANNEL_META_KEY):
            if k in aab_meta:
                raise SystemExit(f'{aab} has duplicate <meta-data> for {k}')
            if not v:
                raise SystemExit(f'{aab} has missing or empty value for {k}')
            aab_meta[k] = v
    found_brand = aab_meta.get(BRAND_META_KEY)
    found_channel = aab_meta.get(CHANNEL_META_KEY)
    if found_brand != expected_brand:
        raise SystemExit(f'{aab} wrong brand metadata: got {found_brand!r}, expected {expected_brand!r}')
    if found_channel != 'play':
        raise SystemExit(f'{aab} wrong channel metadata: got {found_channel!r}, expected \'play\'')
    variant_id = (found_pkg, found_brand, found_channel)
    if variant_id in seen_variants:
        raise SystemExit(f'Duplicate variant identity encountered: {variant_id}')
    seen_variants.add(variant_id)

    expected_variants = {
        (app_id, expected_brand, 'play'),
        (app_id, expected_brand, 'github'),
        (app_id, expected_brand, 'fdroid'),
    }
    if seen_variants != expected_variants:
        raise SystemExit(f'Variant set mismatch: {seen_variants} != {expected_variants}')

    print(
        f'Verified all 3 unsigned artifacts: {app_id} {version} ({version_code}), '
        f'manifest labels brand={expected_brand}, channels=play/github/fdroid, '
        f'canonical ZIPs, arm64-v8a only, non-debuggable.'
    )
    return verified_digests


def run_inspect_unsigned_cli(argv):
    digests = verify_unsigned_dist(
        Path(argv[0]), argv[1], argv[2], argv[3], argv[4], argv[5], argv[6]
    )
    with open(argv[7], 'a', encoding='utf-8') as out:
        for key, val in digests.items():
            out.write(f'{key}={val}\n')
# === END INSPECT_UNSIGNED ===


# === BEGIN STAGE_DIGESTS ===
import hashlib
import re
import sys
from pathlib import Path

HEX64_RE = re.compile(r'^[0-9a-f]{64}$')


def verify_and_stage_inspected_digests(
    dist: Path,
    staged: Path,
    tag: str,
    play_sha: str,
    github_sha: str,
    fdroid_sha: str,
):
    expected_digests = {
        f'krotri-calendar-{tag}-play-unsigned.aab': play_sha,
        f'krotri-calendar-{tag}-github-unsigned.apk': github_sha,
        f'krotri-calendar-{tag}-fdroid-unsigned.apk': fdroid_sha,
    }
    for fname, digest in expected_digests.items():
        if not digest:
            raise SystemExit(f'Missing or empty inspected SHA-256 digest for {fname}')
        if not HEX64_RE.match(digest):
            raise SystemExit(f'Malformed inspected SHA-256 digest for {fname}: {digest!r}')

    expected_files = sorted(list(expected_digests.keys()) + ['UNSIGNED_SHA256SUMS.txt'])
    actual_entries = sorted(p.name for p in dist.iterdir())
    if actual_entries != expected_files:
        raise SystemExit(f'Unexpected files in {dist}: {actual_entries} != {expected_files}')
    for name in expected_files:
        p = dist / name
        if p.is_symlink() or not p.is_file():
            raise SystemExit(f'Expected regular non-symlink file in {dist}: {p}')

    sum_lines = [ln for ln in (dist / 'UNSIGNED_SHA256SUMS.txt').read_text().splitlines() if ln.strip()]
    recorded = {}
    for ln in sum_lines:
        parts = ln.split(None, 1)
        if len(parts) != 2:
            raise SystemExit(f'Malformed line in UNSIGNED_SHA256SUMS.txt: {ln!r}')
        digest, fname = parts[0].lower(), parts[1].lstrip('*')
        if not HEX64_RE.match(digest):
            raise SystemExit(f'Malformed digest in UNSIGNED_SHA256SUMS.txt for {fname}: {digest!r}')
        if fname in recorded:
            raise SystemExit(f'Duplicate entry in UNSIGNED_SHA256SUMS.txt: {fname}')
        recorded[fname] = digest
    if recorded != expected_digests:
        raise SystemExit(
            f'UNSIGNED_SHA256SUMS.txt does not match inspect-unsigned digests: {recorded} != {expected_digests}'
        )

    verified_bytes = {}
    for fname, expected_digest in expected_digests.items():
        data = (dist / fname).read_bytes()
        actual_digest = hashlib.sha256(data).hexdigest()
        if actual_digest != expected_digest:
            raise SystemExit(
                f'Refusing to sign {fname}: SHA-256 {actual_digest} != inspected digest {expected_digest}'
            )
        verified_bytes[fname] = data

    staged.mkdir(parents=True, exist_ok=True)
    for fname, data in verified_bytes.items():
        (staged / fname).write_bytes(data)
    print(f'Verified all 3 unsigned artifacts match inspect-unsigned SHA-256 digests and staged into {staged}.')


def run_stage_digests_cli(argv):
    verify_and_stage_inspected_digests(
        Path(argv[0]), Path(argv[1]), argv[2], argv[3], argv[4], argv[5]
    )
# === END STAGE_DIGESTS ===


# === BEGIN VERIFY_SIGNED_EQUIVALENCE ===
import hashlib
import re
import sys
from pathlib import Path
from zipfile import ZipFile

AAB_SIG_BASE = 'RELEASE'
ANY_V1_SIG_RE = re.compile(r'^META-INF/[^/]+\.(SF|RSA|DSA|EC)$', re.IGNORECASE)
EXACT_AAB_BLOCK_FILES = {
    f'META-INF/{AAB_SIG_BASE}.RSA',
    f'META-INF/{AAB_SIG_BASE}.EC',
    f'META-INF/{AAB_SIG_BASE}.DSA',
}


def _read_decompressed_zip_hashes(path: Path):
    with ZipFile(path) as zf:
        names = zf.namelist()
        if len(names) != len(set(names)):
            seen = set()
            dups = sorted({n for n in names if n in seen or seen.add(n)})
            raise SystemExit(f'{path} contains duplicate ZIP entries: {dups}')
        file_hashes = {}
        non_meta_dirs = set()
        for name in names:
            if name.endswith('/'):
                if not name.startswith('META-INF/'):
                    non_meta_dirs.add(name)
                continue
            file_hashes[name] = hashlib.sha256(zf.read(name)).hexdigest()
    return file_hashes, non_meta_dirs


def verify_signed_zip_equivalence(unsigned_path: Path, signed_path: Path, *, allow_jarsigner_release_sig: bool):
    """Verify every ZIP entry's decompressed content is unchanged between unsigned and signed archives.

    For Play AAB (`allow_jarsigner_release_sig=True`, signed with `jarsigner -sigfile RELEASE`),
    allows ONLY the exact added signature files: `META-INF/MANIFEST.MF`, `META-INF/RELEASE.SF`,
    and one of `META-INF/RELEASE.{RSA,EC,DSA}`.
    For APKs (`allow_jarsigner_release_sig=False`, minSdk 31 signed with v2/v3 APK Signing Block
    only), allows ZERO added ZIP entries.
    """
    unsigned_hashes, unsigned_dirs = _read_decompressed_zip_hashes(unsigned_path)
    signed_hashes, signed_dirs = _read_decompressed_zip_hashes(signed_path)

    presigned = sorted(n for n in unsigned_hashes if ANY_V1_SIG_RE.match(n))
    if presigned:
        raise SystemExit(f'Unsigned archive {unsigned_path} already contains signature entries: {presigned}')

    if signed_dirs != unsigned_dirs:
        raise SystemExit(
            f'Signed archive {signed_path} directory entries changed: '
            f'added={sorted(signed_dirs - unsigned_dirs)}, removed={sorted(unsigned_dirs - signed_dirs)}'
        )

    removed = sorted(set(unsigned_hashes) - set(signed_hashes))
    if removed:
        raise SystemExit(f'Signed archive {signed_path} dropped inspected entries: {removed}')

    modified = []
    for name in sorted(set(unsigned_hashes) & set(signed_hashes)):
        if name == 'META-INF/MANIFEST.MF' and allow_jarsigner_release_sig:
            continue
        if signed_hashes[name] != unsigned_hashes[name]:
            modified.append(name)
    if modified:
        raise SystemExit(f'Signed archive {signed_path} modified decompressed content of entries: {modified}')

    added = sorted(set(signed_hashes) - set(unsigned_hashes))
    if not allow_jarsigner_release_sig:
        if added:
            raise SystemExit(f'Signed APK {signed_path} contains unexpected added ZIP entries: {added}')
    else:
        allowed_fixed = {'META-INF/MANIFEST.MF', f'META-INF/{AAB_SIG_BASE}.SF'}
        unexpected = [n for n in added if n not in allowed_fixed and n not in EXACT_AAB_BLOCK_FILES]
        if unexpected:
            raise SystemExit(f'Signed AAB {signed_path} contains unexpected added ZIP entries: {unexpected}')
        if 'META-INF/MANIFEST.MF' not in signed_hashes:
            raise SystemExit(f'Signed AAB {signed_path} missing META-INF/MANIFEST.MF')
        if f'META-INF/{AAB_SIG_BASE}.SF' not in added:
            raise SystemExit(f'Signed AAB {signed_path} missing META-INF/{AAB_SIG_BASE}.SF')
        blocks = [n for n in added if n in EXACT_AAB_BLOCK_FILES]
        if len(blocks) != 1:
            raise SystemExit(f'Signed AAB {signed_path} expected exactly 1 {AAB_SIG_BASE} signature block, got {blocks}')

    print(
        f'Verified decompressed-entry equivalence for {signed_path.name}: '
        f'{len(unsigned_hashes)} inspected entries unchanged, {len(added)} expected signature entries added.'
    )


def verify_all_signed_release_artifacts(unsigned_dir: Path, signed_dir: Path, tag: str):
    """Single entry point verifying decompressed-entry equivalence for all 3 release artifacts."""
    verify_signed_zip_equivalence(
        unsigned_dir / f'krotri-calendar-{tag}-play-unsigned.aab',
        signed_dir / f'krotri-calendar-{tag}-play.aab',
        allow_jarsigner_release_sig=True,
    )
    for channel in ('github', 'fdroid'):
        verify_signed_zip_equivalence(
            unsigned_dir / f'krotri-calendar-{tag}-{channel}-unsigned.apk',
            signed_dir / f'krotri-calendar-{tag}-{channel}.apk',
            allow_jarsigner_release_sig=False,
        )


def run_verify_signed_equivalence_cli(argv):
    verify_all_signed_release_artifacts(Path(argv[0]), Path(argv[1]), argv[2])
# === END VERIFY_SIGNED_EQUIVALENCE ===
