"""Makes one test file per format from the sample radiograph, for the emulator format test.
Usage: make-test-files.py OUT_DIR"""
import io, os, sys, tempfile
import numpy as np
from PIL import Image

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from testimage import get_xray

out = sys.argv[1]
os.makedirs(out, exist_ok=True)
# a radiograph from the repository, from Wikimedia Commons, or a synthetic one: never a missing file
src = get_xray(os.path.join(tempfile.mkdtemp(), "source.jpg"))
small = os.path.join(os.path.dirname(os.path.abspath(__file__)), "test-data", "xray-leg-small.jpg")
if not os.path.exists(small): small = src
img = Image.open(src).convert("RGB")
p = lambda n: os.path.join(out, n)

# --- pictures
img.save(p("xray.jpg"), quality=90)
img.save(p("xray.png"))
img.save(p("xray.webp"))
img.save(p("xray.bmp"))
img.convert("P").save(p("xray.gif"))
img.convert("L").save(p("xray.tif"), compression="tiff_lzw")
try:
    import pillow_heif
    pillow_heif.register_heif_opener()
    img.save(p("xray.heic"))
except Exception as e:
    print("HEIC skipped:", e)

# --- DICOM, uncompressed 16-bit with a window, like a radiograph from a PACS
import pydicom
from pydicom.dataset import FileDataset, FileMetaDataset
from pydicom.uid import ExplicitVRLittleEndian, generate_uid
g = (np.asarray(img.convert("L"), dtype=np.uint16) * 16)
meta = FileMetaDataset(); meta.TransferSyntaxUID = ExplicitVRLittleEndian
meta.MediaStorageSOPClassUID = "1.2.840.10008.5.1.4.1.1.1"; meta.MediaStorageSOPInstanceUID = generate_uid()
ds = FileDataset(p("xray.dcm"), {}, file_meta=meta, preamble=b"\0" * 128)
ds.is_little_endian = True; ds.is_implicit_VR = False
ds.PatientName = "Test^Fictional"; ds.Modality = "CR"
ds.SamplesPerPixel = 1; ds.PhotometricInterpretation = "MONOCHROME2"
ds.Rows, ds.Columns = g.shape
ds.BitsAllocated = 16; ds.BitsStored = 12; ds.HighBit = 11; ds.PixelRepresentation = 0
ds.WindowCenter = 2000; ds.WindowWidth = 4000
ds.PixelData = g.tobytes(); ds.save_as(p("xray.dcm"))

# --- PDFs
from fpdf import FPDF
text = "Fictional patient, 54 years old. Cough for three days, no fever. Chest sounds clear. Plan: rest and fluids."
t = FPDF(); t.add_page(); t.set_font("Helvetica", size=12); t.multi_cell(0, 8, "Clinic note\n" + text); t.output(p("doc-text.pdf"))
m = FPDF(); m.add_page(); m.set_font("Helvetica", size=12); m.multi_cell(0, 8, "Radiology request\n" + text)
m.image(src, w=100); m.output(p("doc-mixed.pdf"))                       # text and a picture on one page
scan = [img.resize((600, 600)), img.resize((600, 600)).rotate(90), img.resize((600, 600)).rotate(180)]
scan[0].save(p("doc-scan.pdf"), "PDF", resolution=100, save_all=True, append_images=scan[1:])   # image-only, 3 pages
from pypdf import PdfReader, PdfWriter
w = PdfWriter(); [w.add_page(pg) for pg in PdfReader(p("doc-text.pdf")).pages]
w.encrypt("secret", algorithm="AES-256")
with open(p("doc-locked.pdf"), "wb") as f: w.write(f)

# --- other documents
open(p("note.txt"), "w").write(text + "\n")
open(p("table.csv"), "w").write("test,value,unit\nhemoglobin,13.2,g/dL\nwbc,6.1,10^9/L\n")
from docx import Document
d = Document(); d.add_paragraph("Discharge summary (fictional). " + text); d.add_picture(small); d.save(p("report.docx"))
print(sorted(os.listdir(out)))
