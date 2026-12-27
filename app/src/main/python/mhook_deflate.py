"""mHook 内嵌工具：360 加固 zstd 记录的纯 Python 解压。

只在 Java 侧遇到 zstd 分支时调用，避免在 Android 上依赖任何 native zstd。
"""
import zstandard as zstd


def zstd_decompress(data):
    if isinstance(data, str):
        data = data.encode("latin-1")
    elif isinstance(data, (bytearray, memoryview)):
        data = bytes(data)
    d = zstd.ZstdDecompressor()
    try:
        return d.decompress(data)
    except Exception:
        return d.stream_reader(data).read()


def ping():
    return "ok"
