"""Prints the centre of the first UI node whose text or content-desc starts with argv[1]."""
import re, sys
xml = open('/tmp/ui.xml', encoding='utf8', errors='ignore').read()
want = sys.argv[1]
for node in re.findall(r'<node\b[^>]*>', xml):
    attrs = dict(re.findall(r'([\w-]+)="([^"]*)"', node))
    b = re.match(r'\[(\d+),(\d+)\]\[(\d+),(\d+)\]', attrs.get('bounds', ''))
    if b and (attrs.get('text', '').startswith(want) or attrs.get('content-desc', '').startswith(want)):
        x1, y1, x2, y2 = map(int, b.groups())
        print((x1 + x2) // 2, (y1 + y2) // 2)
        break
