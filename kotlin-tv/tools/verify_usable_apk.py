#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""可用性门禁：校验 GitHub 构建出的 APK「真的能装能用」。

和「逐字节复刻参照包」不同，这里只看用户真正在意的硬指标：
  1. ZIP 结构完好（每个条目 CRC 都正确）
  2. Android 必需的条目齐全：AndroidManifest.xml / resources.arsc
  3. 每个 dex 都是合法的 DEX 文件，且真的含有本 App 的类（不是空壳）
  4. 4 个 ABI 的原生库都在（armeabi-v7a / arm64-v8a / x86 / x86_64）
  5. 清单信息正确：包名、versionCode、versionName、minSdk、应用名

用法：
  python3 verify_usable_apk.py <apk> [--aapt <aapt/aapt2 可执行文件>]
任何一项不过即非零退出，便于在 CI 当门禁。
"""
import os
import re
import struct
import subprocess
import sys
import zipfile

EXPECT_PACKAGE = 'com.hongguotv.nativeapp.debug'
EXPECT_VERSION_CODE = '58'
EXPECT_VERSION_NAME = '0.16.37'
EXPECT_MIN_SDK = '21'
EXPECT_LABEL = '红果TV'
EXPECT_ABIS = ('armeabi-v7a', 'arm64-v8a', 'x86', 'x86_64')
EXPECT_NATIVE_LIB = 'libffmpegJNI.so'
MIN_ENTRIES = 300
MIN_BYTES = 8 * 1024 * 1024

fails = []


def check(name, ok, detail=''):
    print('%-30s %-44s %s' % (name, detail, 'OK' if ok else 'FAIL'))
    if not ok:
        fails.append(name)
    return ok


def usable(tool):
    """工具能真的跑起来才算可用（跨架构的二进制在这里会被挡掉）。"""
    try:
        subprocess.run([tool, 'version'], capture_output=True, timeout=60)
        return True
    except (OSError, subprocess.SubprocessError):
        return False


def find_aapt(explicit=None):
    candidates = []
    if explicit:
        candidates.append(explicit)
    env = os.environ.get('HGT_AAPT')
    if env:
        candidates.append(env)
    sdk = os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT')
    if sdk:
        for ver in ('36.0.0', '35.0.0'):
            for tool in ('aapt', 'aapt2'):
                candidates.append(os.path.join(sdk, 'build-tools', ver, tool))
    for path in candidates:
        if os.path.isfile(path) and usable(path):
            return path
    return None


# ---- 纯 Python 读 AndroidManifest（aapt 不可用时的兜底） ----
def _axml_strings(d, off):
    """解析二进制 XML 的字符串池。"""
    count, style_count, flags, str_start, _ = struct.unpack_from('<IIIII', d,
                                                                 off + 8)
    utf8 = bool(flags & 0x100)
    offsets = struct.unpack_from('<%dI' % count, d, off + 28)
    base = off + str_start
    out = []
    for o in offsets:
        p = base + o
        if utf8:
            p += 2 if d[p] & 0x80 else 1        # utf16 长度（1~2 字节）
            n = d[p]
            if n & 0x80:
                n = ((n & 0x7f) << 8) | d[p + 1]
                p += 2
            else:
                p += 1
            out.append(d[p:p + n].decode('utf8', 'replace'))
        else:
            n, = struct.unpack_from('<H', d, p)
            p += 2
            if n & 0x8000:
                n2, = struct.unpack_from('<H', d, p)
                n = ((n & 0x7fff) << 16) | n2
                p += 2
            out.append(d[p:p + n * 2].decode('utf-16-le', 'replace'))
    return out


def read_manifest(apk):
    """从 AndroidManifest.xml 读出 (package, versionCode, versionName, minSdk)。"""
    z = zipfile.ZipFile(apk)
    d = z.read('AndroidManifest.xml')
    strings, i = [], 8
    while i + 8 <= len(d):
        ctype, hsz, csz = struct.unpack_from('<HHI', d, i)
        if ctype == 0x0001:
            strings = _axml_strings(d, i)
        elif ctype == 0x0102:                       # START_ELEMENT
            ns, name_idx = struct.unpack_from('<II', d, i + 16)
            attr_start, attr_size, attr_count = struct.unpack_from('<HHH', d,
                                                                   i + 24)
            if attr_count and strings:
                tag = strings[name_idx] if name_idx < len(strings) else ''
                attrs = {}
                p = i + 16 + attr_start
                for _ in range(attr_count):
                    # ResXMLTree_attribute: ns(4) name(4) rawValue(4)
                    #   typedValue = size(2) res0(1) dataType(1) data(4) = 20B
                    ans, aname, araw, _vsz, _r0, dtype, data = (
                        struct.unpack_from('<IIIHBBI', d, p))
                    nm = strings[aname] if aname < len(strings) else ''
                    if dtype == 0x03 and data < len(strings):
                        attrs[nm] = strings[data]
                    elif dtype in (0x10, 0x11):
                        attrs[nm] = str(data)
                    elif dtype == 0x12:
                        attrs[nm] = 'true' if data else 'false'
                    p += attr_size or 20
                if tag == 'manifest':
                    pkg = attrs.get('package', '')
                    ver_code = attrs.get('versionCode', '')
                    ver_name = attrs.get('versionName', '')
                elif tag == 'uses-sdk':
                    min_sdk = attrs.get('minSdkVersion', '')
        i += csz
    return pkg, ver_code, ver_name, min_sdk


def parse_args(argv):
    apk, aapt = None, None
    i = 0
    while i < len(argv):
        if argv[i] == '--aapt' and i + 1 < len(argv):
            aapt = argv[i + 1]
            i += 2
        elif apk is None:
            apk = argv[i]
            i += 1
        else:
            i += 1
    return apk, aapt


def main():
    apk, aapt_arg = parse_args(sys.argv[1:])
    if not apk:
        sys.stderr.write('usage: verify_usable_apk.py <apk> [--aapt <path>]\n')
        return 2
    if not os.path.isfile(apk):
        print('APK 不存在: %s' % apk)
        return 2

    size = os.path.getsize(apk)
    print('APK: %s  (%d 字节)' % (apk, size))
    check('文件大小', size >= MIN_BYTES, '%d >= %d' % (size, MIN_BYTES))

    try:
        z = zipfile.ZipFile(apk)
    except Exception as exc:                       # 不是合法 ZIP，直接判失败
        check('ZIP 可打开', False, str(exc))
        print('---')
        print('可用性检查失败项: ZIP 可打开')
        return 1
    names = z.namelist()
    check('ZIP 条目数', len(names) >= MIN_ENTRIES, str(len(names)))
    try:
        broken = z.testzip()                       # 逐条目校验 CRC
    except Exception as exc:
        broken = str(exc)
    check('ZIP 结构完好', broken is None,
          '所有条目 CRC 正确' if broken is None else '损坏条目: %s' % broken)

    for must in ('AndroidManifest.xml', 'resources.arsc'):
        check('必需条目 %s' % must, must in names)

    dexes = sorted(n for n in names if re.fullmatch(r'classes\d*\.dex', n))
    check('dex 条目数', len(dexes) >= 2, ','.join(dexes))

    bad_dex, has_app_classes, has_media3 = [], False, False
    for n in dexes:
        try:
            blob = z.read(n)
        except Exception as exc:                   # 条目损坏读不出来
            bad_dex.append('%s(%s)' % (n, exc))
            continue
        if blob[:4] != b'dex\n':
            bad_dex.append(n)
        if b'Lcom/hongguotv/nativeapp/' in blob:
            has_app_classes = True
        if b'Landroidx/media3/decoder/ffmpeg/' in blob:
            has_media3 = True
    check('所有 dex 文件头合法', not bad_dex,
          ('异常: %s' % bad_dex) if bad_dex else '')
    check('含本 App 的类（非空壳）', has_app_classes, 'Lcom/hongguotv/nativeapp/')
    # Android 5 legacy 版靠自带的 libffmpegJNI.so 播 AAC，Java 侧扩展类必须一起打进包
    check('含 FFmpeg 音频解码扩展', has_media3,
          'Landroidx/media3/decoder/ffmpeg/')

    for abi in EXPECT_ABIS:
        check('原生库 %s' % abi,
              'lib/%s/%s' % (abi, EXPECT_NATIVE_LIB) in names)

    # 清单校验：优先用 aapt/aapt2；不可用时用纯 Python 解析 AndroidManifest
    aapt = find_aapt(aapt_arg)
    pkg = vc = vn = msdk = label = ''
    source = 'aapt'
    if aapt:
        try:
            out = subprocess.run([aapt, 'dump', 'badging', apk],
                                 capture_output=True, text=True,
                                 timeout=180).stdout
        except (OSError, subprocess.SubprocessError):
            out = ''
        if out.strip():
            def grab(pattern):
                m = re.search(pattern, out)
                return m.group(1) if m else ''

            pkg = grab(r"package: name='([^']+)'")
            vc = grab(r"versionCode='([^']*)'")
            vn = grab(r"versionName='([^']*)'")
            # aapt 输出 sdkVersion:'21'，aapt2 输出 minSdkVersion:'21'
            msdk = grab(r"(?:minSdkVersion|sdkVersion):'([^']*)'")
            label = grab(r"application-label:'([^']*)'")
        else:
            aapt = None

    if not aapt:
        source = '内置解析器'
        try:
            pkg, vc, vn, msdk = read_manifest(apk)
        except Exception as exc:
            check('读取 AndroidManifest', False, str(exc))
    print('清单解析方式: %s' % source)
    check('包名', pkg == EXPECT_PACKAGE, pkg)
    check('versionCode', vc == EXPECT_VERSION_CODE, vc)
    check('versionName 前缀', vn.startswith(EXPECT_VERSION_NAME), vn)
    check('minSdk（Android 5 兼容）', msdk == EXPECT_MIN_SDK, msdk)
    if label:
        check('应用名', label == EXPECT_LABEL, label)
    else:
        print('%-30s %-44s %s' % ('应用名', '内置解析器无法读取资源，已跳过', 'SKIP'))

    print('---')
    if fails:
        print('可用性检查失败项: %s' % ', '.join(fails))
        return 1
    print('*** 可用性检查全部通过：这个 APK 可以安装运行 ***')
    return 0


if __name__ == '__main__':
    sys.exit(main())