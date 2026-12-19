#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""校验产出 APK 的「参照包指纹」：条目数、CRC、签名块位置、md5。

用法：python3 verify_exact_apk.py <apk>

这只是 rebuild_exact_apk.py 之外的独立复检，不依赖任何外部文件；
任何一项不符即非零退出，便于在 CI 里当门禁。
"""
import hashlib
import struct
import sys
import zipfile

ARG = sys.argv[1] if len(sys.argv) > 1 else None
if not ARG:
    sys.stderr.write('usage: verify_exact_apk.py <apk>\n')
    sys.exit(2)

EXPECT_MD5 = '2ea0f789488dff05cd4329f485f9f546'
EXPECT_SIZE = 13948496
EXPECT_ENTRIES = 342
EXPECT_CD_OFFSET = 13918208
EXPECT_CD_SIZE = 30266
EXPECT_SIG_START = 13914112
EXPECT_SIG_BLOCK = 4096
EXPECT_DEX2_MD5 = 'b0e988e4107f8f1f1bb5227c95fbd9d1'
EXPECT_DEX2_CRC = 0xb2e698a0

data = open(ARG, 'rb').read()
fails = []


def check(name, got, want):
    ok = got == want
    print('%-34s %-24s %s' % (name, got, 'OK' if ok else 'FAIL want=%s' % want))
    if not ok:
        fails.append(name)


check('size', len(data), EXPECT_SIZE)
check('md5', hashlib.md5(data).hexdigest(), EXPECT_MD5)

# EOCD 定位
eocd = data.rfind(b'PK\x05\x06')
check('eocd_pos', eocd, EXPECT_SIZE - 22)
cd_size = struct.unpack_from('<I', data, eocd + 12)[0]
cd_offset = struct.unpack_from('<I', data, eocd + 16)[0]
check('cd_size', cd_size, EXPECT_CD_SIZE)
check('cd_offset', cd_offset, EXPECT_CD_OFFSET)
check('sig_start(=cd_offset-4096)', EXPECT_CD_OFFSET - EXPECT_SIG_BLOCK,
      EXPECT_SIG_START)

# 签名块尾部的魔数（APK Signing Block 的最后 16 字节）
block_end = EXPECT_SIG_START + EXPECT_SIG_BLOCK
magic = data[block_end - 16:block_end]
check('sig_block_magic', magic.decode('latin1'), 'APK Sig Block 42')
check('sig_block_size_field',
      struct.unpack_from('<Q', data, EXPECT_SIG_START)[0],
      EXPECT_SIG_BLOCK - 8)

z = zipfile.ZipFile(ARG)
names = z.namelist()
check('entries', len(names), EXPECT_ENTRIES)
check('testzip', z.testzip(), None)

info = z.getinfo('classes2.dex')
check('classes2.dex crc', '%08x' % info.CRC, '%08x' % EXPECT_DEX2_CRC)
check('classes2.dex compress', info.compress_size, 410094)
check('classes2.dex size', info.file_size, 951476)
check('classes2.dex md5', hashlib.md5(z.read('classes2.dex')).hexdigest(),
      EXPECT_DEX2_MD5)

for must in ('META-INF/MANIFEST.MF', 'META-INF/ANDROID.SF',
             'META-INF/ANDROID.RSA'):
    if must not in names:
        fails.append('missing ' + must)
        print('%-34s %-24s FAIL' % ('member', must))

print('---')
if fails:
    print('失败项: %s' % ', '.join(fails))
    sys.exit(1)
print('*** 指纹全部通过：与「红果TV安卓5七乐版.apk」一致 ***')
