"""Rebuild the Android launcher and the shared README / in-app image with Pillow."""
import argparse
import io
import json
import math
import sys
from pathlib import Path

sys.dont_write_bytecode = True
from PIL import Image
from render_layout import render_layout

ROOT = Path(__file__).resolve().parents[2]
ART = ROOT / 'assets/branding'
RES = ROOT / 'app/src/main/res'


def background(size, colors):
    start, end = colors['top_rgb'], colors['bottom_rgb']
    rows = []
    for y in range(size):
        # The family's gradient is defined on a 1024-row reference grid.
        source_y = int((y + 0.5) * 1024 / size)
        t = min(1, max(0, (source_y - 1024 / 6) / (1024 * 2 / 3)))
        rows.append(tuple(math.floor(a + (b - a) * t + 0.5) for a, b in zip(start, end)))
    strip = Image.new('RGB', (1, size))
    strip.putdata(rows)
    return strip.resize((size, size), Image.Resampling.NEAREST)


def png(image):
    data = io.BytesIO()
    image.save(data, 'PNG', compress_level=9)
    return data.getvalue()


def bitmap_xml(resource):
    return ('<?xml version="1.0" encoding="utf-8"?>\n'
            '<bitmap xmlns:android="http://schemas.android.com/apk/res/android"\n'
            f'    android:src="@drawable/{resource}"\n'
            '    android:gravity="fill"\n    android:filter="true" />\n').encode()


def adaptive_xml(themed):
    roles = ('background', 'foreground', 'monochrome') if themed else ('background', 'foreground')
    layers = ''.join(f'    <{role} android:drawable="@drawable/ic_launcher_{role}" />\n' for role in roles)
    return ('<?xml version="1.0" encoding="utf-8"?>\n'
            '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
            + layers + '</adaptive-icon>\n').encode()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--check', action='store_true', help='verify the checked-in resource files')
    args = parser.parse_args()
    layout = json.loads((ART / 'launcher-layout.json').read_text(encoding='utf-8'))
    with Image.open(ART / layout['main']['source']) as main_art, Image.open(ART / layout['badge']['source']) as face:
        foreground = render_layout(main_art.convert('RGBA'), face.convert('RGBA'), layout)
    backdrop = background(foreground.width, layout['background'])
    composite = Image.alpha_composite(backdrop.convert('RGBA'), foreground)
    with Image.open(ART / 'display-frame-alpha.png') as frame:
        display = composite.resize(frame.size, Image.Resampling.LANCZOS, box=tuple(layout['visible_rect_px']))
        display.putalpha(frame.convert('L'))

    outputs = {
        'drawable-nodpi/launcher_foreground_image.png': png(foreground),
        'drawable-nodpi/launcher_background_image.png': png(backdrop),
        'drawable-nodpi/brand_app_icon.png': png(display),
        'drawable/ic_launcher_background.xml': bitmap_xml('launcher_background_image'),
        'drawable/ic_launcher_foreground.xml': bitmap_xml('launcher_foreground_image'),
        'drawable/ic_launcher_monochrome.xml': (ART / 'browser-external-monochrome.xml').read_bytes(),
        'mipmap-anydpi-v26/ic_launcher.xml': adaptive_xml(False),
        'mipmap-anydpi-v33/ic_launcher.xml': adaptive_xml(True),
    }
    for relative, data in outputs.items():
        path = RES / relative
        if path.is_file() and path.read_bytes() == data:
            continue
        if args.check:
            raise SystemExit(f'Out-of-date launcher resource: {relative}')
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)
    print(f'{len(outputs)} launcher resources verified' if args.check else f'Rebuilt {len(outputs)} launcher resources')


if __name__ == '__main__':
    main()
