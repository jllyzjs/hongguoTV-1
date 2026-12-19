"""离线契约：确定性复刻脚本与随仓库固定的输入材料，不需要 SDK/网络/外部密钥。

参照标准的身份指纹（唯一验收标准）：
  红果TV安卓5七乐版.apk  13,948,496 字节
  md5 2ea0f789488dff05cd4329f485f9f546
"""
import base64
import hashlib
import unittest
import zlib
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
EXACT = ROOT / 'kotlin-tv' / 'tools' / 'exact'
SCRIPT = EXACT / 'rebuild_exact_apk.py'
REFERENCE_MD5 = '2ea0f789488dff05cd4329f485f9f546'
REFERENCE_SIZE = 13948496
# AOSP 公开测试证书（非机密），参照包就是用这把密钥签名的
TESTKEY_SHA256 = 'a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc'


class ExactApkContractTest(unittest.TestCase):
    def test_script_is_valid_python_and_pins_the_reference(self):
        text = SCRIPT.read_text(encoding='utf-8')
        compile(text, str(SCRIPT), 'exec')
        self.assertIn(REFERENCE_MD5, text)

    def test_pinned_dex_reproduces_reference_bytes(self):
        dex = EXACT / 'classes2.dex'
        self.assertTrue(dex.is_file(), 'pinned classes2.dex missing')
        body = dex.read_bytes()
        self.assertEqual(951476, len(body))
        self.assertEqual('b0e988e4107f8f1f1bb5227c95fbd9d1',
                         hashlib.md5(body).hexdigest())
        self.assertEqual('b2e698a0', '%08x' % (zlib.crc32(body) & 0xffffffff))
        # 参照包里 classes2.dex 的压缩流是 deflate level 6 的 410,094 字节
        co = zlib.compressobj(6, zlib.DEFLATED, -15)
        packed = co.compress(body) + co.flush()
        self.assertEqual(410094, len(packed))

    def test_signing_material_is_the_public_aosp_testkey(self):
        cert = EXACT / 'testkey.x509.b64'
        key = EXACT / 'testkey.pk8.b64'
        self.assertTrue(cert.is_file() and key.is_file())
        pem = base64.b64decode(''.join(cert.read_text().split()))
        self.assertIn(b'-----BEGIN CERTIFICATE-----', pem)
        lines = [ln for ln in pem.decode('ascii').splitlines()
                 if ln and not ln.startswith('-----')]
        der = base64.b64decode(''.join(lines))
        self.assertIn(b'android@android.com', der)
        self.assertEqual(TESTKEY_SHA256, hashlib.sha256(der).hexdigest())

    def test_workflow_builds_and_asserts_the_reference_md5(self):
        wf = ROOT / '.github' / 'workflows' / 'kotlin-exact.yml'
        self.assertTrue(wf.is_file(), 'kotlin-exact workflow missing')
        text = wf.read_text(encoding='utf-8')
        for needle in ('rebuild_exact_apk.py', REFERENCE_MD5, '-PlegacyAudio=true',
                       "HONGGUOTV_VERSION_CODE: '58'",
                       "HONGGUOTV_VERSION_NAME: '0.16.37'", 'apksigner'):
            self.assertIn(needle, text)

    def test_script_defaults_reference_the_repo_relative_inputs(self):
        text = SCRIPT.read_text(encoding='utf-8')
        self.assertIn("classes2.dex", text)
        self.assertIn("testkey.x509.b64", text)
        self.assertIn("testkey.pk8.b64", text)
        self.assertIn(REFERENCE_MD5, text)


if __name__ == '__main__':
    unittest.main()
