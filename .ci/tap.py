"""Prints the centre of the first UI node whose text starts with argv[1]."""
import re, sys
xml = open('/tmp/ui.xml', encoding='utf8', errors='ignore').read()
for m in re.finditer(r'<node[^>]*?(?:text|content-desc)="([^"]*)"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml):
    if m.group(1).startswith(sys.argv[1]):
        a = [int(v) for v in m.groups()[1:]]
        print((a[0] + a[2]) // 2, (a[1] + a[3]) // 2)
        break
