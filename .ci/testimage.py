"""Finds a radiograph for the tests, so a missing file can never stop a run.
Order: the XRAY_URL secret, the picture kept in the repository, a public Wikimedia Commons chest radiograph
(downloaded while testing, never stored), and last a synthetic picture.
Usage: testimage.py DEST.jpg"""
import io, os, sys, urllib.request
import numpy as np
from PIL import Image, ImageDraw, ImageFilter

HERE = os.path.dirname(os.path.abspath(__file__))
COMMONS = "https://commons.wikimedia.org/wiki/Special:FilePath/Normal_posteroanterior_(PA)_chest_radiograph_(X-ray).jpg?width=1000"


def _fetch(url):
    req = urllib.request.Request(url, headers={"User-Agent": "ClinoraCI/1.0 (automated test, no personal data)"})
    return urllib.request.urlopen(req, timeout=60).read()


def _valid(data):
    try:
        Image.open(io.BytesIO(data)).verify()
        return True
    except Exception:
        return False


def synthetic():
    im = Image.new("L", (630, 630), 12)
    d = ImageDraw.Draw(im)
    d.polygon([(230, 0), (430, 0), (390, 630), (270, 630)], fill=75)      # soft tissue
    d.polygon([(310, 0), (350, 0), (336, 630), (318, 630)], fill=200)     # bone shaft
    d.ellipse([280, 540, 380, 630], fill=170)                              # joint end
    im = im.filter(ImageFilter.GaussianBlur(3))
    a = np.asarray(im, dtype=float) + np.random.default_rng(1).normal(0, 4, (630, 630))
    im = Image.fromarray(np.clip(a, 0, 255).astype("uint8"))
    ImageDraw.Draw(im).text((560, 60), "L", fill=255)
    return im.convert("RGB")


def get_xray(dest):
    sources = []
    if os.environ.get("XRAY_URL"):
        sources.append(("XRAY_URL", lambda: _fetch(os.environ["XRAY_URL"])))
    repo = os.path.join(HERE, "test-data", "xray-leg-large.jpg")
    if os.path.exists(repo):
        sources.append(("file in the repository", lambda: open(repo, "rb").read()))
    sources.append(("Wikimedia Commons chest radiograph", lambda: _fetch(COMMONS)))
    for name, get in sources:
        try:
            data = get()
            if _valid(data):
                open(dest, "wb").write(data)
                print("test radiograph:", name)
                return dest
            print("::notice::", name, "did not give a valid picture")
        except Exception as e:
            print("::notice::could not use", name, "-", e)
    print("::warning::no real radiograph available, using a synthetic picture (the model may not call it radiology)")
    synthetic().save(dest, quality=92)
    return dest


if __name__ == "__main__":
    get_xray(sys.argv[1])
