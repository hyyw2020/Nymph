# -*- coding: utf-8 -*-
"""生成 NymphAuto 干净源码包（v3.0.0）。

从工作树打包可审阅源码，排除构建产物 / 二进制资源 / 敏感文件：
- build/ .gradle/ .kotlin/ .idea/ *.iml
- app/src/main/assets/models（ONNX 等二进制，体积大且不属源码审阅范围）
- jniLibs、*.so（原生库二进制）
- 任何 .apk/.jks/.keystore/.p12 及含 token/凭据的文件
"""
import os, re, zipfile

ROOT = '/workspace/NymphAuto'
# 输出名随 build.gradle.kts 的 versionName 自动生成，避免与发版版本错位。
_ver = re.search(r'versionName\s*=\s*"([^"]+)"',
                 open(os.path.join(ROOT, 'app', 'build.gradle.kts'), encoding='utf-8').read())
OUT = f'/workspace/NymphAuto-source-v{_ver.group(1) if _ver else "0"}.zip'

# .cxx（CMake/NDK 构建缓存）属构建产物，与 build/ .gradle/ 同性质，不得进源码包。
# ADR-076 / 阶段2 P0-4：__pycache__ 为 Python 字节码缓存，与 build/ 同性质，排除。
SKIP_DIRS = {'.git', 'build', '.gradle', '.kotlin', '.idea', 'node_modules',
             'jniLibs', 'models', '.codebuddy', '.cxx', '__pycache__'}
SKIP_EXT = {'.apk', '.jks', '.keystore', '.p12', '.pfx', '.so', '.onnx',
            '.bin', '.zip', '.idsig', '.class'}
SENSITIVE_NAMES = ('gitee_token', 'github_token', 'sign_', 'sign_env',
                   'git-credentials', 'credentials', 'token',
                   # v3.2.3：机器相关的 SDK 路径，不进源码包（旧包曾带出 /opt/android-sdk）。
                   'local.properties')
# ADR-076 / 阶段2 P0-4：交付清单随包同步；从 /workspace 按原名纳入包内 docs/。
EXTRA_DOCS = [
    '/workspace/v3.1.4_取帧契约收口_交付清单.md',
    '/workspace/NymphAuto-stage1_产物收口交付清单.md',
]

def keep(full: str, name: str) -> bool:
    if name in SENSITIVE_NAMES or any(s in name for s in SENSITIVE_NAMES):
        return False
    ext = os.path.splitext(name)[1].lower()
    if ext in SKIP_EXT:
        return False
    # 允许源码 / 文档 / 配置类；.py 为门禁脚本（verify_release/check_wording/check_elf_alignment），
    # 阶段2 起必须随源码包同步，否则包内门禁仍是旧版（P0-4）。
    # v3.2.1 打包修复：native 源(.c/.cpp/.h/.hpp)、golden 测试基准(.zjs)、Gradle 配置(.properties)
    # 同属源码包必需项。缺 native 源 → CMake add_library 失败；缺 .zjs → GoldenScriptImportTest 必挂；
    # 缺 gradle.properties → AndroidX/JVM 配置丢失。三者任一缺失都让「从源码构建/测试」不可用。
    return ext in {'.kt', '.kts', '.java', '.c', '.cpp', '.h', '.hpp',
                   '.md', '.txt', '.json', '.xml', '.zjs',
                   '.gradle', '.properties', '.pro', '.cfg', '.yaml', '.yml', '.toml',
                   '.png', '.jpg', '.svg', '.webp', '.html', '.css', '.js', '.py', '.sh'}

files = []
for dirpath, dirnames, filenames in os.walk(ROOT):
    dirnames[:] = [d for d in dirnames if d not in SKIP_DIRS
                   and not any(s in d for s in SENSITIVE_NAMES)]
    # assets/models 仅排除其二进制，但保留目录与说明文件
    if os.path.basename(dirpath) == 'models' and 'assets' in dirpath.split(os.sep):
        filenames[:] = [f for f in filenames
                        if os.path.splitext(f)[1].lower() not in {'.onnx', '.bin'}]
    for fn in filenames:
        if keep(os.path.join(dirpath, fn), fn):
            files.append(os.path.join(dirpath, fn))

files.sort()
# 交付清单按原名纳入包内 docs/，不改动工作区源文件；缺失则跳过并记录，不虚指。
extra = [(p, 'NymphAuto/docs/' + os.path.basename(p))
         for p in EXTRA_DOCS if os.path.isfile(p)]
with zipfile.ZipFile(OUT, 'w', zipfile.ZIP_DEFLATED) as z:
    for f in files:
        rel = os.path.relpath(f, ROOT)
        z.write(f, 'NymphAuto/' + rel)
    for src, arc in extra:
        z.write(src, arc)

with zipfile.ZipFile(OUT) as z:
    ns = [n for n in z.namelist() if not n.endswith('/')]
    import hashlib
    h = hashlib.sha256()
    with open(OUT, 'rb') as f:
        for c in iter(lambda: f.read(1 << 20), b''):
            h.update(c)
    print('源码包文件数', len(ns), '字节', os.path.getsize(OUT), 'SHA', h.hexdigest())
