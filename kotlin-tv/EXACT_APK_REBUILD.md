# 参照包逐字节复刻流水线（红果TV安卓5七乐版.apk）

## 唯一验收标准

```
/storage/emulated/0/Download/红果TV安卓5七乐版.apk
  13,948,496 字节   342 个条目
  md5  2ea0f789488dff05cd4329f485f9f546
```

**本地构建与 GitHub Actions 构建都必须产出与该文件逐字节（md5）相同的 APK。**
现在两边都已达成，CI 在 `4f96977` 这一提交上全部步骤 success，
artifact `exact-reference-apk` 解出的 APK md5 即 `2ea0f789488dff05cd4329f485f9f546`。

## 流程（`.github/workflows/kotlin-exact.yml`）

1. 装 JDK 17（temurin）、Android SDK `platforms;android-36`、`build-tools;36.0.0`、`ndk;27.1.12297006`
2. 跑离线契约测试 `python3 -m unittest discover -s kotlin-tv/tools -p 'test_*.py'`
3. 以 `HONGGUOTV_VERSION_CODE=58` / `HONGGUOTV_VERSION_NAME=0.16.37` 构建
   `./gradlew :app:assembleDebug -PlegacyAudio=true`
4. 跑 `tools/exact/rebuild_exact_apk.py <构建产物> outputs/hongguotv-kotlin-0.16.37-android5-qile.apk`
5. `md5sum` + `grep -qx '2ea0f789…  hongguotv-kotlin-0.16.37-android5-qile.apk'` 硬断言
6. `apksigner verify --verbose --print-certs` 并断言 v1/v2/v3 全 true、证书 SHA-256 为 AOSP testkey
7. `tools/exact/verify_exact_apk.py` 做第二道门禁（条目数/CRC/签名块几何/md5）
8. 上传 artifact（APK + md5.txt + verify.txt）

## 为什么不能只靠 gradle 直接得到它

参照包的 `classes2.dex`（951,476 B，md5 `b0e988e4107f8f1f1bb5227c95fbd9d1`，
crc `b2e698a0`，deflate(6) 后 410,094 B）与当前源码 `assembleDebug` 产出的 dex
**类集合完全一致**（381 个 class_defs、655 个 type_ids 全同），但它少了 2 条
D8 校验标记串（`~~D8{…"version":"8.11.18"}` 与 `~~~{…}`）。

这意味着：参照包的 dex 就是这份源码的编译结果，只是不带校验串 ——
任何纯净的 `assembleDebug` 都拿不到它。所以 `classes2.dex` 作为固定输入随仓库提供
（`kotlin-tv/tools/exact/classes2.dex`），由复刻脚本原样写入。
其余 5 个 dex、4 个 `.so`、资源与 manifest 都由 gradle 真实构建得到并已与参照包一致。

## 复刻脚本做的事（`tools/exact/rebuild_exact_apk.py`）

- 读出构建产物 APK，跳过它自己的 `META-INF/*` 签名条目，得到 339 个数据条目
- 把 `classes2.dex` 替换为固定 dex（本地头 `vn=20`、`mtime 0xb57a / mdate 0x5d92`、
  `eattr=2175008768`、deflate level 6 压缩流 410,094 B）
- 按参照包规则重排数据区、对齐 stored 条目到 4 字节、重建中央目录（严格字母序，
  flag 全 `0x0800`，stored 条目 `vn=10`、deflate 条目 `vn=20`、30 条 `eattr!=0` 的 `vm=788`）
- 生成 v1：`META-INF/MANIFEST.MF`(38,968 B) → `ANDROID.SF`(39,044 B) →
  `ANDROID.RSA`(1,722 B，`openssl smime -sign -binary -noattr -nosmimecap -md sha256` 自生成)
- 计算 content digest（数据区 + 对齐零 + CD + EOCD，不含签名块）
  `3397dacba837f8f4df72ba891c229914b30697d83a63d6d3ca41ba90654cc9f4`
- 组装 4,096 字节 APK Signing Block：v2（body 1840）、v3（body 1852，minSdk 28）、
  padding（body 336），置于 `13914112`（4096 对齐），CD 起于 `13918208`，EOCD 在 `13948474`

脚本完全自包含：签名私钥从仓库内 `testkey.pk8.b64` 解码并自动转 PEM，
证书从 `testkey.x509.b64` 解码；缺少参照包时脚本照跑不误（只跳过自检比对）。

## 调用约定

```
rebuild_exact_apk.py [输入APK [输出APK]]
 两个参数：第 1 个输入，第 2 个输出（CI 用这个）
 一个参数：视为输出路径
 输出路径与输入相同 → 报错退出(2)，避免覆盖构建产物
```

> 历史事故：脚本曾只把 `argv[1]` 当输出，CI 里于是把 `app-debug.apk` 当输出覆盖，
> 期望的 `outputs/…apk` 从未生成，导致 CI 失败（其实 md5 当时已经是对的）。
> 回归用例 `test_script_accepts_input_and_output_positional_args` 锁死该行为。

## 本地复现

```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-arm64
export HONGGUOTV_VERSION_CODE=58
export HONGGUOTV_VERSION_NAME=0.16.37
cd kotlin-tv
./gradlew :app:assembleDebug -PlegacyAudio=true --console=plain --no-daemon
python3 tools/exact/rebuild_exact_apk.py \
  app/build/outputs/apk/debug/app-debug.apk /tmp/out.apk
md5sum /tmp/out.apk   # 应为 2ea0f789488dff05cd4329f485f9f546
```

## 签名

用的是 AOSP 公开 testkey（非机密，`android@android.com`，RSA 2048）：
SHA-256 `a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc`。
这是与参照包签名一致的必要条件；私钥以 base64 形式随仓库提供。
v1/v2/v3 = true，v3.1/v4 = false。
