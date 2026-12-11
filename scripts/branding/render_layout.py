"""Composite the two approved V2 masters on a 108 dp adaptive-icon layer."""
import math

from PIL import Image, ImageFilter


def sticker(image, placement, *, fit_width=False):
    alpha = image.getchannel('A')
    left, top, right, bottom = alpha.point(lambda a: 255 if a >= 128 else 0).getbbox()
    length = right - left if fit_width else max(right - left, bottom - top)
    scale = placement['nominal_px'] / length
    padded = image.crop(placement['source_crop']).convert('RGBa')
    width, height = math.floor(padded.width * scale), math.floor(padded.height * scale)
    # Trim only the fractional transparent padding so both axes have the same scale.
    dx = (padded.width - width / scale) / 2
    dy = (padded.height - height / scale) / 2
    return padded.resize((width, height), Image.Resampling.LANCZOS,
                         box=(dx, dy, padded.width - dx, padded.height - dy)).convert('RGBA')


def render_layout(main, portrait, layout):
    side = layout['canvas_px']
    main_art = layout['main']
    badge = layout['badge']
    foreground = Image.new('RGBA', (side, side))
    foreground.alpha_composite(sticker(main, main_art), tuple(main_art['origin_px']))

    face = sticker(portrait, badge, fit_width=True)
    x, y = badge['origin_px']
    box = face.getchannel('A').point(lambda a: 255 if a >= 128 else 0).getbbox()
    if [x + box[0], y + box[1], x + box[2], y + box[3]] != badge['alpha128_bbox']:
        raise ValueError('Portrait sticker is outside the approved 18 dp registration')

    separator = badge['separator']
    edge = face.getchannel('A').filter(ImageFilter.MaxFilter(3))
    edge = edge.filter(ImageFilter.GaussianBlur(separator['blur_px']))
    shadow = Image.new('L', face.size)
    shadow.paste(edge.point(lambda a: round(a * separator['opacity'])), tuple(separator['offset_px']))
    ink = Image.new('RGBA', face.size, tuple(separator['color_rgb']))
    ink.putalpha(shadow)
    foreground.alpha_composite(Image.alpha_composite(ink, face), (x, y))

    radius = layout['safe_radius_px']
    for index, opacity in enumerate(foreground.getchannel('A').tobytes()):
        if opacity == 0:
            continue
        row, column = divmod(index, side)
        if (column + 0.5 - side / 2) ** 2 + (row + 0.5 - side / 2) ** 2 > radius ** 2:
            raise ValueError('A visible foreground pixel falls outside the 66 dp safe circle')
    return foreground
