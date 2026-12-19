#!/usr/bin/env python3
"""
抓取并压缩内置频道台标到 app/src/main/assets/logos/。
- 优先使用高清晰度透明底台标（fanmingming/live -> 原 tvg-logo -> CCSH/IPTV 15,688 台标库）。
- 自动裁去多余透明留白，等比缩放至 160x100 以内，输出高质量透明 WebP，总体积 < 1 MB。
- 生成 assets/logos/index.txt（每行 "频道名=文件名"），供 Android 端 O(1) 本地秒载，0 外网依赖。
"""

from __future__ import annotations

import concurrent.futures
import io
import json
import os
import re
import ssl
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Dict, List, Optional, Tuple

from PIL import Image

ROOT = Path(__file__).resolve().parent.parent
CHANNELS_FILE = ROOT / "app" / "src" / "main" / "res" / "raw" / "channels.txt"
OUT_DIR = ROOT / "app" / "src" / "main" / "assets" / "logos"
PROXY = os.environ.get("HTTPS_PROXY") or os.environ.get("HTTP_PROXY") or ""

MAX_W = 160
MAX_H = 100

SSL_CTX = ssl._create_unverified_context()
PROXY_OPENER = (
    urllib.request.build_opener(
        urllib.request.ProxyHandler({"http": PROXY, "https": PROXY}),
        urllib.request.HTTPSHandler(context=SSL_CTX),
    )
    if PROXY
    else None
)
DIRECT_OPENER = urllib.request.build_opener(
    urllib.request.ProxyHandler({}),
    urllib.request.HTTPSHandler(context=SSL_CTX),
)

# 明确别名（仅限 100% 同台映射）
EXACT_ALIASES: Dict[str, List[str]] = {
    "CCTV4K": ["CCTV4K", "CCTV-4K", "CCTV4K超高清"],
    "CCTV8K": ["CCTV8K", "CCTV-8K", "CCTV8K超高清"],
    "CCTV-5+": ["CCTV5+", "CCTV-5+", "CCTV5plus", "CCTV5P"],
    "CGTN西语": ["CGTN西语", "CGTN西班牙语", "CGTNEspanol", "CGTN-Espanol", "CGTN"],
    "CGTN阿语": ["CGTN阿语", "CGTN阿拉伯语", "CGTNArabic", "CGTN-Arabic", "CGTN"],
    "东方卫视4K": ["东方卫视4K", "东方卫视"],
    "西藏卫视（藏语）": ["西藏藏语卫视", "西藏卫视"],
    "新疆卫视": ["新疆卫视"],
    "海峡卫视": ["海峡卫视", "东南卫视"],
    "CHC动作电影": ["CHC动作电影", "动作电影"],
    "CHC家庭影院": ["CHC家庭影院", "家庭影院"],
    "CHC影迷电影": ["CHC影迷电影", "影迷电影"],
    "TVB星河": ["TVB星河", "无线星河", "星河频道"],
    "翡翠台": ["翡翠台", "TVB翡翠台"],
    "明珠台": ["明珠台", "TVB明珠台"],
    "Now财经": ["Now财经", "NOW财经", "Now财经台"],
    "RTHK32": ["RTHK32", "港台电视32", "香港电台32"],
    "HOYTV": ["HOYTV", "HOY TV", "香港开电视"],
    "中天新闻": ["中天新闻", "中天新闻台"],
    "中视": ["中视", "中视综合"],
    "中视新闻": ["中视新闻", "中视新闻台"],
    "中视经典": ["中视经典", "中视经典台"],
    "华视": ["华视", "华视主频"],
    "东森新闻": ["东森新闻", "东森新闻台"],
    "东森财经新闻": ["东森财经新闻", "东森财经", "东森财经新闻台"],
    "东森电影": ["东森电影", "东森电影台"],
    "东森洋片": ["东森洋片", "东森洋片台"],
    "民视": ["民视", "民视无线台"],
    "公视": ["公视", "公视主频"],
    "公视台语台": ["公视台语台", "公视台语"],
    "台视": ["台视", "台视主频"],
    "纬来日本": ["纬来日本", "纬来日本台"],
    "高尔夫网球": ["高尔夫网球", "高尔夫·网球", "CCTV高尔夫网球"],
    "第一剧场": ["第一剧场", "CCTV第一剧场"],
    "怀旧剧场": ["怀旧剧场", "CCTV怀旧剧场"],
    "风云剧场": ["风云剧场", "CCTV风云剧场"],
    "风云足球": ["风云足球", "CCTV风云足球"],
    "风云音乐": ["风云音乐", "CCTV风云音乐"],
    "世界地理": ["世界地理", "CCTV世界地理"],
    "兵器科技": ["兵器科技", "CCTV兵器科技"],
    "女性时尚": ["女性时尚", "CCTV女性时尚"],
    "央视台球": ["央视台球", "CCTV央视台球"],
    "央视文化精品": ["央视文化精品", "文化精品", "CCTV央视文化精品"],
    "上海教育": ["上海教育", "上海教育台", "上海教育电视台"],
    "苏州4K": ["苏州4K", "苏州新闻综合", "苏州综合"],
    "浙江教科影视": ["浙江教科影视", "浙江教科"],
}


def norm_key(name: str) -> str:
    s = name.strip().upper()
    s = s.replace("（", "(").replace("）", ")")
    s = re.sub(r"[\s\-_·•\.]+", "", s)
    return s


def encode_url(url: str) -> str:
    parts = urllib.parse.urlsplit(url)
    return urllib.parse.urlunsplit((
        parts.scheme,
        parts.netloc,
        urllib.parse.quote(parts.path, safe="/:@!$&'()*+,;=-._~"),
        urllib.parse.quote(parts.query, safe="=&/:@!$()*+,;=-._~?"),
        parts.fragment,
    ))


def fetch_bytes(url: str, use_proxy: bool = True, timeout: float = 8.0, max_bytes: int = 2 * 1024 * 1024) -> Optional[bytes]:
    enc = encode_url(url)
    req = urllib.request.Request(enc, headers={"User-Agent": "Mozilla/5.0"})
    if PROXY_OPENER is not None:
        openers = [PROXY_OPENER, DIRECT_OPENER] if use_proxy else [DIRECT_OPENER, PROXY_OPENER]
    else:
        openers = [DIRECT_OPENER]
    for op in openers:
        try:
            with op.open(req, timeout=timeout) as resp:
                if 200 <= resp.status < 300:
                    data = resp.read(max_bytes)
                    if len(data) >= 120:
                        return data
        except Exception:
            continue
    return None


def fetch_github_repo_index(repo: str, branch: str, prefix: str) -> Dict[str, str]:
    api = f"https://api.github.com/repos/{repo}/git/trees/{branch}?recursive=1"
    raw = fetch_bytes(api, use_proxy=True, timeout=15.0, max_bytes=20 * 1024 * 1024)
    if not raw:
        return {}
    tree = json.loads(raw.decode("utf-8")).get("tree", [])
    index: Dict[str, str] = {}
    for node in tree:
        path = node.get("path", "")
        if not path.startswith(prefix):
            continue
        lower = path.lower()
        if not lower.endswith((".png", ".webp", ".jpg", ".jpeg")):
            continue
        stem = Path(path).stem
        # 跳过带前导 '-' 的非标准异形文件（如 -CCTV1.png）
        if stem.startswith("-"):
            continue
        k = norm_key(stem)
        url = f"https://raw.githubusercontent.com/{repo}/{branch}/{path}"
        # 优先保留 .png
        if k not in index or (lower.endswith(".png") and not index[k].lower().endswith(".png")):
            index[k] = url
    return index


def load_channels() -> List[Tuple[str, str, str]]:
    channels = []
    for line in CHANNELS_FILE.read_text("utf-8").splitlines():
        if not line.startswith("#EXTINF"):
            continue
        mg = re.search(r'group-title="([^"]+)"', line)
        ml = re.search(r'tvg-logo="([^"]*)"', line)
        group = mg.group(1).strip() if mg else ""
        logo = ml.group(1).strip() if ml else ""
        name = line.rsplit(",", 1)[-1].strip()
        channels.append((group, name, logo))
    return channels


def build_candidate_urls(
    name: str,
    orig_logo: str,
    fmm_idx: Dict[str, str],
    ccsh_idx: Dict[str, str],
) -> List[str]:
    names_to_try: List[str] = [name]
    if name in EXACT_ALIASES:
        names_to_try.extend(EXACT_ALIASES[name])
    # CCTV-1 -> CCTV1, CETV-1 -> CETV1
    m = re.match(r"^(CCTV|CETV)-(\d+\+?)$", name, re.I)
    if m:
        names_to_try.append(f"{m.group(1).upper()}{m.group(2)}")
    # 去掉末尾“频道”/“电视台”/“台”再试一次（仅精确匹配已有台标库）
    for suffix in ("频道", "电视台"):
        if name.endswith(suffix) and len(name) > len(suffix) + 1:
            names_to_try.append(name[: -len(suffix)])
    # 带括号说明的频道去括号试一次
    if "（" in name:
        names_to_try.append(name.split("（", 1)[0])

    keys = []
    for n in names_to_try:
        k = norm_key(n)
        if k and k not in keys:
            keys.append(k)

    urls: List[str] = []

    def add(u: Optional[str]):
        if u and u not in urls:
            urls.append(u)

    # 1. fanmingming/live 风格最统一清晰（优先）
    for k in keys:
        add(fmm_idx.get(k))
    # 2. 原 channels.txt 里的 tvg-logo（排除已知返回 HTML 的 livecdn.zbds.org）
    if orig_logo and "livecdn.zbds.org" not in orig_logo:
        add(orig_logo)
    # 3. CCSH/IPTV 15688 大库
    for k in keys:
        add(ccsh_idx.get(k))
    # 4. 常见国内台标站直拼补漏
    for n in names_to_try[:2]:
        add(f"https://www.xn--rgv465a.top/tvlogo/{n}.png")
        add(f"https://tb.zbds.top/logo/{n}.png")

    return urls


def process_image_to_webp(data: bytes) -> Optional[bytes]:
    try:
        with Image.open(io.BytesIO(data)) as im:
            im.load()
            w, h = im.size
            if w < 24 or h < 24:
                return None
            rgba = im.convert("RGBA")
            # 裁掉四周全透明空白，避免台标显得过小
            bbox = rgba.getbbox()
            if not bbox:
                return None
            rgba = rgba.crop(bbox)
            if rgba.width < 16 or rgba.height < 16:
                return None
            # 等比缩放到 160x100 以内
            rgba.thumbnail((MAX_W, MAX_H), Image.Resampling.LANCZOS)
            out = io.BytesIO()
            rgba.save(out, format="WEBP", quality=85, method=6)
            return out.getvalue()
    except Exception:
        return None


def main() -> None:
    print("[1/3] 拉取开源台标库索引...", flush=True)
    fmm_idx = fetch_github_repo_index("fanmingming/live", "main", "tv/")
    ccsh_idx = fetch_github_repo_index("CCSH/IPTV", "main", "logo/")
    print(f"      fanmingming/live: {len(fmm_idx)} | CCSH/IPTV: {len(ccsh_idx)}", flush=True)

    channels = load_channels()
    print(f"[2/3] 并发下载并压缩 {len(channels)} 个频道的台标...", flush=True)

    OUT_DIR.mkdir(parents=True, exist_ok=True)
    for old in OUT_DIR.glob("*"):
        if old.is_file():
            old.unlink()

    def worker(idx_ch: Tuple[int, Tuple[str, str, str]]):
        idx, (group, name, orig_logo) = idx_ch
        cands = build_candidate_urls(name, orig_logo, fmm_idx, ccsh_idx)
        for u in cands:
            use_proxy = any(h in u for h in ("github", "imgur", "jsdelivr", "fanmingming"))
            raw = fetch_bytes(u, use_proxy=use_proxy, timeout=7.0)
            if not raw:
                continue
            webp = process_image_to_webp(raw)
            if webp:
                fname = f"l_{idx:03d}.webp"
                (OUT_DIR / fname).write_bytes(webp)
                return (idx, group, name, fname, len(webp), u)
        return (idx, group, name, None, 0, None)

    results = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=20) as pool:
        for res in pool.map(worker, enumerate(channels, start=1)):
            results.append(res)

    results.sort(key=lambda x: x[0])
    ok_rows = [r for r in results if r[3] is not None]
    miss_rows = [r for r in results if r[3] is None]

    # 写入 index.txt（每行 "频道名=文件名"）
    index_lines = [f"{r[2]}={r[3]}" for r in ok_rows]
    (OUT_DIR / "index.txt").write_text("\n".join(index_lines) + "\n", encoding="utf-8")

    total_kb = sum(r[4] for r in ok_rows) / 1024.0
    print(f"[3/3] 完成！命中台标: {len(ok_rows)}/{len(channels)} | 缺失: {len(miss_rows)} | 总大小: {total_kb:.1f} KB")
    if miss_rows:
        print("未找到现成台标的频道（将使用精致文字徽章兜底）:")
        for _, g, n, _, _, _ in miss_rows:
            print(f"  - [{g}] {n}")


if __name__ == "__main__":
    main()
