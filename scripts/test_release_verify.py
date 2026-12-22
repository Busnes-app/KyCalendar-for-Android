#!/usr/bin/env python3
"""Hostile-fixture tests and release.yml parity checks for scripts/release_verify.py."""

import hashlib
import os
import re
import stat
import sys
import tempfile
import textwrap
import unittest
from pathlib import Path
from zipfile import ZipFile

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


def write_zip_entries(path: Path, entries):
    with ZipFile(path, 'w') as zf:
        for name, data in entries:
            zf.writestr(name, data)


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
            ('base/lib/arm64-v8a/libgojni.so', b'\x7fELF-play'),
        ],
    )
    write_zip_entries(
        dist / gh_name,
        [
            ('AndroidManifest.xml', b'apk-manifest-github'),
            ('classes.dex', b'apk-dex-github'),
            ('lib/arm64-v8a/libgojni.so', b'\x7fELF-github'),
        ],
    )
    write_zip_entries(
        dist / fd_name,
        [
            ('AndroidManifest.xml', b'apk-manifest-fdroid'),
            ('classes.dex', b'apk-dex-fdroid'),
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
    """Create stub `aapt2` and `java` executables that emit realistic manifest dumps."""
    if apk_specs is None:
        apk_specs = {
            'github': dict(pkg=APP_ID, vc=VERSION_CODE, vn=VERSION, debug='0x0', brand='krotri', channel='github'),
            'fdroid': dict(pkg=APP_ID, vc=VERSION_CODE, vn=VERSION, debug='0x0', brand='krotri', channel='fdroid'),
        }

    bin_dir = root / 'bin'
    bin_dir.mkdir(exist_ok=True)

    # Build fake aapt2 inspecting the filename to look up its spec.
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
    def test_release_yml_matches_scripts_release_verify_verbatim(self):
        script_text = SCRIPT_PATH.read_text()
        workflow_text = WORKFLOW_PATH.read_text()
        for marker in ('INSPECT_UNSIGNED', 'STAGE_DIGESTS', 'VERIFY_SIGNED_EQUIVALENCE'):
            self.assertEqual(
                extract_marker_block(script_text, marker),
                extract_marker_block(workflow_text, marker),
                f'release.yml {marker} block drifted from scripts/release_verify.py',
            )

    def test_release_yml_job_boundaries(self):
        wf = WORKFLOW_PATH.read_text()
        # Extract the sign-and-publish job section to confirm zero checkout/aapt2/bundletool execution.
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
            self.assertTrue((staged / f'krotri-calendar-{TAG}-play-unsigned.aab').is_file())

            # Simulate jarsigner adding META-INF v1 signature trio to AAB
            signed_aab = root / 'signed.aab'
            with ZipFile(staged / f'krotri-calendar-{TAG}-play-unsigned.aab') as src, ZipFile(signed_aab, 'w') as dst:
                for info in src.infolist():
                    dst.writestr(info.filename, src.read(info.filename))
                dst.writestr('META-INF/MANIFEST.MF', b'Manifest-Version: 1.0\n')
                dst.writestr('META-INF/RELEASE.SF', b'Signature-Version: 1.0\n')
                dst.writestr('META-INF/RELEASE.RSA', b'PKCS7-SIG')
            rv.verify_signed_zip_equivalence(
                staged / f'krotri-calendar-{TAG}-play-unsigned.aab',
                signed_aab,
                require_v1_signature=True,
            )

            # Simulate zipalign + apksigner (v2/v3 only, no added ZIP entries) for APK
            signed_apk = root / 'signed.apk'
            signed_apk.write_bytes((staged / f'krotri-calendar-{TAG}-github-unsigned.apk').read_bytes())
            rv.verify_signed_zip_equivalence(
                staged / f'krotri-calendar-{TAG}-github-unsigned.apk',
                signed_apk,
                require_v1_signature=False,
            )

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

    def test_stage_rejects_missing_file_extra_file_and_symlink(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            dist, p_sha, g_sha, f_sha = make_valid_unsigned_dist(root)
            (dist / 'extra.apk').write_bytes(b'extra')
            staged = root / 'staged-extra'
            with self.assertRaises(SystemExit) as cm:
                rv.verify_and_stage_inspected_digests(dist, staged, TAG, p_sha, g_sha, f_sha)
            self.assertIn('Unexpected files', str(cm.exception))
            self.assertFalse(staged.exists())
            (dist / 'extra.apk').unlink()

            # Replace fdroid APK with symlink to identical bytes
            outside = root / 'outside.apk'
            fd = dist / f'krotri-calendar-{TAG}-fdroid-unsigned.apk'
            outside.write_bytes(fd.read_bytes())
            fd.unlink()
            fd.symlink_to(outside)
            staged_sym = root / 'staged-symlink'
            with self.assertRaises(SystemExit) as cm:
                rv.verify_and_stage_inspected_digests(dist, staged_sym, TAG, p_sha, g_sha, f_sha)
            self.assertIn('Expected regular non-symlink file', str(cm.exception))
            self.assertFalse(staged_sym.exists())
            fd.unlink()

            # Missing file
            staged_miss = root / 'staged-missing'
            with self.assertRaises(SystemExit) as cm:
                rv.verify_and_stage_inspected_digests(dist, staged_miss, TAG, p_sha, g_sha, f_sha)
            self.assertIn('Unexpected files', str(cm.exception))
            self.assertFalse(staged_miss.exists())

    def test_stage_rejects_swapped_files_and_changed_bytes(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            dist, p_sha, g_sha, f_sha = make_valid_unsigned_dist(root)
            gh = dist / f'krotri-calendar-{TAG}-github-unsigned.apk'
            fd = dist / f'krotri-calendar-{TAG}-fdroid-unsigned.apk'
            gh_bytes, fd_bytes = gh.read_bytes(), fd.read_bytes()
            gh.write_bytes(fd_bytes)
            fd.write_bytes(gh_bytes)

            staged = root / 'staged-swap'
            with self.assertRaises(SystemExit) as cm:
                rv.verify_and_stage_inspected_digests(dist, staged, TAG, p_sha, g_sha, f_sha)
            self.assertIn('SHA-256', str(cm.exception))
            self.assertIn('!= inspected digest', str(cm.exception))
            self.assertFalse(staged.exists())

    def test_inspect_rejects_wrong_brand_and_wrong_channel(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            dist, _, _, _ = make_valid_unsigned_dist(root)

            # Wrong brand on github APK (ky placed at krotri path)
            aapt2, bt, bin_dir = write_fake_tools(
                root,
                apk_specs={
                    'github': dict(pkg=APP_ID, vc=VERSION_CODE, vn=VERSION, debug='0x0', brand='ky', channel='github'),
                    'fdroid': dict(pkg=APP_ID, vc=VERSION_CODE, vn=VERSION, debug='0x0', brand='krotri', channel='fdroid'),
                },
            )
            with self.assertRaises(SystemExit) as cm:
                self._run_inspect(dist, aapt2, bt, bin_dir)
            self.assertIn('wrong brand metadata', str(cm.exception))

            # Wrong channel on fdroid APK (github APK copied to fdroid path)
            aapt2, bt, bin_dir = write_fake_tools(
                root,
                apk_specs={
                    'github': dict(pkg=APP_ID, vc=VERSION_CODE, vn=VERSION, debug='0x0', brand='krotri', channel='github'),
                    'fdroid': dict(pkg=APP_ID, vc=VERSION_CODE, vn=VERSION, debug='0x0', brand='krotri', channel='github'),
                },
            )
            with self.assertRaises(SystemExit) as cm:
                self._run_inspect(dist, aapt2, bt, bin_dir)
            self.assertIn('wrong channel metadata', str(cm.exception))

            # Wrong brand on AAB
            aapt2, bt, bin_dir = write_fake_tools(root, aab_brand='ky')
            with self.assertRaises(SystemExit) as cm:
                self._run_inspect(dist, aapt2, bt, bin_dir)
            self.assertIn('wrong brand metadata', str(cm.exception))

            # Wrong channel on AAB
            aapt2, bt, bin_dir = write_fake_tools(root, aab_channel='github')
            with self.assertRaises(SystemExit) as cm:
                self._run_inspect(dist, aapt2, bt, bin_dir)
            self.assertIn('wrong channel metadata', str(cm.exception))

            # Duplicate brand meta-data
            aapt2, bt, bin_dir = write_fake_tools(root, aab_dup_brand=True)
            with self.assertRaises(SystemExit) as cm:
                self._run_inspect(dist, aapt2, bt, bin_dir)
            self.assertIn('duplicate <meta-data>', str(cm.exception))

            # Debuggable=true (aapt2 36 format `=true` and legacy `=(type 0x12)0xffffffff`)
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

            # Explicit debuggable=false passes cleanly
            aapt2, bt, bin_dir = write_fake_tools(
                root,
                apk_specs={
                    'github': dict(pkg=APP_ID, vc=VERSION_CODE, vn=VERSION, debug='false', brand='krotri', channel='github'),
                    'fdroid': dict(pkg=APP_ID, vc=VERSION_CODE, vn=VERSION, debug='(type 0x12)0x0', brand='krotri', channel='fdroid'),
                },
            )
            self._run_inspect(dist, aapt2, bt, bin_dir)

    def test_inspect_rejects_duplicate_zip_entry(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            dist, _, _, _ = make_valid_unsigned_dist(root)
            gh = dist / f'krotri-calendar-{TAG}-github-unsigned.apk'
            write_zip_entries(
                gh,
                [
                    ('AndroidManifest.xml', b'a'),
                    ('AndroidManifest.xml', b'b'),
                    ('lib/arm64-v8a/libgojni.so', b'\x7fELF'),
                ],
            )
            # Recompute sums so checksum step passes and duplicate-entry gate is what fires.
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

    def test_signed_equivalence_rejects_tampering_duplicates_and_extra_entries(self):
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

            # 1. Changed entry content after signing
            tampered_apk = root / 'tampered.apk'
            write_zip_entries(
                tampered_apk,
                [
                    ('AndroidManifest.xml', b'manifest'),
                    ('classes.dex', b'EVIL-dex'),
                    ('lib/arm64-v8a/libgojni.so', b'\x7fELF'),
                ],
            )
            with self.assertRaises(SystemExit) as cm:
                rv.verify_signed_zip_equivalence(unsigned_apk, tampered_apk, require_v1_signature=False)
            self.assertIn('modified inspected entries', str(cm.exception))
            self.assertIn('classes.dex', str(cm.exception))

            # 2. Unexpected added entry after signing
            added_apk = root / 'added.apk'
            write_zip_entries(
                added_apk,
                [
                    ('AndroidManifest.xml', b'manifest'),
                    ('classes.dex', b'good-dex'),
                    ('classes2.dex', b'injected'),
                    ('lib/arm64-v8a/libgojni.so', b'\x7fELF'),
                ],
            )
            with self.assertRaises(SystemExit) as cm:
                rv.verify_signed_zip_equivalence(unsigned_apk, added_apk, require_v1_signature=False)
            self.assertIn('unexpected added entries', str(cm.exception))

            # 3. Duplicate ZIP entry in signed archive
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
                rv.verify_signed_zip_equivalence(unsigned_apk, dup_apk, require_v1_signature=False)
            self.assertIn('duplicate ZIP entries', str(cm.exception))

            # 4. Dropped entry after signing
            dropped_apk = root / 'dropped.apk'
            write_zip_entries(
                dropped_apk,
                [
                    ('AndroidManifest.xml', b'manifest'),
                    ('lib/arm64-v8a/libgojni.so', b'\x7fELF'),
                ],
            )
            with self.assertRaises(SystemExit) as cm:
                rv.verify_signed_zip_equivalence(unsigned_apk, dropped_apk, require_v1_signature=False)
            self.assertIn('dropped inspected entries', str(cm.exception))

            # 5. AAB missing required v1 signature entries
            with self.assertRaises(SystemExit) as cm:
                rv.verify_signed_zip_equivalence(unsigned_apk, unsigned_apk, require_v1_signature=True)
            self.assertIn('missing META-INF/MANIFEST.MF', str(cm.exception))


if __name__ == '__main__':
    unittest.main()
