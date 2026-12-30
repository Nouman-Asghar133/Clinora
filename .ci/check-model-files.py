"""Checks that a folder holds exactly two files: MedGemma 1 4B (Gemma 3, 4-bit) and its 8-bit mmproj.
Usage: check-model-files.py DIR   (exit 1 with a clear message otherwise)"""
import os, sys
from gguf import GGUFReader

FOUR_BIT = {"Q4_0", "Q4_1", "Q4_K", "IQ4_NL", "IQ4_XS"}
d = sys.argv[1]
errors = []
files = sorted(os.listdir(d))
if len(files) != 2 or not all(f.lower().endswith(".gguf") for f in files):
    errors.append(f"the folder must hold exactly two .gguf files, it holds: {files}")


def text(r, k):
    f = r.fields.get(k)
    return bytes(f.parts[f.data[0]]).decode() if f else None


def number(r, k):
    f = r.fields.get(k)
    return int(f.parts[f.data[0]][0]) if f else None


main = proj = 0
for f in files:
    if not f.lower().endswith(".gguf"):
        continue
    r = GGUFReader(os.path.join(d, f))
    arch = text(r, "general.architecture")
    types = lambda pick: [t.tensor_type.name for t in r.tensors if pick(t)]
    if arch == "clip":
        w = types(lambda t: len(t.shape) >= 2)
        q8 = w.count("Q8_0")
        print(f"{f}: mmproj, {q8}/{len(w)} weight tensors are Q8_0")
        if w and q8 * 2 > len(w): proj += 1
        else: errors.append(f"{f}: the mmproj must be 8-bit (Q8_0)")
    else:
        ffn = types(lambda t: t.name.endswith("ffn_gate.weight") or t.name.endswith("ffn_up.weight"))
        four = sum(1 for n in ffn if n in FOUR_BIT)
        names = " ".join(str(text(r, k.name) or "") for k in r.fields.values() if k.name.startswith("general.") and len(k.types) == 1 and k.types[0].name == "STRING").lower()
        print(f"{f}: arch={arch} layers={number(r, 'gemma3.block_count')} name={text(r, 'general.name')!r} 4-bit ffn tensors {four}/{len(ffn)}")
        if arch != "gemma3" or number(r, "gemma3.block_count") != 34: errors.append(f"{f}: not MedGemma 1 4B (Gemma 3, 34 layers)")
        elif "medgemma" not in names: errors.append(f"{f}: the file does not say it is MedGemma")
        elif not ffn or four * 2 <= len(ffn): errors.append(f"{f}: the main model must be 4-bit")
        else: main += 1
if (main, proj) != (1, 1) and not errors:
    errors.append(f"expected one 4-bit model and one 8-bit mmproj, found {main} and {proj}")
for e in errors: print("::error::" + e)
sys.exit(1 if errors else 0)
