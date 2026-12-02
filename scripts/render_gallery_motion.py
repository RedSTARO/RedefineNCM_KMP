"""Turn the HomeFeedRenderTest drag/snap frames into a reviewable gallery excerpt (Pillow)."""
from pathlib import Path

from PIL import Image, ImageChops

ROOT = Path(__file__).resolve().parents[1]
FRAMES = ROOT / 'shared/build/reports/home-design/gallery-motion'
OUTPUT = ROOT / 'docs/previews/home/gallery-swipe.gif'


def main():
    paths = sorted(FRAMES.glob('[0-9][0-9]-*.png'))
    if len(paths) != 15:
        raise SystemExit('Generate all frames with :shared:jvmTest --tests "*HomeFeedRenderTest" first.')
    frames = []
    for path in paths:
        with Image.open(path) as image:
            frames.append(image.convert('RGB'))
    width, height = frames[0].size
    assert all(im.size == (width, height) for im in frames)
    swept = ImageChops.difference(frames[0], frames[-1]).getbbox()
    if not swept:
        raise ValueError('The gallery did not move.')
    # Keep the real section heading and a little room below the labels. No resampling,
    # invented in-between frames, pointer overlay or screenshot rebuilt from mock content.
    crop = (0, max(0, swept[1] - 64), width, min(height, swept[3] + 12))
    frames = [im.crop(crop) for im in frames]
    # Quantize the sequence together: identical artwork inks keep the same color on every frame.
    sample = Image.new('RGB', (width, frames[0].height * len(frames)))
    for i, frame in enumerate(frames):
        sample.paste(frame, (0, i * frame.height))
    palette = sample.quantize(colors=256)
    indexed = [im.quantize(palette=palette, dither=Image.Dither.NONE) for im in frames]
    # Pauses and slowed drag are for inspection. They do not prescribe the component's timing.
    indexed[0].save(OUTPUT, save_all=True, append_images=indexed[1:], loop=0,
                    duration=[850] + [85] * 8 + [45, 55, 65, 75, 85] + [1300], disposal=1)
    print(f'{OUTPUT.relative_to(ROOT)}: {len(frames)} source frames, {indexed[0].size}')


if __name__ == '__main__':
    main()
