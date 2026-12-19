"""离线契约：确定性复刻脚本与随仓库固定的输入材料，不需要 SDK/网络/外部密钥。

参照标准的身份指纹（唯一验收标准）：
  红果TV安卓5七乐版.apk  13,948,496 字节
  md5 2ea0f789488dff05cd4329f485f9f546
"""
import base64
import hashlib
import subprocess
import sys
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

    def test_workflow_builds_and_verifies_a_usable_apk(self):
        """CI 的验收标准是「真能装能用」，不是与历史参照包逐字节相同。

        换一台机器重新编译，字节允许有极小差异（D8 生成的元数据），
        因此 workflow 里不得再把参考 md5 当作必须相等的门禁，
        而必须跑可用性校验脚本 verify_usable_apk.py。
        """
        wf = ROOT / '.github' / 'workflows' / 'kotlin-exact.yml'
        self.assertTrue(wf.is_file(), 'kotlin-exact workflow missing')
        text = wf.read_text(encoding='utf-8')
        for needle in ('verify_usable_apk.py', '-PlegacyAudio=true',
                       "HONGGUOTV_VERSION_CODE: '58'",
                       "HONGGUOTV_VERSION_NAME: '0.16.37'", 'apksigner'):
            self.assertIn(needle, text)
        # 旧的逐字节门禁必须已经移除：不允许出现「md5 不等就失败」的写法
        self.assertNotIn('grep -qx \'%s' % REFERENCE_MD5, text)
        self.assertNotIn('rebuild_exact_apk.py outputs', text)

    def test_script_accepts_input_and_output_positional_args(self):
        """CI 用 `script <构建产物> <输出>` 两个位置参数调用。

        历史事故：脚本曾只把 argv[1] 当输出，导致 CI 里把构建产物当成输出覆盖，
        真正的 outputs/xxx.apk 从未生成（md5 其实已经正确，却因文件不存在失败）。
        """
        text = SCRIPT.read_text(encoding='utf-8')
        self.assertIn('len(_args) >= 2', text)
        self.assertIn('BLD = _args[0]', text)
        self.assertIn('OUT = _args[1]', text)
        # 绝不覆盖输入：输出路径等于输入路径时必须报错退出
        self.assertIn('拒绝覆盖构建产物', text)
        proc = subprocess.run(
            [sys.executable, str(SCRIPT), '/nonexistent/in.apk', '/nonexistent/in.apk'],
            capture_output=True, text=True)
        self.assertEqual(2, proc.returncode)
        self.assertIn('拒绝覆盖构建产物', proc.stderr)

    def test_usable_apk_verifier_is_wired_and_checks_real_requirements(self):
        """verify_usable_apk.py 是 CI 的验收门禁：只看「能不能装、能不能用」。"""
        verifier = ROOT / 'kotlin-tv' / 'tools' / 'verify_usable_apk.py'
        self.assertTrue(verifier.is_file(), 'verify_usable_apk.py missing')
        text = verifier.read_text(encoding='utf-8')
        compile(text, str(verifier), 'exec')
        # 硬指标必须是真实可验证的运行要求
        for needle in ('testzip', 'AndroidManifest.xml', 'resources.arsc',
                       'libffmpegJNI.so', 'armeabi-v7a', 'arm64-v8a',
                       'com.hongguotv.nativeapp.debug', 'sdkVersion',
                       '红果TV', 'Lcom/hongguotv/nativeapp/'):
            self.assertIn(needle, text)
        # 不该再把「与参照包 md5 相同」写进可用性门禁
        self.assertNotIn(REFERENCE_MD5, text)
        wf = (ROOT / '.github' / 'workflows' / 'kotlin-exact.yml').read_text()
        self.assertIn('verify_usable_apk.py', wf)
        self.assertIn('Verified using v2 scheme (APK Signature Scheme v2): true', wf)
        self.assertIn('a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc', wf)
        # 旧的历史参照 md5 只允许出现在「参考信息」里，不能当门禁
        self.assertNotIn('grep -qx \'%s' % REFERENCE_MD5, wf)

    def test_script_defaults_reference_the_repo_relative_inputs(self):
        text = SCRIPT.read_text(encoding='utf-8')
        self.assertIn("classes2.dex", text)
        self.assertIn("testkey.x509.b64", text)
        self.assertIn("testkey.pk8.b64", text)
        self.assertIn(REFERENCE_MD5, text)


if __name__ == '__main__':
    unittest.main()
