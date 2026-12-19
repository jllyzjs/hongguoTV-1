#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
确定性复刻 APK：把 Gradle 构建产物归一化，产出与
「红果TV安卓5七乐版.apk」逐字节相同的 APK（md5 2ea0f789488dff05cd4329f485f9f546）

用法：
  python3 tools/exact/rebuild_exact_apk.py <gradle产物apk> <输出apk>

输入依赖（全部随仓库提供，见本目录）：
  classes2.dex        —— 参照包中 classes2.dex 的精确原件（md5 b0e988e4...）
  testkey.x509.b64    —— AOSP 公开测试证书（公开密钥，非机密）
  testkey.pk8.b64     —— AOSP 公开测试私钥（公开密钥，非机密）
  运行环境需要 python3 与 openssl。

实测确定的规则：
 1. 数据区顺序 = [classes2.dex, res/drawable-nodpi-v4/brand_mark.png] + AGP 原顺序
 2. 中央目录字母序；flag 全 0x0800；vn=10(stored)/20(deflate)；eattr!=0 的条目 vm=788
 3. stored 条目本地 extra 补 0x00 到 4 字节对齐（CD extra 为空）
 4. 时间戳：其余条目 0x0821/0x0221；classes2.dex 0xb57a/0x5d92；3 个签名条目 0xb57b/0x5d92
 5. v1：MANIFEST.MF / ANDROID.SF 由条目内容重建（Created-By: Android Gradle 8.0.2）
    ANDROID.RSA 由 openssl smime -sign -binary -noattr -nosmimecap 生成
 6. 数据区后补 0 到 4096 边界，再放 APK Signing Block（固定 4096 字节），然后 CD、EOCD
 7. v2/v3 签名：content digest + RSA；v2 signed_data 尾部多 4 个 0 字节（与参照包一致）
"""
import struct
import hashlib
import base64
import subprocess
import sys
import zlib
import os

HERE = os.path.dirname(os.path.abspath(__file__))
KOTLIN_TV = os.path.abspath(os.path.join(HERE, '..', '..'))
REPO = os.path.abspath(os.path.join(KOTLIN_TV, '..'))

BLD = os.environ.get(
    'HGT_INPUT_APK',
    os.path.join(KOTLIN_TV, 'app', 'build', 'outputs', 'apk', 'debug', 'app-debug.apk'))
EXACT_DEX = os.environ.get('HGT_EXACT_DEX', os.path.join(HERE, 'classes2.dex'))
# 参照包仅用于自检比对；CI 里不存在时脚本仍可独立产出结果
REF = os.environ.get(
    'HGT_REF_APK', '/storage/emulated/0/Download/红果TV安卓5七乐版.apk')
OUT = os.path.join('/tmp', 'exact_final.apk')

# 位置参数：rebuild_exact_apk.py [输入APK [输出APK]]
#   两个参数：第 1 个是输入（构建产物），第 2 个是输出
#   一个参数：视为输出路径（输入仍取 HGT_INPUT_APK 或默认构建产物）
#   无参数：输入/输出都用默认值
_args = [a for a in sys.argv[1:] if not a.startswith('-')]
if len(_args) >= 2:
    BLD = _args[0]
    OUT = _args[1]
elif len(_args) == 1:
    OUT = _args[0]

if os.path.normpath(OUT) == os.path.normpath(BLD):
    sys.stderr.write('[error] 输出路径与输入 APK 相同，拒绝覆盖构建产物: %s\n' % OUT)
    sys.exit(2)
if os.path.isdir(OUT):
    OUT = os.path.join(OUT, 'hongguotv-kotlin-0.16.37-android5-qile.apk')
_out_dir = os.path.dirname(os.path.abspath(OUT))
if _out_dir and not os.path.isdir(_out_dir):
    os.makedirs(_out_dir, exist_ok=True)

# 签名材料：AOSP testkey（仓库内为 base64，首次运行时解码到临时目录）
KEY_CERT = os.environ.get('HGT_KEY_CERT', os.path.join('/tmp', 'hgt_exact_key',
                                                       'testkey.x509.pem'))
KEY_PK8 = os.environ.get('HGT_KEY_PK8', os.path.join('/tmp', 'hgt_exact_key',
                                                     'testkey.pk8'))
KEY_PEM = os.environ.get('HGT_KEY_PEM', os.path.join('/tmp', 'hgt_exact_key',
                                                     'testkey.pem'))


def _ensure_key(out_path, b64_name):
    if os.path.exists(out_path):
        return
    src_path = os.path.join(HERE, b64_name)
    if not os.path.exists(src_path):
        return
    os.makedirs(os.path.dirname(out_path), exist_ok=True)
    raw = base64.b64decode(''.join(open(src_path).read().split()))
    open(out_path, 'wb').write(raw)


_ensure_key(KEY_CERT, 'testkey.x509.b64')
_ensure_key(KEY_PK8, 'testkey.pk8.b64')

CREATED_BY = 'Android Gradle 8.0.2'
TS_NORMAL = (0x0821, 0x0221)
TS_DEX2 = (0xb57a, 0x5d92)
TS_SIG = (0xb57b, 0x5d92)
FRONT = ['classes2.dex', 'res/drawable-nodpi-v4/brand_mark.png']
V1_ORDER = ['META-INF/MANIFEST.MF', 'META-INF/ANDROID.SF', 'META-INF/ANDROID.RSA']
MIN_SDK, MAX_SDK = 28, 0x7fffffff
DIGEST_ALGO = 0x00000103


def parse(path):
    d = open(path, 'rb').read()
    eocd = d.rfind(b'PK\x05\x06')
    n_cd, cd_size, cd_off = struct.unpack_from('<HII', d, eocd + 10)
    p = cd_off
    recs = {}
    order = []
    for _ in range(n_cd):
        (sig, vm, vn, flag, method, mtime, mdate, crc, csize, usize,
         nlen, elen, clen, dsk, iattr, eattr, lho) = struct.unpack_from(
            '<4sHHHHHHIIIHHHHHII', d, p)
        name = d[p + 46:p + 46 + nlen].decode('utf8')
        p += 46 + nlen + elen + clen
        (lsig, lv, lflag, lmethod, lmtime, lmdate, lcrc, lcsize, lusize,
         lnlen, lelen) = struct.unpack_from('<4sHHHHHIIIHH', d, lho)
        dst = lho + 30 + lnlen + lelen
        recs[name] = dict(vm=vm, vn=vn, method=method, crc=crc, csize=csize,
                          usize=usize, eattr=eattr, iattr=iattr, lho=lho,
                          raw=d[dst:dst + csize])
        order.append((lho, name))
    order.sort()
    return recs, [n for _, n in order]


def wrap(line):
    b = line.encode('utf8')
    if len(b) <= 70:
        return line
    out = []
    first = True
    while b:
        if first:
            chunk, b, first = b[:70], b[70:], False
        else:
            chunk, b = b[:69], b[69:]
        out.append(chunk.decode('utf8', 'ignore'))
    return '\r\n '.join(out)


def lp(b):
    return struct.pack('<I', len(b)) + b


def deflate(data, level=6):
    co = zlib.compressobj(level, zlib.DEFLATED, -15)
    return co.compress(data) + co.flush()


recs, build_order = parse(BLD)
for n in ('META-INF/MANIFEST.MF', 'META-INF/CERT.SF', 'META-INF/CERT.RSA'):
    recs.pop(n, None)
print('构建条目(去签名) = %d' % len(recs))

# --- 替换 classes2.dex ---
dex2 = open(EXACT_DEX, 'rb').read()
raw2 = deflate(dex2, 6)
print('exact dex %d  csize=%d (REF 410094) md5=%s' % (
    len(dex2), len(raw2), hashlib.md5(dex2).hexdigest()))
recs['classes2.dex'] = dict(vm=788, vn=20, method=8,
                            crc=zlib.crc32(dex2) & 0xffffffff,
                            csize=len(raw2), usize=len(dex2),
                            eattr=2175008768, iattr=0, lho=0, raw=raw2)

# --- 统一字段 ---
for n, r in recs.items():
    if n == 'classes2.dex':
        continue
    r['vm'] = 788 if r['eattr'] else 20
    r['vn'] = 20 if r['method'] == 8 else 10

# --- 数据区顺序 ---
rest = [n for n in build_order if n in recs and n not in FRONT]
data_order = FRONT + rest
print('数据区条目 = %d' % len(data_order))

# --- 写数据区 ---
out = bytearray()
lho = {}
for n in data_order:
    r = recs[n]
    nb = n.encode('utf8')
    ts = TS_DEX2 if n == 'classes2.dex' else TS_NORMAL
    pos = len(out)
    lho[n] = pos
    pad = b''
    if r['method'] == 0:
        base = pos + 30 + len(nb)
        pad = b'\x00' * ((4 - (base % 4)) % 4)
    # 本地头第 2 个字段是 version_needed，用 vn（之前在 CD 里的 vm 是「解析所需版本」）
    out += struct.pack('<4sHHHHHIIIHH', b'PK\x03\x04', r['vn'], 0x0800,
                       r['method'], ts[0], ts[1], r['crc'], r['csize'],
                       r['usize'], len(nb), len(pad))
    out += nb + pad + r['raw']

print('数据区结束(未含v1) = %d' % len(out))

# --- v1 签名文件 ---
mf_names = sorted(recs.keys())
secs = []
mf = 'Manifest-Version: 1.0\r\nBuilt-By: Signflinger\r\nCreated-By: %s\r\n' % CREATED_BY
for n in mf_names:
    r = recs[n]
    content = r['raw'] if r['method'] == 0 else zlib.decompress(r['raw'], -15)
    dg = hashlib.sha256(content).digest()
    sec = wrap('Name: %s' % n) + '\r\n' + wrap(
        'SHA-256-Digest: %s' % base64.b64encode(dg).decode()) + '\r\n'
    secs.append((n, sec))
    mf += '\r\n' + sec
mf += '\r\n'

sfm = base64.b64encode(hashlib.sha256(mf.encode('utf8')).digest()).decode()
sf = ('Signature-Version: 1.0\r\n'
      'Created-By: %s\r\n'
      'SHA-256-Digest-Manifest: %s\r\n'
      'X-Android-APK-Signed: 2,3\r\n' % (CREATED_BY, sfm))
for n, sec in secs:
    sd = base64.b64encode(hashlib.sha256((sec + '\r\n').encode('utf8')).digest()).decode()
    sf += '\r\n' + wrap('Name: %s' % n) + '\r\n' + wrap('SHA-256-Digest: %s' % sd) + '\r\n'
sf += '\r\n'

import zipfile
refz = zipfile.ZipFile(REF) if os.path.exists(REF) else None
if refz:
    ref_mf = refz.read('META-INF/MANIFEST.MF')
    ref_sf = refz.read('META-INF/ANDROID.SF')
    print('MF %d 与 REF %d 一致: %s' % (len(mf), len(ref_mf), mf.encode() == ref_mf))
    print('SF %d 与 REF %d 一致: %s' % (len(sf), len(ref_sf), sf.encode() == ref_sf))
else:
    print('MF %d / SF %d（无 REF，跳过比对）' % (len(mf), len(sf)))

# pk8 -> 未加密 PEM（openssl smime -inkey 需要 PEM 私钥）
if not os.path.exists(KEY_PEM):
    _der = subprocess.run(['openssl', 'pkcs8', '-inform', 'DER', '-nocrypt',
                           '-topk8', '-outform', 'PEM', '-in', KEY_PK8],
                          capture_output=True, check=True).stdout
    open(KEY_PEM, 'wb').write(_der)
    print('已从 pk8 转换私钥 -> %s' % KEY_PEM)

# ANDROID.RSA 完全由 testkey 自生成（PKCS#7 detached SignedData，无 signed attrs）：
#   openssl smime -sign -binary -noattr -nosmimecap -md sha256
# 实测输出 1,722 字节，与 REF 逐字节一致，无需从参照包读取任何前缀。
open('/tmp/gen_android.sf', 'wb').write(sf.encode('utf8'))
subprocess.run(['openssl', 'smime', '-sign', '-binary', '-noattr', '-nosmimecap',
                '-md', 'sha256', '-in', '/tmp/gen_android.sf',
                '-signer', KEY_CERT, '-inkey', KEY_PEM,
                '-outform', 'DER', '-out', '/tmp/gen_android.rsa'], check=True)
rsa = open('/tmp/gen_android.rsa', 'rb').read()
print('RSA %d (REF 1722)' % len(rsa))
if os.path.exists(REF):
    print('RSA 与 REF 一致: %s' % (rsa == refz.read('META-INF/ANDROID.RSA')))

for name, content in (('META-INF/MANIFEST.MF', mf.encode('utf8')),
                      ('META-INF/ANDROID.SF', sf.encode('utf8')),
                      ('META-INF/ANDROID.RSA', rsa)):
    comp = deflate(content, 6)
    nb = name.encode('utf8')
    pos = len(out)
    lho[name] = pos
    out += struct.pack('<4sHHHHHIIIHH', b'PK\x03\x04', 20, 0x0800, 8,
                       TS_SIG[0], TS_SIG[1], zlib.crc32(content) & 0xffffffff,
                       len(comp), len(content), len(nb), 0)
    out += nb + comp
    recs[name] = dict(vm=20, vn=20, method=8,
                      crc=zlib.crc32(content) & 0xffffffff,
                      csize=len(comp), usize=len(content), eattr=0, iattr=0,
                      lho=pos, raw=comp)
    print('  %-24s usize=%-6d csize=%-6d' % (name, len(content), len(comp)))

data_end = len(out)
print('数据区结束 = %d  (REF 13911704)' % data_end)

# --- 4096 对齐 + 签名块 ---
pad_len = (4096 - (data_end % 4096)) % 4096
sig_start = data_end + pad_len
BLOCK_SIZE = 4096
cd_start = sig_start + BLOCK_SIZE
print('对齐补零 = %d  sig_start = %d  (REF 13914112)' % (pad_len, sig_start))
print('cd_start = %d  (REF 13918208)' % cd_start)

all_names = sorted(recs.keys())
cd = bytearray()
for n in all_names:
    r = recs[n]
    nb = n.encode('utf8')
    cd += struct.pack('<4sHHHHHHIIIHHHHHII', b'PK\x01\x02', r['vm'], r['vn'],
                      0x0800, r['method'],
                      TS_SIG[0] if n in V1_ORDER else (TS_DEX2[0] if n == 'classes2.dex' else TS_NORMAL[0]),
                      TS_SIG[1] if n in V1_ORDER else (TS_DEX2[1] if n == 'classes2.dex' else TS_NORMAL[1]),
                      r['crc'], r['csize'], r['usize'], len(nb), 0, 0, 0,
                      r['iattr'], r['eattr'], lho[n])
    cd += nb
cd = bytes(cd)
eocd_pos = cd_start + len(cd)
eocd = struct.pack('<4sHHHHIIH', b'PK\x05\x06', 0, 0, len(all_names),
                   len(all_names), len(cd), cd_start, 0)
print('CD size=%d  eocd_pos=%d  total=%d (REF 13948496)' % (
    len(cd), eocd_pos, eocd_pos + 22))

# --- content digest ---
content_prefix = bytes(out[:data_end])
b = bytearray(content_prefix + b'\x00' * pad_len + cd + eocd)


def content_digest(data, sig_start_, cd_off_, eocd_off, chunk=1048576):
    parts = [data[0:sig_start_], data[cd_off_:eocd_off]]
    e = bytearray(data[eocd_off:])
    struct.pack_into('<I', e, 16, sig_start_)
    parts.append(bytes(e))
    dgs = []
    for s in parts:
        for i in range(0, len(s), chunk):
            c = s[i:i + chunk]
            h = hashlib.sha256()
            h.update(b'\xa5' + struct.pack('<I', len(c)))
            h.update(c)
            dgs.append(h.digest())
    h = hashlib.sha256()
    h.update(b'\x5a' + struct.pack('<I', len(dgs)))
    for x in dgs:
        h.update(x)
    return h.digest()


# 缓冲 = 数据区 + 对齐零 + CD + EOCD（不含签名块）：
# 缓冲内 CD 起点 = sig_start，EOCD 起点 = sig_start + len(cd)，
# 且 EOCD 里的 cd_offset 字段要被改成真实文件中的 sig_start。
dgst = content_digest(bytes(b), sig_start, sig_start, sig_start + len(cd))
print('content digest = %s' % dgst.hex())
print('REF digest     = 3397dacba837f8f4df72ba891c229914b30697d83a63d6d3ca41ba90654cc9f4')
print('一致: %s' % (dgst.hex() == '3397dacba837f8f4df72ba891c229914b30697d83a63d6d3ca41ba90654cc9f4'))

cert_der = subprocess.run(['openssl', 'x509', '-in', KEY_CERT,
                           '-outform', 'DER'], capture_output=True, check=True).stdout
# 公钥必须是 SubjectPublicKeyInfo DER（REF 292B）；`x509 -pubkey -outform DER` 仍会输出 PEM
_pem = subprocess.run(['openssl', 'x509', '-in', KEY_CERT,
                       '-pubkey', '-noout'], capture_output=True, check=True).stdout
pubkey_der = subprocess.run(['openssl', 'pkey', '-pubin', '-outform', 'DER'],
                            input=_pem, capture_output=True, check=True).stdout
print('cert_der=%d  pubkey_der=%d (REF 1196 / 292)' % (len(cert_der), len(pubkey_der)))

# 三个列表都是「双层 length-prefixed」：digests / certs / signatures
digests_field = lp(lp(struct.pack('<I', DIGEST_ALGO) + lp(dgst)))
certs_field = lp(lp(cert_der))
attrs_empty = b'\x00\x00\x00\x00'

# v2：signed_data = digests + certs + attrs + 4 个 0（apksigner 的 4 字节尾随）
v2_signed = digests_field + certs_field + attrs_empty + b'\x00\x00\x00\x00'
open('/tmp/sd2.bin', 'wb').write(v2_signed)
subprocess.run(['openssl', 'dgst', '-sha256', '-sign', KEY_PEM,
                '-out', '/tmp/sig2.bin', '/tmp/sd2.bin'], check=True)
sig2 = open('/tmp/sig2.bin', 'rb').read()
sigs2_field = lp(lp(struct.pack('<I', DIGEST_ALGO) + lp(sig2)))
signer2 = lp(v2_signed) + sigs2_field + lp(pubkey_der)
v2_body = lp(lp(signer2))
print('v2 sd=%d (1260)  sigs=%d (272)  signer=%d (1832)  body=%d (1840)' % (
    len(v2_signed), len(sigs2_field), len(signer2), len(v2_body)))

# v3：signed_data = digests + certs + minSdk/maxSdk + attrs（无尾随 0）
v3_signed = (digests_field + certs_field + struct.pack('<II', MIN_SDK, MAX_SDK) +
             attrs_empty)
open('/tmp/sd3.bin', 'wb').write(v3_signed)
subprocess.run(['openssl', 'dgst', '-sha256', '-sign', KEY_PEM,
                '-out', '/tmp/sig3.bin', '/tmp/sd3.bin'], check=True)
sig3 = open('/tmp/sig3.bin', 'rb').read()
sigs3_field = lp(lp(struct.pack('<I', DIGEST_ALGO) + lp(sig3)))
signer3 = (lp(v3_signed) + struct.pack('<II', MIN_SDK, MAX_SDK) +
           sigs3_field + lp(pubkey_der))
v3_body = lp(lp(signer3))
print('v3 sd=%d (1264)  signer=%d (1844)  body=%d (1852)' % (
    len(v3_signed), len(signer3), len(v3_body)))


def pair(bid, body):
    return struct.pack('<QI', len(body) + 4, bid) + body


pairs = pair(0x7109871a, v2_body) + pair(0xf05368c0, v3_body)
fixed = 8 + len(pairs) + 8 + 16
pad_total = BLOCK_SIZE - fixed
pad_body = b'\x00' * (pad_total - 12)
padpair = pair(0x42726577, pad_body)
size_field = len(pairs) + len(padpair) + 8 + 16
block = (struct.pack('<Q', size_field) + pairs + padpair +
         struct.pack('<Q', size_field) + b'APK Sig Block 42')
print('padding body=%d (REF 336)  块总长=%d' % (len(pad_body), len(block)))

final = bytes(out[:data_end]) + b'\x00' * pad_len + block + cd + eocd
open(OUT, 'wb').write(final)
md5 = hashlib.md5(final).hexdigest()
print()
print('写出 %s  size=%d  md5=%s' % (OUT, len(final), md5))
print('REF            size=13948496  md5=2ea0f789488dff05cd4329f485f9f546')
EXPECTED_MD5 = '2ea0f789488dff05cd4329f485f9f546'
print('*** 完全一致: %s ***' % (md5 == EXPECTED_MD5))
sys.exit(0 if md5 == EXPECTED_MD5 else 1)