"""Re-render bootanimation.zip from web/boot-intro.html.

Usage:  pip install playwright && playwright install chromium
        python render_bootanimation.py [WIDTH HEIGHT] [--rotate]   (default 1280 800)

--rotate: for a panel that is natively portrait (adb shell wm size says 800x1280).
          Renders the landscape layout, then turns every frame 90 degrees so it
          appears upright once the panel is mounted landscape. Needs Pillow.
          If it comes out upside down, use --rotate-ccw instead.

Writes ../bootanimation.zip (stored, uncompressed, as Android requires).
part0 = black, then the logo fades in (played once, always completed).
part1 = the still logo, looped until Android finishes booting.
The last frame of part0 and the frame in part1 are identical to the page's
state when it is opened with ?from=boot, so the handoff is seamless.
"""
import asyncio, os, sys, shutil, zipfile, tempfile, pathlib
from playwright.async_api import async_playwright

HERE = pathlib.Path(__file__).resolve().parent
PAGE = (HERE.parent / 'web' / 'boot-intro.html').as_uri()
OUT = HERE.parent / 'bootanimation.zip'
ARGS = [a for a in sys.argv[1:] if not a.startswith('--')]
ROT = -90 if '--rotate' in sys.argv else (90 if '--rotate-ccw' in sys.argv else 0)
W, H = (int(ARGS[0]), int(ARGS[1])) if len(ARGS) == 2 else (1280, 800)
FPS, BLACK, FADE_S, HOLD_MS = 30, 6, 0.7, 900

async def main():
    tmp = pathlib.Path(tempfile.mkdtemp())
    (tmp / 'part0').mkdir(); (tmp / 'part1').mkdir()
    async with async_playwright() as p:
        b = await p.chromium.launch(executable_path=os.environ.get('CHROMIUM') or None)
        pg = await b.new_page(viewport={'width': W, 'height': H})
        await pg.goto(PAGE)
        await pg.wait_for_function("document.querySelector('#stage').classList.contains('go')")
        await pg.evaluate("document.fonts.ready")
        times = [None] * BLACK + [i / FPS for i in range(int(FADE_S * FPS) + 1)]
        for i, t in enumerate(times):
            ms = 0 if t is None else t * 1000
            vis = 'hidden' if t is None else 'visible'
            await pg.evaluate(f"document.getAnimations().forEach(a=>{{a.pause();a.currentTime={ms};}});"
                              f"document.querySelector('.logo-wrap').style.visibility='{vis}';")
            await pg.screenshot(path=str(tmp / 'part0' / f'{i:03d}.png'))
        await pg.evaluate(f"document.getAnimations().forEach(a=>{{a.pause();a.currentTime={HOLD_MS};}});")
        await pg.screenshot(path=str(tmp / 'part1' / '000.png'))
        await b.close()
    DW, DH = W, H
    if ROT:
        from PIL import Image
        for f in list((tmp / 'part0').iterdir()) + list((tmp / 'part1').iterdir()):
            Image.open(f).rotate(ROT, expand=True).save(f)
        DW, DH = H, W
    # The power-on logo is already on screen when the animation starts, so it opens on the still logo:
    # part0's fade-in from black read as the logo going away and coming back (Dean, 11 Dec). --fade keeps it.
    FADE = '--fade' in sys.argv
    (tmp / "desc.txt").write_text(f"{DW} {DH} {FPS if FADE else 5}\n" + ("c 1 0 part0\n" if FADE else "") + "p 0 0 part1\n")
    with zipfile.ZipFile(OUT, 'w', zipfile.ZIP_STORED) as z:
        z.write(tmp / 'desc.txt', 'desc.txt')
        for part in (('part0', 'part1') if FADE else ('part1',)):
            for f in sorted((tmp / part).iterdir()):
                z.write(f, f'{part}/{f.name}')
    shutil.rmtree(tmp)
    print('wrote', OUT, f'{DW}x{DH}', 'rotated' if ROT else '')

asyncio.run(main())
