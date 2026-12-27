#!/usr/bin/env python3
"""Use the same Material color roles in Slint and its Android view hosts."""
import argparse
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "native/slint-ui/src/material.slint"
TARGET = ROOT / "native-map/src/main/java/app/sloi/map/MaterialPalette.java"


def argb(value):
    return (value[6:] or "ff") + value[:6]


def camel(name):
    head, *tail = name.split("-")
    return head + "".join(part.title() for part in tail)


def generate():
    source = SOURCE.read_text()
    keys = re.findall(r"([a-z-]+): color", source.split("export global Material")[0])
    colors = re.findall(r"([a-z-]+): dark \? #([a-f\d]{6,8}) : #([a-f\d]{6,8}),", source)
    if not keys or keys != [name for name, _, _ in colors]:
        raise ValueError("Expected an explicit dark/light pair for every MaterialColors role")
    names = [camel(key) for key in keys]
    fields = "\n".join(f"    final int {name};" for name in names)
    assignments = "\n".join(
        f"        {camel(key)} = dark ? 0x{argb(night)} : 0x{argb(day)};"
        for key, night, day in colors
    )
    return f"""// Generated from material.slint by tools/prepare_material_palette.py.
package app.sloi.map;

final class MaterialPalette {{
    private static final MaterialPalette DAY = new MaterialPalette(false);
    private static final MaterialPalette NIGHT = new MaterialPalette(true);
    static MaterialPalette of(boolean dark) {{ return dark ? NIGHT : DAY; }}

{fields}

    private MaterialPalette(boolean dark) {{
{assignments}
    }}
}}
"""


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true")
    options = parser.parse_args()
    generated = generate()
    if options.check:
        if not TARGET.is_file() or TARGET.read_text() != generated:
            raise SystemExit("Run python3 tools/prepare_material_palette.py to sync Android colors")
        print("Slint and Android Material colors match")
    else:
        TARGET.write_text(generated)
