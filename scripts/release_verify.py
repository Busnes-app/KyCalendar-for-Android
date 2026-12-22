#!/usr/bin/env python3
"""Release artifact inspection, digest staging, and post-sign ZIP equivalence checks.

This module is the canonical source for the three verification blocks embedded inline in
`.github/workflows/release.yml` (kept inline there so `inspect-unsigned` and `sign-and-publish`
run zero repository code from a checkout). `scripts/test_release_verify.py` verifies exact
byte-for-byte parity between the marker-delimited blocks here and `.github/workflows/release.yml`
and tests every gate against hostile fixtures in CI.
"""

from pathlib import Path

# === BEGIN INSPECT_UNSIGNED ===
import hashlib
import re
import subprocess
import xml.etree.ElementTree as ET
from pathlib import Path
from zipfile import ZipFile

ANDROID_NS = '{http://schemas.android.com/apk/res/android}'
FIXTURE_SUFFIXES = {'.pem', '.key', '.crt', '.p12', '.jks'}
SIG_ENTRY_RE = re.compile(r'^META-INF/[^/]+\.(SF|RSA|DSA|EC)$', re.IGNORECASE)
BRAND_META_KEY = 'org.kysecurity.release.brand'
CHANNEL_META_KEY = 'org.kysecurity.release.channel'
XMLTREE_ELEM_RE = re.compile(r'^(\s*)E:\s+([^\s(]+)')
XMLTREE_ATTR_STR_RE = re.compile(
    r'^\s*A:\s+(?:http://schemas\.android\.com/apk/res/android:|android:)(name|value)\([^)]*\)="([^"]*)"'
)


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


def check_zip_common(path: Path, expected_so, allowed_top_levels=None):
    with ZipFile(path) as zf:
        names = zf.namelist()
        if len(names) != len(set(names)):
            seen = set()
            dups = sorted({n for n in names if n in seen or seen.add(n)})
            raise SystemExit(f'{path} contains duplicate ZIP entries: {dups}')
        presigned = sorted(n for n in names if SIG_ENTRY_RE.match(n))
        if presigned:
            raise SystemExit(f'{path} already contains signature entries before signing: {presigned}')
        if allowed_top_levels is not None:
            top_levels = {n.split('/', 1)[0] for n in names}
            unexpected_tops = sorted(top_levels - allowed_top_levels)
            if unexpected_tops:
                raise SystemExit(f'{path} contains unexpected top-level modules/entries: {unexpected_tops}')
        native_entries = [
            n for n in names
            if not n.endswith('/') and (n.endswith('.so') or '/lib/' in f'/{n}')
        ]
        if native_entries != expected_so:
            raise SystemExit(f'{path} unexpected native library entries: {native_entries} != {expected_so}')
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

    # Verify APKs via pinned aapt2 + full ZIP inspection + manifest brand/channel identity.
    for channel in ('github', 'fdroid'):
        apk = dist / f'krotri-calendar-{tag}-{channel}-unsigned.apk'
        check_zip_common(apk, expected_so=['lib/arm64-v8a/libgojni.so'])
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

    # Verify Play AAB via pinned Google bundletool dump manifest + full ZIP inspection + brand/channel identity.
    aab = dist / f'krotri-calendar-{tag}-play-unsigned.aab'
    check_zip_common(
        aab,
        expected_so=['base/lib/arm64-v8a/libgojni.so'],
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

    print(f'Verified all 3 unsigned artifacts: {app_id} {version} ({version_code}), brand={expected_brand}, channels=play/github/fdroid, arm64-v8a only, non-debuggable.')
    return verified_digests
# === END INSPECT_UNSIGNED ===


# === BEGIN STAGE_DIGESTS ===
import hashlib
import re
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
# === END STAGE_DIGESTS ===


# === BEGIN VERIFY_SIGNED_EQUIVALENCE ===
import hashlib
import re
from pathlib import Path
from zipfile import ZipFile

V1_SF_RE = re.compile(r'^META-INF/([A-Za-z0-9_-]{1,64})\.SF$')
V1_BLOCK_RE = re.compile(r'^META-INF/([A-Za-z0-9_-]{1,64})\.(RSA|DSA|EC)$')


def _read_zip_hashes(path: Path):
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


def verify_signed_zip_equivalence(unsigned_path: Path, signed_path: Path, require_v1_signature: bool):
    """Compare every ZIP entry's name and SHA-256 hash between unsigned and signed archives."""
    unsigned_hashes, unsigned_dirs = _read_zip_hashes(unsigned_path)
    signed_hashes, signed_dirs = _read_zip_hashes(signed_path)

    presigned = sorted(n for n in unsigned_hashes if V1_SF_RE.match(n) or V1_BLOCK_RE.match(n))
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
        if name == 'META-INF/MANIFEST.MF' and require_v1_signature:
            continue
        if signed_hashes[name] != unsigned_hashes[name]:
            modified.append(name)
    if modified:
        raise SystemExit(f'Signed archive {signed_path} modified inspected entries: {modified}')

    added = sorted(set(signed_hashes) - set(unsigned_hashes))
    sf_bases = []
    block_bases = []
    unexpected_added = []
    for name in added:
        if name == 'META-INF/MANIFEST.MF':
            continue
        m_sf = V1_SF_RE.match(name)
        if m_sf:
            sf_bases.append(m_sf.group(1))
            continue
        m_blk = V1_BLOCK_RE.match(name)
        if m_blk:
            block_bases.append(m_blk.group(1))
            continue
        unexpected_added.append(name)

    if unexpected_added:
        raise SystemExit(f'Signed archive {signed_path} contains unexpected added entries: {unexpected_added}')

    has_any_v1 = bool(sf_bases or block_bases or ('META-INF/MANIFEST.MF' in added))
    if require_v1_signature or has_any_v1:
        if 'META-INF/MANIFEST.MF' not in signed_hashes:
            raise SystemExit(f'Signed archive {signed_path} missing META-INF/MANIFEST.MF for v1 signature')
        if len(sf_bases) != 1 or len(block_bases) != 1 or sf_bases[0] != block_bases[0]:
            raise SystemExit(
                f'Signed archive {signed_path} has incomplete or mismatched v1 signature files: '
                f'sf={sf_bases}, block={block_bases}'
            )

    print(
        f'Verified signed ZIP equivalence for {signed_path.name}: '
        f'{len(unsigned_hashes)} inspected entries unchanged, {len(added)} signature entries added.'
    )
# === END VERIFY_SIGNED_EQUIVALENCE ===
