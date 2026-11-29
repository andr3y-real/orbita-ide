"""Align stored ZIP entries when the SDK's native zipalign cannot run on the host."""
import struct
import sys
import zipfile


def align(source, destination):
    with zipfile.ZipFile(source) as src, zipfile.ZipFile(destination, "w") as dst:
        for info in src.infolist():
            data = src.read(info.filename)
            if info.compress_type == zipfile.ZIP_STORED:
                name = info.filename.encode("utf-8" if info.flag_bits & 0x800 else "ascii")
                offset = dst.fp.tell() + 30 + len(name) + len(info.extra)
                padding = (-offset) % 4
                if padding:
                    info.extra += struct.pack("<HH", 0xffff, padding) + bytes(padding)
            dst.writestr(info, data)
    with open(destination, "rb") as raw, zipfile.ZipFile(destination) as result:
        for info in result.infolist():
            if info.compress_type != zipfile.ZIP_STORED:
                continue
            raw.seek(info.header_offset + 26)
            name_length, extra_length = struct.unpack("<HH", raw.read(4))
            if (info.header_offset + 30 + name_length + extra_length) % 4:
                raise ValueError("Unaligned entry: " + info.filename)


if __name__ == "__main__":
    align(sys.argv[1], sys.argv[2])
