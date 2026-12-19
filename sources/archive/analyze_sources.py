import re

with open('channels.txt', 'rb') as f:
    data = f.read()

for enc in ['utf-8', 'utf-8-sig', 'gbk', 'cp1252']:
    try:
        s = data.decode(enc)
        print(f'Encoding: {enc}, size: {len(s)}')
        break
    except:
        continue
else:
    print('ALL FAILED')
    exit(1)

lines = s.splitlines()
print(f'Total lines: {len(lines)}')

# 统计EXTINF行
extinf_lines = [l for l in lines if '#EXTINF' in l]
print(f'EXTINF lines: {len(extinf_lines)}')

# 统计URL行
url_lines = [l.strip() for l in lines if l.strip().startswith(('http', 'rtmp', 'rtsp'))]
print(f'URL lines: {len(url_lines)}')

# 所有分组
groups = {}
for l in extinf_lines:
    m = re.search(r'group-title="([^"]+)"', l)
    if m:
        g = m.group(1)
        groups[g] = groups.get(g, 0) + 1

print(f'\nAll groups ({len(groups)}):')
for g, c in sorted(groups.items(), key=lambda x: -x[1]):
    print(f'  {c:>5} x {g}')
