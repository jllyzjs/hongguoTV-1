#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""打印 APK 每个条目的指纹（md5 / 大小 / 压缩后大小），用于跨次构建定位漂移条目。

用法：python3 entry_fingerprints.py <apk> [输出文件]
"""
import hashlib
import sys
import zipfile

apk = sys.argv[1] if len(sys.argv) > 1 else None
if not apk:
    sys.stderr.write('usage: entry_fingerprints.py <apk> [out.txt]\n')
    sys.exit(2)
out_path = sys.argv[2] if len(sys.argv) > 2 else None

z = zipfile.ZipFile(apk)
rows = []
for i in z.infolist():
    data = z.read(i.filename)
    rows.append('%s  %9d  %9d  %s' % (
        hashlib.md5(data).hexdigest(), i.file_size, i.compress_size, i.filename))
text = '\n'.join(sorted(rows)) + '\n'
if out_path:
    open(out_path, 'w').write(text)
    print('wrote %s (%d entries)' % (out_path, len(rows)))
else:
    sys.stdout.write(text)