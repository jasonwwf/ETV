import re, io, sys, os, time
sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding='utf-8', errors='replace')

# ========== 1. 重新构建干净channels.txt —— 修复国际频道group-title ==========
os.chdir(os.path.dirname(os.path.abspath(__file__)))

devtools = os.environ.get('ETV_DEVTOOLS_DIR', os.path.join(os.path.dirname(os.path.abspath(__file__)), 'devtools'))

# 国家文件名 → group-title映射
COUNTRY_MAP = {
    'foreign-iptv-us':     '🇺🇸 美国频道',
    'foreign-iptv-uk':     '🇬🇧 英国频道',
    'foreign-iptv-uk_bbc': '🇬🇧 BBC频道',
    'foreign-iptv-jp':     '🇯🇵 日本频道',
    'foreign-iptv-kr':     '🇰🇷 韩国频道',
    'foreign-iptv-au':     '🇦🇺 澳洲频道',
    'foreign-iptv-nz':     '🇳🇿 新西兰频道',
    'foreign-iptv-de':     '🇩🇪 德国频道',
    'foreign-iptv-fr':     '🇫🇷 法国频道',
    'foreign-iptv-it':     '🇮🇹 意大利频道',
    'foreign-iptv-es':     '🇪🇸 西班牙频道',
    'foreign-iptv-ru':     '🇷🇺 俄罗斯频道',
    'foreign-iptv-ru_rt':  '🇷🇺 俄罗斯直播',
    'foreign-iptv-us_abcnews': '🇺🇸 ABC新闻',
    'foreign-iptv-us_cbsn':    '🇺🇸 CBS新闻',
    'foreign-iptv-us_pbs':     '🇺🇸 PBS公共台',
}

# 付费分组 - 删全组
PAID_GROUPS = ['💰央视付费频道', '📺央视频道-影视', '📺央视频道-电视剧',
               '📺央视频道-电影', '📺央视频道-综艺', '📺央视频道-少儿',
               '📺央视频道-纪录片', '📺央视频道-体育赛事']
# 点播/非直播分组 - 删全组
VOD_GROUPS = ['🏛经典剧场']

# ====== 读Guovin ======
with open(f'{devtools}\\source-Guovin-result.m3u.m3u', 'rb') as f:
    guovin_raw = f.read()
guovin_text = guovin_raw.decode('utf-8', 'ignore').replace('\r\n', '\n').replace('\r', '\n').lstrip('\ufeff')

# ====== 读每个iptv-org国家源 + 自动补group-title ======
iptv_text = ''
for stem, country_group in COUNTRY_MAP.items():
    fp = f'{devtools}\\{stem}.m3u'
    if not os.path.exists(fp):
        continue
    with open(fp, 'rb') as f:
        raw = f.read()
    t = raw.decode('utf-8', 'ignore').replace('\r\n', '\n').replace('\r', '\n').lstrip('\ufeff')
    # 给每个#EXTINF补 group-title（如果还没有）
    out_lines = []
    for line in t.split('\n'):
        if line.startswith('#EXTINF'):
            if 'group-title=' not in line:
                line = line.rstrip() + f' group-title="{country_group}"'
            out_lines.append(line)
        else:
            out_lines.append(line)
    iptv_text += '\n' + '\n'.join(out_lines)
    print(f'  + {stem} → {country_group}')

all_lines = guovin_text.split('\n') + iptv_text.split('\n')
print(f'\n合并总行数: {len(all_lines)}')

# ====== 过滤 ======
VOD_NAME_KW = ['点播', 'VOD', 'vod', '专题', '经典剧场', '剧场']
VOD_URL_KW = ['/vod/', '/epg/', '?vod=', '?epg=']
GEO_BLOCKED = '[Geo-blocked]'

filtered = []
skip_next = False
r_paid = r_vod = r_geo = r_url = 0

for line in all_lines:
    if skip_next:
        skip_next = False; continue

    if line.startswith('#EXTINF'):
        m_group = re.search(r'group-title="([^"]+)"', line)
        group = m_group.group(1) if m_group else ''
        m_name = re.search(r',(.+)$', line)
        name = m_name.group(1).strip() if m_name else ''

        if group in PAID_GROUPS:
            skip_next = True; r_paid += 1; continue
        if group in VOD_GROUPS:  # 经典剧场整组删
            skip_next = True; r_vod += 1; continue
        if GEO_BLOCKED in line or GEO_BLOCKED in name:
            skip_next = True; r_geo += 1; continue

        # 点播关键字过滤（排除"电影频道/音乐频道"等直播台）
        vod_hit = False
        for kw in VOD_NAME_KW:
            if kw in name:
                if not any(s in name for s in ['直播电影', '电影频道', '音乐频道', '游戏频道', '动画频道', '戏曲频道']):
                    vod_hit = True; break
        if vod_hit:
            skip_next = True; r_vod += 1; continue

        if GEO_BLOCKED in line:
            line = line.replace(GEO_BLOCKED, '')

    elif line.startswith('http') or line.startswith('rtmp') or line.startswith('rtsp'):
        for kw in VOD_URL_KW:
            if kw in line:
                r_url += 1; skip_next = True; break
        if skip_next: continue

    filtered.append(line)

print(f'\n过滤: 付费{r_paid} 点播{r_vod} Geo{r_geo} VOD-URL{r_url} 剩{sum(1 for l in filtered if l.startswith("#EXTINF"))}EXTINF')

# ====== 同频道多URL合并（去重）======
deduped = []
seen = {}  # (group, name) -> set of urls
cur_group = ''; cur_name = ''; cur_extinf = None; cur_urls = []

def flush():
    global cur_extinf, cur_urls, cur_group, cur_name
    if cur_extinf and cur_urls:
        key = (cur_group, cur_name)
        if key not in seen:
            seen[key] = set(cur_urls)
            deduped.append(cur_extinf)
            for u in cur_urls: deduped.append(u)
        else:
            for u in cur_urls:
                if u not in seen[key]:
                    seen[key].add(u)
                    deduped.append(u)

for line in filtered:
    if line.startswith('#EXTINF'):
        flush()
        m_group = re.search(r'group-title="([^"]+)"', line)
        cur_group = m_group.group(1) if m_group else '(未分组)'
        m_name = re.search(r',(.+)$', line)
        cur_name = m_name.group(1).strip() if m_name else ''
        cur_extinf = line; cur_urls = []
    elif line.startswith('http') or line.startswith('rtmp') or line.startswith('rtsp'):
        cur_urls.append(line.strip())
flush()

# ====== tvg-chno补完 ======
CHNO_MAP = {
    'CCTV-1':1,'CCTV-1综合':1, 'CCTV-2':2,'CCTV-2财经':2, 'CCTV-3':3,'CCTV-3综艺':3,
    'CCTV-4':4,'CCTV-4中文国际':4, 'CCTV-5':5,'CCTV-5体育':5,
    'CCTV-5+':6,'CCTV-5+体育赛事':6,
    'CCTV-6':7,'CCTV-6电影':7, 'CCTV-7':8,'CCTV-7国防军事':8, 'CCTV-8':9,'CCTV-8电视剧':9,
    'CCTV-9':10,'CCTV-9纪录':10, 'CCTV-10':11,'CCTV-10科教':11,
    'CCTV-11':12,'CCTV-11戏曲':12, 'CCTV-12':13,'CCTV-12社会与法':13,
    'CCTV-13':14,'CCTV-13新闻':14, 'CCTV-14':15,'CCTV-14少儿':15,
    'CCTV-15':16,'CCTV-15音乐':16, 'CCTV-16':17,'CCTV-16奥林匹克':17,
    'CCTV-17':18,'CCTV-17农业农村':18,
}
chno_added = 0
final_lines = []
for line in deduped:
    if line.startswith('#EXTINF') and 'tvg-chno=' not in line:
        m_name = re.search(r',(.+)$', line)
        if m_name:
            name = m_name.group(1).strip()
            num = None
            if name in CHNO_MAP: num = CHNO_MAP[name]
            else:
                m_cctv = re.search(r'CCTV-(\d+)', name)
                if m_cctv:
                    n = int(m_cctv.group(1))
                    if 1<=n<=18: num = n
            if num:
                line = line.replace('group-title=', f'tvg-chno="{num}" group-title=')
                chno_added += 1
    final_lines.append(line)

# ====== 写回 ======
content = '\n'.join(final_lines)
with open('channels.txt', 'wb') as f:
    f.write(content.encode('utf-8'))

extinf = sum(1 for l in final_lines if l.startswith('#EXTINF'))
urls = sum(1 for l in final_lines if l.startswith('http'))
print(f'\n✅ 完成! {extinf}频道, {urls}URL, {chno_added}补tvg-chno, {len(content.encode("utf-8"))}字节')

# 分组统计
groups = {}
cg = ''
for l in final_lines:
    if l.startswith('#EXTINF'):
        m = re.search(r'group-title="([^"]+)"', l)
        cg = m.group(1) if m else '(无分组)'
        groups.setdefault(cg, 0)
        groups[cg] += 1
print('\n=== 最终分组 ===')
for g in sorted(groups.keys()):
    print(f'  {g}: {groups[g]}')
