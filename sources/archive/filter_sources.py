import re, os, sys

os.chdir(os.path.dirname(os.path.abspath(__file__)))

with open('channels.txt', 'rb') as f:
    data = f.read()

# 修复Windows PowerShell的BOM问题
if data.startswith(b'\xef\xbb\xbf'):
    data = data[3:]

# 识别换行符
if b'\r\n' in data:
    s = data.decode('utf-8')
    lines = s.split('\r\n')
elif b'\n' in data:
    s = data.decode('utf-8')
    lines = s.split('\n')
else:
    print(f'Cannot detect newlines, data size={len(data)}')
    sys.exit(1)

print(f'Total lines: {len(lines)}')
extinf = [l for l in lines if '#EXTINF' in l]
print(f'EXTINF lines: {len(extinf)}')

# 所有分组 + 过滤
SKIP_GROUPS = [
    '💰央视付费频道',
    '📺央视频道-影视',
    '📺央视频道-电视剧',
    '📺央视频道-电影',
    '📺央视频道-综艺',
    '📺央视频道-少儿',
    '📺央视频道-纪录片',
]

groups = {}
for l in extinf:
    m = re.search(r'group-title="([^"]+)"', l)
    if m:
        g = m.group(1)
        groups[g] = groups.get(g, 0) + 1

import io
sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding='utf-8', errors='replace')
print(f'\nAll groups ({len(groups)}):')
for g, c in sorted(groups.items(), key=lambda x: -x[1]):
    mark = ' 🚫' if any(s in g for s in ['💰', '-影视', '-电视剧', '-电影', '-综艺']) else ''
    print(f'  {c:>5} x {g}{mark}')

# ======== 过滤 ========
filtered = []
skip_next = False
for i, line in enumerate(lines):
    if skip_next:
        skip_next = False
        continue
    if line.startswith('#EXTINF'):
        m = re.search(r'group-title="([^"]+)"', line)
        if m:
            g = m.group(1)
            if g in SKIP_GROUPS:
                skip_next = True  # 跳过下一行URL
                continue
            # 跳过带点播标记的（名称里含点播/VOD）
            nm = re.search(r',(.+)$', line)
            if nm:
                name = nm.group(1).strip()
                if any(k in name for k in ['点播', 'VOD', 'vod', '专题']):
                    skip_next = True
                    continue
    filtered.append(line)

# 写回
with open('channels.txt', 'wb') as f:
    f.write('\n'.join(filtered).encode('utf-8'))

extinf2 = [l for l in filtered if '#EXTINF' in l]
print(f'\nAfter filter: EXTINF {len(extinf)} -> {len(extinf2)} (removed {len(extinf)-len(extinf2)})')
print(f'Written {len(filtered)} lines to channels.txt')
