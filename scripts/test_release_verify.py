#!/usr/bin/env python3
"""Hostile-fixture tests, call-site guards, and release.yml parity checks."""

import hashlib
import os
import re
import stat
import struct
import sys
import tempfile
import textwrap
import unittest
import zlib
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZIP_STORED, ZipFile

REPO_ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO_ROOT / 'scripts'))

import release_verify as rv  # noqa: E402

WORKFLOW_PATH = REPO_ROOT / '.github' / 'workflows' / 'release.yml'
SCRIPT_PATH = REPO_ROOT / 'scripts' / 'release_verify.py'

TAG = 'v0.1.2'
VERSION = '0.1.2'
VERSION_CODE = '3'
APP_ID = 'org.kysecurity.calendar'


def extract_marker_block(text: str, marker: str) -> str:
    pattern = rf'# === BEGIN {marker} ===\n(.*?)\n\s*# === END {marker} ==='
    matches = re.findall(pattern, text, re.S)
    if len(matches) != 1:
        raise AssertionError(f'Expected 1 {marker} block, found {len(matches)}')
    return textwrap.dedent(matches[0]).strip()


def extract_heredoc_body(workflow_text: str, marker: str) -> str:
    heredocs = re.findall(r"<<'PY'\n(.*?)\n[ \t]+PY(?:\n|$)", workflow_text, re.S)
    matches = [textwrap.dedent(h).strip() for h in heredocs if f'# === BEGIN {marker} ===' in h]
    if len(matches) != 1:
        raise AssertionError(f'Expected 1 Python heredoc containing {marker}, found {len(matches)}')
    return matches[0]


def assert_workflow_parity(workflow_text: str, script_text: str):
    """Enforce exact parity of all three blocks AND their single-entry-point call sites."""
    expected_calls = {
        'INSPECT_UNSIGNED': 'run_inspect_unsigned_cli(sys.argv[1:])',
        'STAGE_DIGESTS': 'run_stage_digests_cli(sys.argv[1:])',
        'VERIFY_SIGNED_EQUIVALENCE': 'run_verify_signed_equivalence_cli(sys.argv[1:])',
    }
    for marker, call_line in expected_calls.items():
        script_block = extract_marker_block(script_text, marker)
        expected_heredoc = f'# === BEGIN {marker} ===\n{script_block}\n# === END {marker} ===\n{call_line}'
        actual_heredoc = extract_heredoc_body(workflow_text, marker)
        if actual_heredoc != expected_heredoc:
            raise AssertionError(
                f'release.yml heredoc or call site for {marker} drifted from scripts/release_verify.py'
            )
    if '-sigfile RELEASE' not in workflow_text:
        raise AssertionError('release.yml must pass `-sigfile RELEASE` to jarsigner')
    if '--v1-signing-enabled false' not in workflow_text:
        raise AssertionError('release.yml must pass `--v1-signing-enabled false` to apksigner')


def write_zip_entries(path: Path, entries, *, compression=ZIP_DEFLATED):
    with ZipFile(path, 'w', compression=compression) as zf:
        for name, data in entries:
            zf.writestr(name, data)


def build_raw_zip(
    entries,
    *,
    prepend: bytes = b'',
    trailing: bytes = b'',
    gap_before_first: int = 0,
    gap_between: int = 0,
    gap_before_cd: int = 0,
    archive_comment: bytes = b'',
    append_zip64_locator: bool = False,
):
    """Build a raw ZIP byte string with controllable structural anomalies for hostile tests.

    Each entry is a dict with keys:
      name (bytes), data (bytes), method (int, default 0), flags (int, default 0),
      local_name (bytes, optional), local_method (int, optional), local_csize (int, optional),
      local_usize (int, optional), local_crc (int, optional), cd_crc (int, optional),
      use_data_descriptor (bool, default False).
    """
    out = bytearray(prepend)
    if gap_before_first:
        out.extend(b'\x00' * gap_before_first)

    cd = bytearray()
    for idx, spec in enumerate(entries):
        if idx > 0 and gap_between:
            out.extend(b'\x00' * gap_between)
        local_off = len(out)
        name_bytes = spec['name']
        data = spec['data']
        method = spec.get('method', 0)
        flags = spec.get('flags', 0)
        use_dd = spec.get('use_data_descriptor', False)
        if use_dd:
            flags |= 0x0008
        crc = zlib.crc32(data) & 0xFFFFFFFF
        if method == 8:
            comp_obj = zlib.compressobj(9, zlib.DEFLATED, -15)
            comp = comp_obj.compress(data) + comp_obj.flush()
        else:
            comp = data

        cd_crc = spec.get('cd_crc', crc)
        local_name = spec.get('local_name', name_bytes)
        local_method = spec.get('local_method', method)
        local_crc = 0 if use_dd else spec.get('local_crc', cd_crc)
        local_csize = 0 if use_dd else spec.get('local_csize', len(comp))
        local_usize = 0 if use_dd else spec.get('local_usize', len(data))

        out.extend(b'PK\x03\x04')
        out.extend(
            struct.pack(
                '<HHHHHIIIHH',
                20, flags, local_method, 0, 0,
                local_crc, local_csize, local_usize,
                len(local_name), 0,
            )
        )
        out.extend(local_name)
        out.extend(comp)
        if use_dd:
            out.extend(b'PK\x07\x08')
            out.extend(struct.pack('<III', cd_crc, len(comp), len(data)))

        cd.extend(b'PK\x01\x02')
        cd.extend(
            struct.pack(
                '<HHHHHHIIIHHHHHII',
                20, 20, flags, method, 0, 0,
                cd_crc, len(comp), len(data),
                len(name_bytes), 0, 0, 0, 0, 0, local_off,
            )
        )
        cd.extend(name_bytes)

    if gap_before_cd:
        out.extend(b'\x00' * gap_before_cd)
    cd_off = len(out)
    out.extend(cd)
    if append_zip64_locator:
        out.extend(b'PK\x06\x07' + b'\x00' * 16)
    out.extend(b'PK\x05\x06')
    out.extend(
        struct.pack(
            '<HHHHIIH',
            0, 0, len(entries), len(entries), len(cd), cd_off, len(archive_comment),
        )
    )
    out.extend(archive_comment)
    out.extend(trailing)
    return bytes(out)


def make_valid_unsigned_dist(root: Path, *, tag: str = TAG):
    dist = root / 'unsigned-dist'
    dist.mkdir()

    aab_name = f'krotri-calendar-{tag}-play-unsigned.aab'
    gh_name = f'krotri-calendar-{tag}-github-unsigned.apk'
    fd_name = f'krotri-calendar-{tag}-fdroid-unsigned.apk'

    write_zip_entries(
        dist / aab_name,
        [
            ('BundleConfig.pb', b'bundle-config'),
            ('base/manifest/AndroidManifest.xml', b'aab-manifest'),
            ('base/dex/classes.dex', b'aab-dex-play'),
            ('base/lib/arm64-v8a/libandroidx.graphics.path.so', b'\x7fELF-gfx'),
            ('base/lib/arm64-v8a/libgojni.so', b'\x7fELF-play'),
        ],
    )
    write_zip_entries(
        dist / gh_name,
        [
            ('AndroidManifest.xml', b'apk-manifest-github'),
            ('classes.dex', b'apk-dex-github'),
            ('res/9N.9.png', b'png-upper'),
            ('res/9n.9.png', b'png-lower'),
            ('lib/arm64-v8a/libandroidx.graphics.path.so', b'\x7fELF-gfx'),
            ('lib/arm64-v8a/libgojni.so', b'\x7fELF-github'),
        ],
    )
    write_zip_entries(
        dist / fd_name,
        [
            ('AndroidManifest.xml', b'apk-manifest-fdroid'),
            ('classes.dex', b'apk-dex-fdroid'),
            ('lib/arm64-v8a/libandroidx.graphics.path.so', b'\x7fELF-gfx'),
            ('lib/arm64-v8a/libgojni.so', b'\x7fELF-fdroid'),
        ],
    )

    digests = {}
    lines = []
    for name in (aab_name, gh_name, fd_name):
        h = hashlib.sha256((dist / name).read_bytes()).hexdigest()
        digests[name] = h
        lines.append(f'{h}  {name}\n')
    (dist / 'UNSIGNED_SHA256SUMS.txt').write_text(''.join(lines))
    return dist, digests[aab_name], digests[gh_name], digests[fd_name]


def write_fake_tools(
    root: Path,
    *,
    apk_specs=None,
    aab_pkg=APP_ID,
    aab_vc=VERSION_CODE,
    aab_vn=VERSION,
    aab_debuggable='false',
    aab_brand='krotri',
    aab_channel='play',
    aab_dup_brand=False,
):
    if apk_specs is None:
        apk_specs = {
            'github': dict(pkg=APP_ID, vc=VERSION_CODE, vn=VERSION, debug='false', brand='krotri', channel='github'),
            'fdroid': dict(pkg=APP_ID, vc=VERSION_CODE, vn=VERSION, debug='false', brand='krotri', channel='fdroid'),
        }

    bin_dir = root / 'bin'
    bin_dir.mkdir(exist_ok=True)

    aapt2_lines = ['#!/usr/bin/env python3', 'import sys', f'SPECS = {apk_specs!r}', 'cmd = sys.argv[2]', 'apk = sys.argv[-1]']
    aapt2_lines += [
        'spec = SPECS["github"] if "github" in apk else SPECS["fdroid"]',
        'if cmd == "badging":',
        '    print(f"package: name=\'{spec[\'pkg\']}\' versionCode=\'{spec[\'vc\']}\' versionName=\'{spec[\'vn\']}\'")',
        '    if spec.get("badging_debuggable"):',
        '        print("application-debuggable")',
        'else:',
        '    print("N: android=http://schemas.android.com/apk/res/android (line=2)")',
        '    print("  E: manifest (line=2)")',
        '    print("    E: application (line=22)")',
        '    if spec.get("debug") is not None:',
        '        print(f"      A: http://schemas.android.com/apk/res/android:debuggable(0x0101000f)={spec[\'debug\']}")',
        '    if spec.get("brand") is not None:',
        '        print("      E: meta-data (line=36)")',
        '        print("        A: http://schemas.android.com/apk/res/android:name(0x01010003)=\\"org.kysecurity.release.brand\\" (Raw: \\"org.kysecurity.release.brand\\")")',
        '        print(f"        A: http://schemas.android.com/apk/res/android:value(0x01010024)=\\"{spec[\'brand\']}\\" (Raw: \\"{spec[\'brand\']}\\")")',
        '    if spec.get("dup_brand"):',
        '        print("      E: meta-data (line=37)")',
        '        print("        A: http://schemas.android.com/apk/res/android:name(0x01010003)=\\"org.kysecurity.release.brand\\" (Raw: \\"org.kysecurity.release.brand\\")")',
        '        print(f"        A: http://schemas.android.com/apk/res/android:value(0x01010024)=\\"{spec[\'brand\']}\\" (Raw: \\"{spec[\'brand\']}\\")")',
        '    if spec.get("channel") is not None:',
        '        print("      E: meta-data (line=39)")',
        '        print("        A: http://schemas.android.com/apk/res/android:name(0x01010003)=\\"org.kysecurity.release.channel\\" (Raw: \\"org.kysecurity.release.channel\\")")',
        '        print(f"        A: http://schemas.android.com/apk/res/android:value(0x01010024)=\\"{spec[\'channel\']}\\" (Raw: \\"{spec[\'channel\']}\\")")',
    ]
    fake_aapt2 = bin_dir / 'aapt2'
    fake_aapt2.write_text('\n'.join(aapt2_lines) + '\n')
    fake_aapt2.chmod(fake_aapt2.stat().st_mode | stat.S_IEXEC)

    meta_xml = []
    if aab_brand is not None:
        meta_xml.append(f'<meta-data android:name="org.kysecurity.release.brand" android:value="{aab_brand}" />')
    if aab_dup_brand:
        meta_xml.append(f'<meta-data android:name="org.kysecurity.release.brand" android:value="{aab_brand}" />')
    if aab_channel is not None:
        meta_xml.append(f'<meta-data android:name="org.kysecurity.release.channel" android:value="{aab_channel}" />')
    debug_attr = f' android:debuggable="{aab_debuggable}"' if aab_debuggable is not None else ''
    manifest_xml = (
        f'<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
        f'package="{aab_pkg}" android:versionCode="{aab_vc}" android:versionName="{aab_vn}">'
        f'<application{debug_attr}>{"".join(meta_xml)}</application></manifest>'
    )
    fake_java = bin_dir / 'java'
    fake_java.write_text(f"#!/bin/sh\ncat <<'XML'\n{manifest_xml}\nXML\n")
    fake_java.chmod(fake_java.stat().st_mode | stat.S_IEXEC)

    return str(fake_aapt2), str(bin_dir / 'bundletool.jar'), str(bin_dir)


class ReleaseWorkflowParityTest(unittest.TestCase):
    def test_release_yml_matches_scripts_and_single_call_sites(self):
        assert_workflow_parity(WORKFLOW_PATH.read_text(), SCRIPT_PATH.read_text())

    def test_dropping_fdroid_in_workflow_copy_fails_parity_guard(self):
        wf = WORKFLOW_PATH.read_text()
        script = SCRIPT_PATH.read_text()
        # Mutate 1: shorten the single entry point inside the workflow copy to drop fdroid
        mutated_inner = wf.replace("for channel in ('github', 'fdroid'):", "for channel in ('github',):")
        self.assertNotEqual(mutated_inner, wf)
        with self.assertRaises(AssertionError):
            assert_workflow_parity(mutated_inner, script)
        # Mutate 2: replace the post-marker CLI call site with a custom call skipping fdroid
        mutated_call = wf.replace(
            'run_verify_signed_equivalence_cli(sys.argv[1:])',
            "verify_signed_zip_equivalence(Path(sys.argv[1]) / f'krotri-calendar-{sys.argv[3]}-github-unsigned.apk', Path(sys.argv[2]) / f'krotri-calendar-{sys.argv[3]}-github.apk', allow_jarsigner_release_sig=False)",
        )
        self.assertNotEqual(mutated_call, wf)
        with self.assertRaises(AssertionError):
            assert_workflow_parity(mutated_call, script)

    def test_release_yml_job_boundaries(self):
        wf = WORKFLOW_PATH.read_text()
        sign_section = wf.split('\n  sign-and-publish:\n', 1)[1]
        non_comment_lines = '\n'.join(
            ln for ln in sign_section.splitlines() if not ln.lstrip().startswith('#')
        )
        self.assertNotIn('actions/checkout', non_comment_lines)
        self.assertNotIn('bundletool', non_comment_lines.lower())
        self.assertNotIn('aapt2', non_comment_lines.lower())

        insp_section = wf.split('\n  inspect-unsigned:\n', 1)[1].split('\n  sign-and-publish:\n', 1)[0]
        insp_non_comment = '\n'.join(
            ln for ln in insp_section.splitlines() if not ln.lstrip().startswith('#')
        )
        self.assertNotIn('actions/checkout', insp_non_comment)
        self.assertNotIn('environment:', insp_non_comment)
        self.assertNotIn('id-token:', insp_non_comment)
        self.assertIn('contents: read', insp_non_comment)


class CanonicalZipValidatorHostileFixturesTest(unittest.TestCase):
    def _assert_zip_fails(self, raw_bytes: bytes, expected_substr: str, **kwargs):
        with tempfile.TemporaryDirectory() as td:
            p = Path(td) / 'hostile.zip'
            p.write_bytes(raw_bytes)
            with self.assertRaises(SystemExit) as cm:
                rv.validate_canonical_zip(p, **kwargs)
            self.assertIn(expected_substr, str(cm.exception))

    def test_valid_data_descriptor_and_aapt2_res_case_names_pass(self):
        with tempfile.TemporaryDirectory() as td:
            p = Path(td) / 'good.zip'
            p.write_bytes(
                build_raw_zip([
                    {'name': b'AndroidManifest.xml', 'data': b'manifest', 'method': 8, 'use_data_descriptor': True},
                    {'name': b'res/9N.9.png', 'data': b'upper', 'method': 0},
                    {'name': b'res/9n.9.png', 'data': b'lower', 'method': 0},
                ])
            )
            names = rv.validate_canonical_zip(p)
            self.assertEqual(names, ['AndroidManifest.xml', 'res/9N.9.png', 'res/9n.9.png'])

    def test_rejects_prepended_trailing_comment_gaps_and_zip64(self):
        base = [{'name': b'a.txt', 'data': b'hello'}, {'name': b'b.txt', 'data': b'world'}]
        self._assert_zip_fails(build_raw_zip(base, prepend=b'JUNK'), 'prepended data')
        self._assert_zip_fails(build_raw_zip(base, trailing=b'TAIL'), 'trailing data')
        self._assert_zip_fails(build_raw_zip(base, archive_comment=b'hi'), 'trailing data or non-empty archive comment')
        self._assert_zip_fails(build_raw_zip(base, gap_between=8), 'unexplained gap')
        self._assert_zip_fails(build_raw_zip(base, gap_before_cd=16), 'unexplained gap before Central Directory')
        self._assert_zip_fails(build_raw_zip(base, append_zip64_locator=True), 'ZIP64 EOCD locator')

    def test_rejects_local_central_mismatches_encryption_and_bad_method(self):
        self._assert_zip_fails(
            build_raw_zip([{'name': b'a.txt', 'local_name': b'b.txt', 'data': b'hi'}]),
            'local/central filename mismatch',
        )
        self._assert_zip_fails(
            build_raw_zip([{'name': b'a.txt', 'local_usize': 99, 'data': b'hi'}]),
            'local/central size or CRC header mismatch',
        )
        self._assert_zip_fails(
            build_raw_zip([{'name': b'a.txt', 'local_method': 8, 'method': 0, 'data': b'hi'}]),
            'local/central method mismatch',
        )
        self._assert_zip_fails(
            build_raw_zip([{'name': b'a.txt', 'flags': 0x0001, 'data': b'hi'}]),
            'encrypted ZIP entry',
        )
        self._assert_zip_fails(
            build_raw_zip([{'name': b'a.txt', 'method': 12, 'data': b'hi'}]),
            'unsupported ZIP compression method',
        )

    def test_rejects_unsafe_and_case_colliding_names(self):
        for bad_name, expected in [
            (b'/etc/passwd', 'absolute ZIP entry name'),
            (b'base/../evil.dex', 'unsafe path segment'),
            (b'base\\evil.dex', 'backslash in ZIP entry name'),
            (b'res/bad\x01name.xml', 'control character'),
        ]:
            with self.subTest(bad_name=bad_name):
                self._assert_zip_fails(build_raw_zip([{'name': bad_name, 'data': b'x'}]), expected)

        self._assert_zip_fails(
            build_raw_zip([
                {'name': b'AndroidManifest.xml', 'data': b'a'},
                {'name': b'androidmanifest.xml', 'data': b'b'},
            ]),
            'case-colliding ZIP entry names',
        )

    def test_rejects_bad_crc_zip_bomb_and_size_entry_limits(self):
        self._assert_zip_fails(
            build_raw_zip([{'name': b'a.txt', 'data': b'hello', 'cd_crc': 0xDEADBEEF}]),
            'CRC-32 mismatch',
        )
        # 256 KiB of zeroes deflates >250x, triggering ratio limit
        self._assert_zip_fails(
            build_raw_zip([{'name': b'bomb.bin', 'data': b'\x00' * (256 * 1024), 'method': 8}]),
            'exceeds compression ratio limit',
        )
        self._assert_zip_fails(
            build_raw_zip([{'name': f'f{i}.txt'.encode(), 'data': b'x'} for i in range(5)]),
            'exceeds max ZIP entry count',
            max_entries=4,
        )
        self._assert_zip_fails(
            build_raw_zip([{'name': b'big.bin', 'data': b'x' * 100}]),
            'exceeds uncompressed limit',
            max_entry_bytes=50,
        )


class ReleaseVerifyHostileFixturesTest(unittest.TestCase):
    def _run_inspect(self, dist: Path, aapt2: str, bundletool_jar: str, bin_dir: str):
        old_path = os.environ['PATH']
        os.environ['PATH'] = f'{bin_dir}:{old_path}'
        try:
            return rv.verify_unsigned_dist(dist, TAG, VERSION, VERSION_CODE, APP_ID, aapt2, bundletool_jar)
        finally:
            os.environ['PATH'] = old_path

    def test_clean_end_to_end_pass(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            dist, p_sha, g_sha, f_sha = make_valid_unsigned_dist(root)
            aapt2, bt, bin_dir = write_fake_tools(root)
            out = self._run_inspect(dist, aapt2, bt, bin_dir)
            self.assertEqual(out, {'play_aab_sha256': p_sha, 'github_apk_sha256': g_sha, 'fdroid_apk_sha256': f_sha})

            staged = root / 'verified-unsigned'
            rv.verify_and_stage_inspected_digests(dist, staged, TAG, p_sha, g_sha, f_sha)

            signed_dir = root / 'release-dist'
            signed_dir.mkdir()
            # Simulate jarsigner -sigfile RELEASE adding exact RELEASE signature trio to AAB
            signed_aab = signed_dir / f'krotri-calendar-{TAG}-play.aab'
            with ZipFile(staged / f'krotri-calendar-{TAG}-play-unsigned.aab') as src, ZipFile(signed_aab, 'w') as dst:
                for info in src.infolist():
                    dst.writestr(info.filename, src.read(info.filename))
                dst.writestr('META-INF/MANIFEST.MF', b'Manifest-Version: 1.0\n')
                dst.writestr('META-INF/RELEASE.SF', b'Signature-Version: 1.0\n')
                dst.writestr('META-INF/RELEASE.RSA', b'PKCS7-SIG')

            # Simulate zipalign + apksigner v2/v3 (zero added ZIP entries) for both APKs
            for ch in ('github', 'fdroid'):
                (signed_dir / f'krotri-calendar-{TAG}-{ch}.apk').write_bytes(
                    (staged / f'krotri-calendar-{TAG}-{ch}-unsigned.apk').read_bytes()
                )

            rv.verify_all_signed_release_artifacts(staged, signed_dir, TAG)

    def test_stage_rejects_missing_empty_and_malformed_digests(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            dist, p_sha, g_sha, f_sha = make_valid_unsigned_dist(root)
            for label, bad_p, expected_msg in [
                ('empty', '', 'Missing or empty inspected SHA-256 digest'),
                ('short', 'abc123', 'Malformed inspected SHA-256 digest'),
                ('uppercase', p_sha.upper(), 'Malformed inspected SHA-256 digest'),
                ('non-hex', 'z' * 64, 'Malformed inspected SHA-256 digest'),
            ]:
                with self.subTest(label=label):
                    staged = root / f'staged-{label}'
                    with self.assertRaises(SystemExit) as cm:
                        rv.verify_and_stage_inspected_digests(dist, staged, TAG, bad_p, g_sha, f_sha)
                    self.assertIn(expected_msg, str(cm.exception))
                    self.assertFalse(staged.exists())

    def test_stage_rejects_missing_file_extra_file_symlink_and_swapped_files(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            dist, p_sha, g_sha, f_sha = make_valid_unsigned_dist(root)
            (dist / 'extra.apk').write_bytes(b'extra')
            with self.assertRaises(SystemExit) as cm:
                rv.verify_and_stage_inspected_digests(dist, root / 's1', TAG, p_sha, g_sha, f_sha)
            self.assertIn('Unexpected files', str(cm.exception))
            (dist / 'extra.apk').unlink()

            gh = dist / f'krotri-calendar-{TAG}-github-unsigned.apk'
            fd = dist / f'krotri-calendar-{TAG}-fdroid-unsigned.apk'
            gh_b, fd_b = gh.read_bytes(), fd.read_bytes()
            gh.write_bytes(fd_b)
            fd.write_bytes(gh_b)
            with self.assertRaises(SystemExit) as cm:
                rv.verify_and_stage_inspected_digests(dist, root / 's2', TAG, p_sha, g_sha, f_sha)
            self.assertIn('!= inspected digest', str(cm.exception))
            gh.write_bytes(gh_b)
            fd.write_bytes(fd_b)

            outside = root / 'outside.apk'
            outside.write_bytes(fd_b)
            fd.unlink()
            fd.symlink_to(outside)
            with self.assertRaises(SystemExit) as cm:
                rv.verify_and_stage_inspected_digests(dist, root / 's3', TAG, p_sha, g_sha, f_sha)
            self.assertIn('Expected regular non-symlink file', str(cm.exception))

    def test_inspect_rejects_wrong_brand_channel_debuggable_and_duplicate_zip(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            dist, _, _, _ = make_valid_unsigned_dist(root)

            aapt2, bt, bin_dir = write_fake_tools(
                root,
                apk_specs={
                    'github': dict(pkg=APP_ID, vc=VERSION_CODE, vn=VERSION, debug='false', brand='ky', channel='github'),
                    'fdroid': dict(pkg=APP_ID, vc=VERSION_CODE, vn=VERSION, debug='false', brand='krotri', channel='fdroid'),
                },
            )
            with self.assertRaises(SystemExit) as cm:
                self._run_inspect(dist, aapt2, bt, bin_dir)
            self.assertIn('wrong brand metadata', str(cm.exception))

            aapt2, bt, bin_dir = write_fake_tools(
                root,
                apk_specs={
                    'github': dict(pkg=APP_ID, vc=VERSION_CODE, vn=VERSION, debug='false', brand='krotri', channel='github'),
                    'fdroid': dict(pkg=APP_ID, vc=VERSION_CODE, vn=VERSION, debug='false', brand='krotri', channel='github'),
                },
            )
            with self.assertRaises(SystemExit) as cm:
                self._run_inspect(dist, aapt2, bt, bin_dir)
            self.assertIn('wrong channel metadata', str(cm.exception))

            for dbg in ('true', '(type 0x12)0xffffffff'):
                aapt2, bt, bin_dir = write_fake_tools(
                    root,
                    apk_specs={
                        'github': dict(pkg=APP_ID, vc=VERSION_CODE, vn=VERSION, debug=dbg, brand='krotri', channel='github'),
                        'fdroid': dict(pkg=APP_ID, vc=VERSION_CODE, vn=VERSION, debug='false', brand='krotri', channel='fdroid'),
                    },
                )
                with self.assertRaises(SystemExit) as cm:
                    self._run_inspect(dist, aapt2, bt, bin_dir)
                self.assertIn('android:debuggable enabled', str(cm.exception))

            # Duplicate ZIP entry in unsigned APK
            gh = dist / f'krotri-calendar-{TAG}-github-unsigned.apk'
            write_zip_entries(
                gh,
                [
                    ('AndroidManifest.xml', b'a'),
                    ('AndroidManifest.xml', b'b'),
                    ('lib/arm64-v8a/libandroidx.graphics.path.so', b'\x7fELF'),
                    ('lib/arm64-v8a/libgojni.so', b'\x7fELF'),
                ],
            )
            lines = []
            for name in (
                f'krotri-calendar-{TAG}-play-unsigned.aab',
                f'krotri-calendar-{TAG}-github-unsigned.apk',
                f'krotri-calendar-{TAG}-fdroid-unsigned.apk',
            ):
                lines.append(f'{hashlib.sha256((dist / name).read_bytes()).hexdigest()}  {name}\n')
            (dist / 'UNSIGNED_SHA256SUMS.txt').write_text(''.join(lines))
            aapt2, bt, bin_dir = write_fake_tools(root)
            with self.assertRaises(SystemExit) as cm:
                self._run_inspect(dist, aapt2, bt, bin_dir)
            self.assertIn('duplicate ZIP entries', str(cm.exception))

    def test_signed_equivalence_rejects_tampering_wrong_sigfile_and_v1_on_apk(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            unsigned_apk = root / 'unsigned.apk'
            write_zip_entries(
                unsigned_apk,
                [
                    ('AndroidManifest.xml', b'manifest'),
                    ('classes.dex', b'good-dex'),
                    ('lib/arm64-v8a/libgojni.so', b'\x7fELF'),
                ],
            )

            # Changed decompressed entry content
            tampered = root / 'tampered.apk'
            write_zip_entries(
                tampered,
                [
                    ('AndroidManifest.xml', b'manifest'),
                    ('classes.dex', b'EVIL-dex'),
                    ('lib/arm64-v8a/libgojni.so', b'\x7fELF'),
                ],
            )
            with self.assertRaises(SystemExit) as cm:
                rv.verify_signed_zip_equivalence(unsigned_apk, tampered, allow_jarsigner_release_sig=False)
            self.assertIn('modified decompressed content of entries', str(cm.exception))

            # Unexpected v1 META-INF/*.SF added to v2/v3 APK
            v1_apk = root / 'v1.apk'
            write_zip_entries(
                v1_apk,
                [
                    ('AndroidManifest.xml', b'manifest'),
                    ('classes.dex', b'good-dex'),
                    ('lib/arm64-v8a/libgojni.so', b'\x7fELF'),
                    ('META-INF/MANIFEST.MF', b'm'),
                    ('META-INF/CERT.SF', b's'),
                    ('META-INF/CERT.RSA', b'r'),
                ],
            )
            with self.assertRaises(SystemExit) as cm:
                rv.verify_signed_zip_equivalence(unsigned_apk, v1_apk, allow_jarsigner_release_sig=False)
            self.assertIn('unexpected added ZIP entries', str(cm.exception))

            # Arbitrary META-INF/OTHER.SF rejected on AAB (only RELEASE.SF allowed)
            wrong_sf_aab = root / 'wrong_sf.aab'
            write_zip_entries(
                wrong_sf_aab,
                [
                    ('AndroidManifest.xml', b'manifest'),
                    ('classes.dex', b'good-dex'),
                    ('lib/arm64-v8a/libgojni.so', b'\x7fELF'),
                    ('META-INF/MANIFEST.MF', b'm'),
                    ('META-INF/OTHER.SF', b's'),
                    ('META-INF/OTHER.RSA', b'r'),
                ],
            )
            with self.assertRaises(SystemExit) as cm:
                rv.verify_signed_zip_equivalence(unsigned_apk, wrong_sf_aab, allow_jarsigner_release_sig=True)
            self.assertIn('unexpected added ZIP entries', str(cm.exception))

            # Duplicate ZIP entry in signed output
            dup_apk = root / 'dup.apk'
            write_zip_entries(
                dup_apk,
                [
                    ('AndroidManifest.xml', b'manifest'),
                    ('classes.dex', b'good-dex'),
                    ('classes.dex', b'good-dex'),
                    ('lib/arm64-v8a/libgojni.so', b'\x7fELF'),
                ],
            )
            with self.assertRaises(SystemExit) as cm:
                rv.verify_signed_zip_equivalence(unsigned_apk, dup_apk, allow_jarsigner_release_sig=False)
            self.assertIn('duplicate ZIP entries', str(cm.exception))


if __name__ == '__main__':
    unittest.main()
