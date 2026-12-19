#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
ETV 播放源真直播测活、防错台与高清分辨率探测工具（纯 Python 标准库，无需 ffprobe）

四道质量铁闸：
1. 严禁 VOD / 短视频假直播：拒绝含 #EXT-X-ENDLIST / PLAYLIST-TYPE:VOD 的流及已知假源黑名单域名。
2. 强制真直播滚动验证：所有通过 >=1080p 的 HLS 流间隔 12 秒二次拉取 M3U8，
   必须 #EXT-X-MEDIA-SEQUENCE 或分片列表发生变化，彻底淘汰停播僵死循环流。
3. 防错台校验 + 高可信排序：
   - 央视拒绝地方台域名混入，URL 中若出现 cctv 编号必须与频道精确一致；
   - 省级卫视拒绝县级融媒体串台；
   - 同频道优先排列「URL 语义自证匹配」的高可信流，把黑盒数字转发源靠后。
4. 跨频道内容碰撞检测：多频道共享相同重定向终址或相同首片内容指纹的假流一律剔除。

输出 6 大组（央视频道置顶，组内首位为 CCTV4K / CCTV8K）：
  1. 📺 央视频道（CCTV4K -> CCTV8K -> CCTV-1..17 / CCTV-5+ -> CETV -> CGTN）
  2. 📡 卫视频道
  3. 🌏 港澳台
  4. 🏀 体育频道
  5. 🎬 影视剧场
  6. 🏙️ 地方频道
"""

from __future__ import annotations

import collections
import concurrent.futures
import hashlib
import json
import re
import socket
import ssl
import struct
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, List, Optional, Set, Tuple

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")

ROOT = Path(__file__).resolve().parent.parent
ARCHIVE_DIR = ROOT / "sources" / "archive"
SOURCES_DIR = ROOT / "sources"
RAW_DIR = ROOT / "app" / "src" / "main" / "res" / "raw"

HTTP_TIMEOUT = 7.0
STREAM_READ_BYTES = 320 * 1024  # 读取前 320KB 足够解出 H.264 / HEVC SPS
ROLLING_WAIT_SEC = 12.0         # HLS 双采样间隔 12 秒，兼容 8~10 秒长分片真直播，精准剔除僵死流
MAX_WORKERS = 64
MAX_URLS_PER_CHANNEL = 5
MIN_HEIGHT_1080P = 1080
MIN_WIDTH_1080P = 1920

USER_AGENT = "okhttp/4.12.0"

SSL_CTX = ssl.create_default_context()
SSL_CTX.check_hostname = False
SSL_CTX.verify_mode = ssl.CERT_NONE

# 已知返回固定提示视频 / 假直播 / 非直播短视频的域名黑名单
BLOCKED_FAKE_HOSTS = (
    "kwimgs.com/",
    "vd2.bdstatic.com/",
    "epg.pw/stream/",
    "iptv.catvod.com/",
    "live.ottiptv.cc/",
    "live.metshop.top/",
    "goodiptv.club/",
)

# 仅承载地方台而非央视频道的域名（防止混进 CCTV 导致串台）
LOCAL_ONLY_DOMAINS = (
    "voc.com.cn",
    "cztv.com",
    "cztvcloud.com",
    "hebtv.com",
    "gztv.com",
    "shaoxing.com.cn",
    "hugd.com",
    "kan0512.com",
    "51kandianshi.com",
    "yunxya.com",
    "zohi.tv",
)

# 候选在线聚合订阅源
ONLINE_SOURCE_CANDIDATES = [
    ("Guovin 聚合源 (M3U)", "https://cdn.jsdelivr.net/gh/Guovin/iptv-api@gd/output/result.m3u"),
    ("Guovin IPv4 聚合源 (M3U)", "https://cdn.jsdelivr.net/gh/Guovin/iptv-api@gd/output/ipv4/result.m3u"),
    ("Guovin 聚合源 (TXT)", "https://cdn.jsdelivr.net/gh/Guovin/iptv-api@gd/output/result.txt"),
    ("zbds IPv4 测速源", "https://live.zbds.top/tv/iptv4.m3u"),
    ("Yonsm 公网精选", "https://yonsm.github.io/IPTV/online/gwjx.m3u8"),
    ("jiandantv 精简源", "https://raw.githubusercontent.com/jiandantv/IPTV2026/main/live_lite.m3u"),
]


# ===================== 比特流与 H.264 / H.265 SPS 解析 =====================

class BitReader:
    def __init__(self, data: bytes):
        self.data = data
        self.byte_pos = 0
        self.bit_pos = 0
        self.total_bits = len(data) * 8

    def read_bit(self) -> int:
        if self.byte_pos >= len(self.data):
            raise EOFError
        bit = (self.data[self.byte_pos] >> (7 - self.bit_pos)) & 1
        self.bit_pos += 1
        if self.bit_pos == 8:
            self.bit_pos = 0
            self.byte_pos += 1
        return bit

    def read_bits(self, n: int) -> int:
        val = 0
        for _ in range(n):
            val = (val << 1) | self.read_bit()
        return val

    def skip_bits(self, n: int) -> None:
        total = self.byte_pos * 8 + self.bit_pos + n
        if total > self.total_bits:
            raise EOFError
        self.byte_pos, self.bit_pos = divmod(total, 8)

    def ue(self) -> int:
        zeros = 0
        while self.read_bit() == 0:
            zeros += 1
            if zeros > 32:
                raise ValueError("invalid ue")
        if zeros == 0:
            return 0
        return (1 << zeros) - 1 + self.read_bits(zeros)

    def se(self) -> int:
        v = self.ue()
        return (v + 1) // 2 if (v & 1) else -(v // 2)


def remove_emulation_prevention(rbsp: bytes) -> bytes:
    out = bytearray()
    i = 0
    n = len(rbsp)
    while i < n:
        if i + 2 < n and rbsp[i] == 0 and rbsp[i + 1] == 0 and rbsp[i + 2] == 3:
            out.append(0)
            out.append(0)
            i += 3
        else:
            out.append(rbsp[i])
            i += 1
    return bytes(out)


def parse_h264_sps(nal: bytes) -> Optional[Tuple[int, int]]:
    if len(nal) < 4 or (nal[0] & 0x1F) != 7:
        return None
    try:
        rbsp = remove_emulation_prevention(nal[1:])
        br = BitReader(rbsp)
        profile_idc = br.read_bits(8)
        br.skip_bits(16)
        br.ue()

        chroma_format_idc = 1
        separate_colour_plane_flag = 0
        if profile_idc in (100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135):
            chroma_format_idc = br.ue()
            if chroma_format_idc > 3:
                return None
            if chroma_format_idc == 3:
                separate_colour_plane_flag = br.read_bit()
            br.ue()
            br.ue()
            br.skip_bits(1)
            if br.read_bit():
                count = 8 if chroma_format_idc != 3 else 12
                for i in range(count):
                    if br.read_bit():
                        size = 16 if i < 6 else 64
                        last_scale = 8
                        next_scale = 8
                        for _ in range(size):
                            if next_scale != 0:
                                next_scale = (last_scale + br.se() + 256) % 256
                            last_scale = last_scale if next_scale == 0 else next_scale

        br.ue()
        poc_type = br.ue()
        if poc_type == 0:
            br.ue()
        elif poc_type == 1:
            br.skip_bits(1)
            br.se()
            br.se()
            num_ref = br.ue()
            if num_ref > 256:
                return None
            for _ in range(num_ref):
                br.se()
        elif poc_type > 2:
            return None

        br.ue()
        br.skip_bits(1)
        pic_width_in_mbs_minus1 = br.ue()
        pic_height_in_map_units_minus1 = br.ue()
        frame_mbs_only_flag = br.read_bit()
        if not frame_mbs_only_flag:
            br.skip_bits(1)
        br.skip_bits(1)

        crop_left = crop_right = crop_top = crop_bottom = 0
        if br.read_bit():
            crop_left = br.ue()
            crop_right = br.ue()
            crop_top = br.ue()
            crop_bottom = br.ue()

        chroma_array_type = 0 if separate_colour_plane_flag else chroma_format_idc
        if chroma_array_type == 0:
            crop_unit_x = 1
            crop_unit_y = 2 - frame_mbs_only_flag
        else:
            sub_width_c = 2 if chroma_format_idc in (1, 2) else 1
            sub_height_c = 2 if chroma_format_idc == 1 else 1
            crop_unit_x = sub_width_c
            crop_unit_y = sub_height_c * (2 - frame_mbs_only_flag)

        width = (pic_width_in_mbs_minus1 + 1) * 16 - (crop_left + crop_right) * crop_unit_x
        height = (2 - frame_mbs_only_flag) * (pic_height_in_map_units_minus1 + 1) * 16 - (crop_top + crop_bottom) * crop_unit_y
        if 160 <= width <= 8192 and 120 <= height <= 4320:
            return (width, height)
    except Exception:
        return None
    return None


def parse_hevc_sps(nal: bytes) -> Optional[Tuple[int, int]]:
    if len(nal) < 16 or ((nal[0] >> 1) & 0x3F) != 33:
        return None
    try:
        rbsp = remove_emulation_prevention(nal[2:])
        br = BitReader(rbsp)
        br.skip_bits(4)
        max_sub_layers_minus1 = br.read_bits(3)
        br.skip_bits(1)
        br.skip_bits(96)
        if max_sub_layers_minus1 > 0:
            sub_prof, sub_lvl = [], []
            for _ in range(max_sub_layers_minus1):
                sub_prof.append(br.read_bit())
                sub_lvl.append(br.read_bit())
            for _ in range(max_sub_layers_minus1, 8):
                br.skip_bits(2)
            for i in range(max_sub_layers_minus1):
                if sub_prof[i]:
                    br.skip_bits(88)
                if sub_lvl[i]:
                    br.skip_bits(8)
        br.ue()
        chroma_format_idc = br.ue()
        if chroma_format_idc > 3:
            return None
        if chroma_format_idc == 3:
            br.skip_bits(1)
        width = br.ue()
        height = br.ue()
        if br.read_bit():
            c_left, c_right, c_top, c_bottom = br.ue(), br.ue(), br.ue(), br.ue()
            sub_w = 2 if chroma_format_idc in (1, 2) else 1
            sub_h = 2 if chroma_format_idc == 1 else 1
            width -= (c_left + c_right) * sub_w
            height -= (c_top + c_bottom) * sub_h
        if 160 <= width <= 8192 and 120 <= height <= 4320:
            return (width, height)
    except Exception:
        return None
    return None


def extract_resolution_from_annexb(es: bytes, codec_hint: Optional[str] = None) -> Optional[Tuple[int, int, str]]:
    n = len(es)
    starts = []
    i = 0
    while i < n - 4:
        idx = es.find(b"\x00\x00\x01", i)
        if idx == -1:
            break
        starts.append(idx + 3)
        i = idx + 3
        if len(starts) > 200:
            break
    for k, s in enumerate(starts):
        end = starts[k + 1] - 3 if k + 1 < len(starts) else n
        if end > s and es[end - 1] == 0:
            end -= 1
        nal = es[s:min(end, s + 256)]
        if len(nal) < 4:
            continue
        if codec_hint in (None, "h264") and (nal[0] & 0x1F) == 7:
            res = parse_h264_sps(nal)
            if res:
                return (res[0], res[1], "h264")
        if codec_hint in (None, "hevc") and ((nal[0] >> 1) & 0x3F) == 33:
            res = parse_hevc_sps(nal)
            if res:
                return (res[0], res[1], "hevc")
    return None


def parse_mpegts_resolution(data: bytes) -> Optional[Tuple[int, int, str]]:
    n = len(data)
    if n < 188 * 3:
        return None
    sync = -1
    for offset in range(min(376, n - 188 * 3)):
        if data[offset] == 0x47 and data[offset + 188] == 0x47 and data[offset + 376] == 0x47:
            sync = offset
            break
    if sync == -1:
        return None

    video_pid_codec: Dict[int, str] = {}
    pmt_pids = set()
    pes_buffers: Dict[int, bytearray] = collections.defaultdict(bytearray)
    video_pes_pids = set()

    pos = sync
    while pos + 188 <= n:
        if data[pos] != 0x47:
            nxt = data.find(b"\x47", pos + 1)
            if nxt == -1 or nxt + 188 > n:
                break
            pos = nxt
            continue
        b1, b2, b3 = data[pos + 1], data[pos + 2], data[pos + 3]
        pusi = (b1 >> 6) & 1
        pid = ((b1 & 0x1F) << 8) | b2
        afc = (b3 >> 4) & 3
        payload_start = pos + 4
        if afc in (2, 3):
            payload_start = pos + 5 + data[pos + 4]
        if afc in (1, 3) and payload_start < pos + 188:
            payload = data[payload_start:pos + 188]
            if pid == 0 and pusi and len(payload) > 12:
                sec = payload[1 + payload[0]:]
                if len(sec) >= 12 and sec[0] == 0x00:
                    sec_len = ((sec[1] & 0x0F) << 8) | sec[2]
                    end_sec = min(len(sec), 3 + sec_len - 4)
                    j = 8
                    while j + 4 <= end_sec:
                        prog_num = (sec[j] << 8) | sec[j + 1]
                        prog_pid = ((sec[j + 2] & 0x1F) << 8) | sec[j + 3]
                        if prog_num != 0:
                            pmt_pids.add(prog_pid)
                        j += 4
            elif pid in pmt_pids and pusi and len(payload) > 16:
                sec = payload[1 + payload[0]:]
                if len(sec) >= 12 and sec[0] == 0x02:
                    sec_len = ((sec[1] & 0x0F) << 8) | sec[2]
                    prog_info_len = ((sec[10] & 0x0F) << 8) | sec[11]
                    j = 12 + prog_info_len
                    end_sec = min(len(sec), 3 + sec_len - 4)
                    while j + 5 <= end_sec:
                        stype = sec[j]
                        epid = ((sec[j + 1] & 0x1F) << 8) | sec[j + 2]
                        es_info_len = ((sec[j + 3] & 0x0F) << 8) | sec[j + 4]
                        if stype == 0x1B:
                            video_pid_codec[epid] = "h264"
                        elif stype == 0x24:
                            video_pid_codec[epid] = "hevc"
                        j += 5 + es_info_len
            elif pid not in (0, 0x1FFF) and pid not in pmt_pids:
                if pusi and len(payload) >= 9 and payload[0:3] == b"\x00\x00\x01":
                    if 0xE0 <= payload[3] <= 0xEF:
                        video_pes_pids.add(pid)
                        es_chunk = payload[9 + payload[8]:]
                        if len(pes_buffers[pid]) < 262144:
                            pes_buffers[pid].extend(es_chunk)
                elif pid in video_pes_pids or pid in video_pid_codec:
                    if len(pes_buffers[pid]) < 262144:
                        pes_buffers[pid].extend(payload)
        pos += 188

    for pid in list(video_pid_codec.keys()) + [p for p in video_pes_pids if p not in video_pid_codec]:
        buf = bytes(pes_buffers.get(pid, b""))
        if buf:
            res = extract_resolution_from_annexb(buf, video_pid_codec.get(pid))
            if res:
                return res
    return None


def parse_hvcc_resolution(rec: bytes) -> Optional[Tuple[int, int, str]]:
    if len(rec) < 25:
        return None
    try:
        off = 23
        for _ in range(rec[22]):
            if off + 3 > len(rec):
                break
            nal_type = rec[off] & 0x3F
            num_nalus = (rec[off + 1] << 8) | rec[off + 2]
            off += 3
            for _ in range(num_nalus):
                if off + 2 > len(rec):
                    break
                nlen = (rec[off] << 8) | rec[off + 1]
                off += 2
                nalu = rec[off:off + nlen]
                off += nlen
                if nal_type == 33:
                    res = parse_hevc_sps(nalu)
                    if res:
                        return (res[0], res[1], "hevc")
    except Exception:
        return None
    return None


def parse_flv_resolution(data: bytes) -> Optional[Tuple[int, int, str]]:
    if len(data) < 20 or data[:3] != b"FLV":
        return None
    pos = 9
    n = len(data)
    while pos + 15 < n:
        pos += 4
        if pos + 11 > n:
            break
        tag_type = data[pos]
        data_size = (data[pos + 1] << 16) | (data[pos + 2] << 8) | data[pos + 3]
        body_start = pos + 11
        body_end = body_start + data_size
        if body_end > n:
            break
        if tag_type == 9 and data_size > 10:
            body = data[body_start:body_end]
            codec_id = body[0] & 0x0F
            if codec_id == 7 and body[1] == 0 and len(body) > 13:
                rec = body[5:]
                off = 6
                for _ in range(rec[5] & 0x1F):
                    if off + 2 > len(rec):
                        break
                    sps_len = (rec[off] << 8) | rec[off + 1]
                    off += 2
                    res = parse_h264_sps(rec[off:off + sps_len])
                    if res:
                        return (res[0], res[1], "h264")
                    off += sps_len
            elif codec_id == 12 and body[1] == 0:
                res = parse_hvcc_resolution(body[5:])
                if res:
                    return res
        pos = body_end
    return None


def detect_resolution_from_bytes(data: bytes) -> Optional[Tuple[int, int, str]]:
    if not data or len(data) < 64:
        return None
    if data[:3] == b"FLV":
        res = parse_flv_resolution(data)
        if res:
            return res
    res = parse_mpegts_resolution(data)
    if res:
        return res
    return extract_resolution_from_annexb(data)


# ===================== 网络请求与真直播流探测 =====================

def http_fetch(url: str, max_bytes: int = STREAM_READ_BYTES, timeout: float = HTTP_TIMEOUT) -> Tuple[int, str, str, bytes]:
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": USER_AGENT,
            "Accept": "*/*",
            "Connection": "close",
        },
    )
    with urllib.request.urlopen(req, timeout=timeout, context=SSL_CTX) as resp:
        status = getattr(resp, "status", 200) or 200
        final_url = resp.geturl() or url
        ctype = (resp.headers.get("Content-Type") or "").lower()
        chunks = []
        total = 0
        deadline = time.monotonic() + timeout
        while total < max_bytes:
            if time.monotonic() > deadline:
                break
            chunk = resp.read(min(32768, max_bytes - total))
            if not chunk:
                break
            chunks.append(chunk)
            total += len(chunk)
        return status, final_url, ctype, b"".join(chunks)


def is_html_or_error(ctype: str, data: bytes) -> bool:
    if "text/html" in ctype or "application/json" in ctype:
        return True
    head = data[:256].lstrip().lower()
    return head.startswith((b"<!doctype", b"<html", b"<?xml", b"{"))


def is_vod_m3u8(text: str) -> bool:
    upper = text.upper()
    return "#EXT-X-ENDLIST" in upper or "#EXT-X-PLAYLIST-TYPE:VOD" in upper


def extract_m3u8_snapshot(text: str) -> Tuple[int, str]:
    m = re.search(r"#EXT-X-MEDIA-SEQUENCE:(\d+)", text)
    seq = int(m.group(1)) if m else -1
    segs = [ln.strip() for ln in text.splitlines() if ln.strip() and not ln.strip().startswith("#")]
    fp = hashlib.md5("|".join(segs[:16]).encode("utf-8", errors="ignore")).hexdigest()[:12]
    return seq, fp


def first_m3u8_segment(text: str, base_url: str) -> Optional[str]:
    for ln in text.splitlines():
        s = ln.strip()
        if not s or s.startswith("#"):
            continue
        return urllib.parse.urljoin(base_url, s)
    return None


def probe_stream(url: str) -> Dict:
    """第一轮探测：连通性、排除 VOD/假流、获取真实分辨率与 M3U8 快照指纹"""
    t0 = time.monotonic()
    result = {
        "url": url,
        "final_url": url,
        "ok": False,
        "is_hls": False,
        "media_url": "",
        "media_seq": -1,
        "seg_fp": "",
        "content_fp": "",
        "latency_ms": 0,
        "width": 0,
        "height": 0,
        "codec": "",
        "error": "",
    }

    lower_u = url.lower()
    if any(k in lower_u for k in BLOCKED_FAKE_HOSTS):
        result["error"] = "blocked_fake_host"
        return result
    if not lower_u.startswith(("http://", "https://")):
        result["error"] = "unsupported_scheme"
        return result

    try:
        status, final_url, ctype, data = http_fetch(url, max_bytes=STREAM_READ_BYTES, timeout=HTTP_TIMEOUT)
        result["final_url"] = final_url
        if status < 200 or status >= 400 or len(data) < 32 or is_html_or_error(ctype, data):
            result["error"] = f"http_{status}"
            return result

        head = data[:512].lstrip()

        # 情况 1: HLS M3U8
        if head.startswith(b"#EXTM3U") or "mpegurl" in ctype:
            text = data.decode("utf-8", errors="ignore")
            lines = [ln.strip() for ln in text.splitlines() if ln.strip()]

            if any(ln.startswith("#EXT-X-STREAM-INF") for ln in lines):
                variants = []
                for idx, ln in enumerate(lines):
                    if ln.startswith("#EXT-X-STREAM-INF"):
                        m = re.search(r"RESOLUTION=(\d+)x(\d+)", ln, re.I)
                        w, h = (int(m.group(1)), int(m.group(2))) if m else (0, 0)
                        for j in range(idx + 1, len(lines)):
                            if not lines[j].startswith("#"):
                                variants.append((h, w, urllib.parse.urljoin(final_url, lines[j])))
                                break
                if not variants:
                    result["error"] = "empty_master"
                    return result
                variants.sort(reverse=True)
                best_h, best_w, best_sub = variants[0]

                st2, sub_final, ct2, sub_data = http_fetch(best_sub, max_bytes=131072, timeout=HTTP_TIMEOUT)
                if st2 >= 400 or is_html_or_error(ct2, sub_data) or not sub_data.lstrip().startswith(b"#EXTM3U"):
                    result["error"] = "sub_fail"
                    return result
                sub_text = sub_data.decode("utf-8", errors="ignore")
                if is_vod_m3u8(sub_text):
                    result["error"] = "vod_endlist"
                    return result
                seg_url = first_m3u8_segment(sub_text, sub_final)
                if not seg_url:
                    result["error"] = "no_seg"
                    return result
                seq, fp = extract_m3u8_snapshot(sub_text)

                need_bytes = 65536 if best_h > 0 else STREAM_READ_BYTES
                st3, _, ct3, seg_data = http_fetch(seg_url, max_bytes=need_bytes, timeout=HTTP_TIMEOUT)
                if st3 >= 400 or len(seg_data) < 1024 or is_html_or_error(ct3, seg_data):
                    result["error"] = "seg_fail"
                    return result

                result["ok"] = True
                result["is_hls"] = True
                result["media_url"] = sub_final
                result["media_seq"] = seq
                result["seg_fp"] = fp
                result["content_fp"] = hashlib.md5(seg_data[:16384]).hexdigest()[:16]
                result["latency_ms"] = int((time.monotonic() - t0) * 1000)
                if best_h > 0:
                    result["width"], result["height"] = best_w, best_h
                else:
                    res = detect_resolution_from_bytes(seg_data)
                    if res:
                        result["width"], result["height"], result["codec"] = res
                return result

            # Media Playlist
            if is_vod_m3u8(text):
                result["error"] = "vod_endlist"
                return result
            encrypted = any(ln.startswith("#EXT-X-KEY") and "METHOD=NONE" not in ln.upper() for ln in lines)
            seg_url = first_m3u8_segment(text, final_url)
            if not seg_url:
                result["error"] = "no_seg"
                return result
            seq, fp = extract_m3u8_snapshot(text)

            st2, _, ct2, seg_data = http_fetch(seg_url, max_bytes=STREAM_READ_BYTES, timeout=HTTP_TIMEOUT)
            if st2 >= 400 or len(seg_data) < 1024 or is_html_or_error(ct2, seg_data):
                result["error"] = "seg_fail"
                return result

            result["ok"] = True
            result["is_hls"] = True
            result["media_url"] = final_url
            result["media_seq"] = seq
            result["seg_fp"] = fp
            result["content_fp"] = hashlib.md5(seg_data[:16384]).hexdigest()[:16]
            result["latency_ms"] = int((time.monotonic() - t0) * 1000)
            if not encrypted:
                res = detect_resolution_from_bytes(seg_data)
                if res:
                    result["width"], result["height"], result["codec"] = res
            return result

        # 情况 2: 直连视频流 (MPEG-TS / FLV)
        res = detect_resolution_from_bytes(data)
        if res:
            result["ok"] = True
            result["width"], result["height"], result["codec"] = res
            result["content_fp"] = hashlib.md5(data[:16384]).hexdigest()[:16]
            result["latency_ms"] = int((time.monotonic() - t0) * 1000)
            return result

        result["error"] = "not_media"
        return result

    except Exception as e:
        result["error"] = type(e).__name__
        return result


def verify_hls_rolling(prev: Dict) -> bool:
    """第二轮复查：确认 HLS 播放列表分片序列或分片列表确实随时间推进（真直播）"""
    if not prev.get("is_hls"):
        return True
    target = prev.get("media_url") or prev["url"]
    try:
        st, _, ct, data = http_fetch(target, max_bytes=131072, timeout=HTTP_TIMEOUT)
        if st >= 400 or is_html_or_error(ct, data):
            return False
        text = data.decode("utf-8", errors="ignore")
        if not text.lstrip().startswith("#EXTM3U") or is_vod_m3u8(text):
            return False
        seq2, fp2 = extract_m3u8_snapshot(text)
        return (seq2 >= 0 and prev["media_seq"] >= 0 and seq2 != prev["media_seq"]) or (fp2 and fp2 != prev["seg_fp"])
    except Exception:
        return False


# ===================== 6 大组归类、防错台校验与排序 =====================

@dataclass
class ChannelItem:
    group: str
    name: str
    logo: str = ""
    urls: List[str] = field(default_factory=list)


GROUP_CCTV = "📺 央视频道"
GROUP_SATELLITE = "📡 卫视频道"
GROUP_HKTW = "🌏 港澳台"
GROUP_SPORTS = "🏀 体育频道"
GROUP_MOVIES = "🎬 影视剧场"
GROUP_LOCAL = "🏙️ 地方频道"

GROUP_PRIORITY = {
    GROUP_CCTV: 1,
    GROUP_SATELLITE: 2,
    GROUP_HKTW: 3,
    GROUP_SPORTS: 4,
    GROUP_MOVIES: 5,
    GROUP_LOCAL: 6,
}

PROVINCES = [
    "北京", "上海", "天津", "重庆",
    "广东", "浙江", "江苏", "四川", "湖南", "湖北", "河南", "河北", "山东", "福建",
    "安徽", "辽宁", "吉林", "黑龙江", "陕西", "山西", "江西", "广西", "云南", "贵州",
    "海南", "甘肃", "内蒙古", "新疆", "宁夏", "青海",
]

SATELLITE_ORDER = [
    "东方卫视4K", "湖南卫视", "浙江卫视", "东方卫视", "北京卫视", "江苏卫视", "广东卫视", "深圳卫视",
    "山东卫视", "四川卫视", "安徽卫视", "湖北卫视", "河南卫视", "黑龙江卫视", "辽宁卫视",
    "天津卫视", "重庆卫视", "东南卫视", "河北卫视", "陕西卫视", "山西卫视", "云南卫视",
    "贵州卫视", "广西卫视", "江西卫视", "吉林卫视", "内蒙古卫视", "新疆卫视", "宁夏卫视",
    "青海卫视", "甘肃卫视", "西藏卫视", "海南卫视", "大湾区卫视", "海峡卫视", "厦门卫视",
]
SATELLITE_RANK = {name: i for i, name in enumerate(SATELLITE_ORDER)}

SATELLITE_URL_HINTS = {
    "湖南卫视": ("hnws", "hunan", "mgtv"),
    "浙江卫视": ("zjws", "zhejiang", "lantian/channel001", "lantian/channel01"),
    "东方卫视": ("dfws", "dongfang", "dragontv", "bestv"),
    "东方卫视4K": ("dfws", "dongfang", "bestv", "4k"),
    "北京卫视": ("bjws", "beijing", "btv"),
    "江苏卫视": ("jsws", "jiangsu"),
    "广东卫视": ("gdws", "guangdong"),
    "深圳卫视": ("szws", "shenzhen"),
    "山东卫视": ("sdws", "shandong"),
    "四川卫视": ("scws", "sichuan"),
    "安徽卫视": ("ahws", "anhui"),
    "湖北卫视": ("hbws", "hubei"),
    "河南卫视": ("haws", "henan", "hnws"),
    "黑龙江卫视": ("hljws", "heilongjiang"),
    "辽宁卫视": ("lnws", "liaoning"),
    "天津卫视": ("tjws", "tianjin"),
    "重庆卫视": ("cqws", "chongqing"),
    "东南卫视": ("dnws", "dongnan", "fujian"),
    "河北卫视": ("hews", "hebei", "hebtv"),
    "陕西卫视": ("snws", "shaanxi", "sxws"),
    "山西卫视": ("sxws", "shanxi"),
    "云南卫视": ("ynws", "yunnan"),
    "贵州卫视": ("gzws", "guizhou"),
    "广西卫视": ("gxws", "guangxi"),
    "江西卫视": ("jxws", "jiangxi"),
    "吉林卫视": ("jlws", "jilin"),
    "内蒙古卫视": ("nmgws", "nmtv"),
    "新疆卫视": ("xjws", "xinjiang"),
    "宁夏卫视": ("nxws", "ningxia"),
    "青海卫视": ("qhws", "qinghai"),
    "甘肃卫视": ("gsws", "gansu"),
    "西藏卫视": ("xzws", "xizang"),
    "海南卫视": ("hainws", "hainan"),
    "大湾区卫视": ("nfws", "dawanqu", "nanfang"),
    "三沙卫视": ("ssws", "sansha"),
}

CITY_TO_PROVINCE = {
    "万州": "重庆", "璧山": "重庆", "江津": "重庆", "涪陵": "重庆",
    "万荣": "山西", "古县": "山西", "平遥": "山西", "怀仁": "山西", "汾西": "山西", "长子": "山西",
    "上虞": "浙江", "余姚": "浙江", "余杭": "浙江", "嘉兴": "浙江", "庆元": "浙江", "新昌": "浙江",
    "松阳": "浙江", "永嘉": "浙江", "苍南": "浙江", "衢江": "浙江", "诸暨": "浙江", "象山": "浙江",
    "遂昌": "浙江", "青田": "浙江", "龙泉": "浙江", "中国蓝": "浙江", "杭州": "浙江", "宁波": "浙江",
    "温州": "浙江", "绍兴": "浙江", "湖州": "浙江", "金华": "浙江", "台州": "浙江", "丽水": "浙江",
    "乐至": "四川", "井研": "四川", "名山": "四川", "广安": "四川", "旺苍": "四川", "荥经": "四川",
    "雅安": "四川", "成都": "四川", "夹江": "四川",
    "云霄": "福建", "福州": "福建", "厦门": "福建", "泉州": "福建",
    "任丘": "河北", "兴隆": "河北", "清河": "河北", "邯郸": "河北", "石家庄": "河北", "邢台": "河北", "滦平": "河北",
    "石河子": "新疆", "玛纳斯": "新疆", "乌鲁木齐": "新疆",
    "南国都市": "海南", "海口": "海南", "三亚": "海南",
    "嘉峪关": "甘肃", "天祝": "甘肃", "张掖": "甘肃", "白银": "甘肃", "金川": "甘肃", "兰州": "甘肃",
    "固镇": "安徽", "广德": "安徽", "祁门": "安徽", "合肥": "安徽", "亳州": "安徽", "歙县": "安徽",
    "新野": "河南", "永城": "河南", "荥阳": "河南", "梨园": "河南", "郑州": "河南",
    "番禺": "广东", "广州": "广东", "深圳": "广东", "佛山": "广东", "潮州": "广东",
    "苏州": "江苏", "镇江": "江苏", "南京": "江苏", "无锡": "江苏", "徐州": "江苏", "滨海": "江苏",
    "荆门": "湖北", "武汉": "湖北", "宜昌": "湖北", "麻城": "湖北",
    "赤峰": "内蒙古", "延边": "吉林", "来宾": "广西",
}

CHANNEL_ALIAS = {
    "高尔夫·网球": "高尔夫网球",
    "苏州4k": "苏州4K",
    "无线星河": "TVB星河",
    "浙江教科": "浙江教科影视",
    "CCTV-4K": "CCTV4K",
    "CCTV-8K": "CCTV8K",
    "CCTV4K超高清": "CCTV4K",
    "CCTV-4K超高清": "CCTV4K",
    "CCTV8K超高清": "CCTV8K",
    "CCTV-8K超高清": "CCTV8K",
}

INTERNATIONAL_PREFIXES = ("🇺🇸", "🇬🇧", "🇯🇵", "🇰🇷", "🇩🇪", "🇫🇷", "🇮🇹", "🇪🇸", "🇷🇺", "🇦🇺", "🇳🇿")
CCTV_URL_TOKEN_RE = re.compile(r"cctv[\-_]?(4k|8k|5p|5plus|5\+|\d{1,2})(?![0-9])", re.I)


def is_international_group(group: str) -> bool:
    g = group.strip()
    return g == "国际" or g.startswith(INTERNATIONAL_PREFIXES)


def normalize_channel_name(raw_name: str) -> str:
    s = raw_name.strip().replace(" [真4K]", "")
    if s in CHANNEL_ALIAS:
        s = CHANNEL_ALIAS[s]
    m_4k = re.match(r"^CCTV[\s\-]*(4K|8K)(?:超高清)?$", s, re.I)
    if m_4k:
        return f"CCTV{m_4k.group(1).upper()}"
    m = re.match(
        r"^CCTV[\s\-]*(\d+\+?)(?:[\s\-]*(?:综合|财经|综艺|中文国际|体育赛事|体育|电影|国防军事|电视剧|纪录|科教|戏曲|社会与法|新闻|少儿|音乐|奥林匹克|农业农村|HD|高清))?$",
        s,
        re.I,
    )
    if m:
        return f"CCTV-{m.group(1)}"
    m2 = re.match(r"^CETV[\s\-]*(\d+)$", s, re.I)
    if m2:
        return f"CETV-{m2.group(1)}"
    return s


def normalize_domestic_group(raw_group: str, raw_name: str) -> Optional[str]:
    g = raw_group.strip()
    name = normalize_channel_name(raw_name)
    if not name or g in ("🕘️更新时间", "更新时间") or name == "支持作者" or re.match(r"^20\d{2}-\d{2}-\d{2}", name):
        return None
    if is_international_group(g):
        return None

    upper_name = name.upper()
    if upper_name.startswith(("CCTV", "CETV", "CGTN")):
        return GROUP_CCTV
    if "卫视" in name:
        return GROUP_SATELLITE

    if g in ("📺 央视频道", "📺央视频道", "📺央视频道1", "央视频道"):
        return GROUP_CCTV
    if g == "💰央视付费频道":
        if any(k in name for k in ("足球", "台球", "网球", "体育")):
            return GROUP_SPORTS
        return GROUP_MOVIES
    if g in ("📡 卫视频道", "📡卫视频道", "卫视频道"):
        return GROUP_SATELLITE
    if g in ("🌏 港澳台", "🌊港·澳·台", "🌊港澳台", "港·澳·台", "港澳台"):
        return GROUP_HKTW
    if g in ("🏀 体育频道", "🏀体育频道", "体育频道"):
        return GROUP_SPORTS
    if g in ("🎬 影视剧场", "🎬 电影频道", "🎬电影频道", "🎬 影视", "电影频道", "🏛经典剧场", "🏛 经典剧场", "🎥 解说频道", "解说频道"):
        return GROUP_MOVIES
    if g in (GROUP_LOCAL, "☘️地方频道", "地方频道", "⚡ 4K超高清", "⚡ 4K高清"):
        return GROUP_LOCAL
    if g.startswith("☘️") and g.endswith("频道"):
        return GROUP_LOCAL
    for p in PROVINCES:
        if g in (f"{p}频道", f"{p} 频道"):
            return GROUP_LOCAL
    return None


def expected_cctv_token(name: str) -> Optional[str]:
    clean = name.upper().replace("-", "").replace(" ", "")
    if clean.startswith("CCTV4K"):
        return "4k"
    if clean.startswith("CCTV8K"):
        return "8k"
    if clean == "CCTV5+":
        return "5p"
    m = re.match(r"^CCTV(\d{1,2})$", clean)
    return m.group(1) if m else None


def is_url_consistent(group: str, name: str, url: str) -> bool:
    """防错台校验：过滤 URL 语义明显与目标频道冲突的错台源"""
    lu = url.lower()
    if group == GROUP_CCTV:
        if any(dom in lu for dom in LOCAL_ONLY_DOMAINS):
            return False
        exp = expected_cctv_token(name)
        m = CCTV_URL_TOKEN_RE.search(lu)
        if exp and m:
            tok = m.group(1).lower()
            if tok in ("5plus", "5+"):
                tok = "5p"
            if tok != exp:
                return False
    elif group == GROUP_SATELLITE:
        if "cztvcloud.com/" in lu and "浙江" not in name:
            return False
        # 若 URL 含明确 cctv 标识却挂在卫视下，拒绝
        if CCTV_URL_TOKEN_RE.search(lu):
            return False
    return True


def url_trust_score(group: str, name: str, url: str) -> int:
    """返回 URL 语义可信度（越小越优先）：0=官方/名称强匹配，1=常规域名，2=黑盒纯数字转发"""
    lu = url.lower()
    if group == GROUP_CCTV:
        exp = expected_cctv_token(name)
        m = CCTV_URL_TOKEN_RE.search(lu)
        if exp and m:
            tok = m.group(1).lower()
            if tok in ("5plus", "5+"):
                tok = "5p"
            if tok == exp:
                return 0
        if "gitv_live" in lu:
            return 0
    elif group == GROUP_SATELLITE:
        hints = SATELLITE_URL_HINTS.get(name, ())
        if any(h in lu for h in hints):
            return 0
    # 纯数字通道映射（如 /tsfile/live/1015_1.m3u8、/hls/19/index.m3u8）极易因上游换号串台，降权排后
    if re.search(r"/(?:tsfile/live|hls)/\d+", lu) or re.search(r"/rtp/\d+\.\d+\.\d+\.\d+", lu):
        return 2
    return 1


def infer_local_province_rank(name: str) -> int:
    if "4K" in name.upper():
        return -1
    for idx, p in enumerate(PROVINCES):
        if name.startswith(p):
            return idx
    for city, p in CITY_TO_PROVINCE.items():
        if city in name and p in PROVINCES:
            return PROVINCES.index(p)
    return 999


def channel_sort_key(item: ChannelItem, max_height: int = 0) -> Tuple:
    gp = GROUP_PRIORITY.get(item.group, 90)
    base_name = item.name.replace(" [真4K]", "")
    res_rank = -max_height
    if item.group == GROUP_CCTV:
        # CCTV4K 放央视频道第 1 位，CCTV8K 第 2 位，接着 CCTV-1..17 / CCTV-5+ / CETV / CGTN
        if base_name == "CCTV4K":
            return (gp, 0, 0, 0, base_name)
        if base_name == "CCTV8K":
            return (gp, 1, 0, 0, base_name)
        m = re.match(r"^CCTV-(\d+)(\+?)$", base_name, re.I)
        if m:
            return (gp, 2, int(m.group(1)), 1 if m.group(2) else 0, base_name)
        m2 = re.match(r"^CETV-(\d+)$", base_name, re.I)
        if m2:
            return (gp, 3, int(m2.group(1)), 0, base_name)
        return (gp, 4, 0, 0, base_name)
    if item.group == GROUP_SATELLITE:
        return (gp, res_rank, SATELLITE_RANK.get(base_name, 999), 0, base_name)
    if item.group == GROUP_LOCAL:
        return (gp, res_rank, infer_local_province_rank(base_name), 0, base_name)
    return (gp, res_rank, 0, 0, base_name)


def load_all_sources(include_online: bool = True) -> Tuple[Dict[Tuple[str, str], ChannelItem], List[Tuple[str, str, str, List[str]]], List[Dict]]:
    domestic: Dict[Tuple[str, str], ChannelItem] = {}
    international: List[Tuple[str, str, str, List[str]]] = []

    def add_domestic(raw_group: str, raw_name: str, logo: str, urls: List[str]):
        g = normalize_domestic_group(raw_group, raw_name)
        if g is None:
            return
        name = normalize_channel_name(raw_name)
        key = (g, name)
        valid_urls = [u.strip() for u in urls if u.strip() and is_url_consistent(g, name, u.strip())]
        if not valid_urls:
            return
        if key not in domestic:
            domestic[key] = ChannelItem(group=g, name=name, logo=logo, urls=[])
        item = domestic[key]
        if not item.logo and logo:
            item.logo = logo
        for u in valid_urls:
            if u not in item.urls:
                item.urls.append(u)

    def parse_text(text: str, collect_intl: bool = False):
        stripped = text.lstrip()
        if not stripped:
            return
        if stripped.startswith("#"):
            cur_group = cur_name = cur_logo = ""
            cur_urls: List[str] = []

            def flush():
                nonlocal cur_urls
                if cur_name and cur_urls:
                    if is_international_group(cur_group):
                        if collect_intl:
                            international.append((cur_group, cur_name, cur_logo, list(cur_urls)))
                    else:
                        add_domestic(cur_group, cur_name, cur_logo, cur_urls)
                cur_urls = []

            for line in stripped.splitlines():
                s = line.strip()
                if not s:
                    continue
                if s.startswith("#EXTINF"):
                    flush()
                    mg = re.search(r'group-title="([^"]+)"', s)
                    ml = re.search(r'tvg-logo="([^"]+)"', s)
                    cur_group = mg.group(1).strip() if mg else ""
                    cur_logo = ml.group(1).strip() if ml else ""
                    cur_name = s.rsplit(",", 1)[-1].strip()
                elif not s.startswith("#"):
                    cur_urls.append(s)
            flush()
        else:
            cur_group = ""
            for line in stripped.splitlines():
                s = line.strip()
                if not s:
                    continue
                if "#genre#" in s:
                    cur_group = s.split(",", 1)[0].strip()
                elif "," in s:
                    name, rest = s.split(",", 1)
                    urls = [u.strip() for u in rest.split("#") if u.strip()]
                    add_domestic(cur_group, name.strip(), "", urls)

    # 1. 本地归档源
    for path, intl_flag in (
        (ARCHIVE_DIR / "channels.orig.m3u", True),
        (ARCHIVE_DIR / "sources.orig.txt", False),
        (ARCHIVE_DIR / "mobile.txt", False),
    ):
        if path.exists():
            parse_text(path.read_text(encoding="utf-8", errors="ignore"), collect_intl=intl_flag)

    # 2. 在线聚合源（测活并同步补强国内最新真直播候选流）
    online_results = []
    if include_online:
        for name, url in ONLINE_SOURCE_CANDIDATES:
            t0 = time.monotonic()
            try:
                st, _, _, data = http_fetch(url, max_bytes=4 * 1024 * 1024, timeout=10.0)
                ms = int((time.monotonic() - t0) * 1000)
                txt = data.decode("utf-8", errors="ignore")
                ok = 200 <= st < 300 and len(data) > 500 and ("#EXTM3U" in txt[:256] or "#genre#" in txt[:4096])
                online_results.append({"name": name, "url": url, "ok": ok, "status": st, "latency_ms": ms, "bytes": len(data)})
                if ok:
                    parse_text(txt, collect_intl=False)
            except Exception as e:
                online_results.append({"name": name, "url": url, "ok": False, "error": str(e)})

    return domestic, international, online_results


def write_m3u(path: Path, items: List[Tuple[ChannelItem, List[Dict]]]) -> None:
    lines = ['#EXTM3U x-tvg-url="https://cdn.jsdelivr.net/gh/fanmingming/live@main/e.xml"']
    for idx, (ch, url_infos) in enumerate(items, start=1):
        logo_attr = f' tvg-logo="{ch.logo}"' if ch.logo else ""
        lines.append(
            f'#EXTINF:-1 tvg-id="{ch.name}" tvg-name="{ch.name}"{logo_attr} tvg-chno="{idx}" group-title="{ch.group}",{ch.name}'
        )
        for info in url_infos:
            lines.append(info["url"])
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")


def main() -> None:
    print("[1/5] 正在汇总本地归档 + 最新在线聚合源（自动执行 URL 语义防错台）...", flush=True)
    domestic, international, online_results = load_all_sources(include_online=True)
    for r in online_results:
        tag = "OK" if r["ok"] else "FAIL"
        print(f"      在线源 [{tag}] {r['name']} ({r.get('bytes', 0)//1024}KB)", flush=True)

    all_urls = sorted({u for ch in domestic.values() for u in ch.urls})
    print(f"      国内候选频道: {len(domestic)} 个，去重流 URL: {len(all_urls)} 条", flush=True)

    print(f"[2/5] 第一轮并发测活 + 真实分辨率探测 + 拒绝 VOD/ENDLIST（并发={MAX_WORKERS}）...", flush=True)
    t0 = time.monotonic()
    url_results: Dict[str, Dict] = {}
    done = ok_cnt = hd_cnt = vod_cnt = 0

    with concurrent.futures.ThreadPoolExecutor(max_workers=MAX_WORKERS) as pool:
        futs = {pool.submit(probe_stream, u): u for u in all_urls}
        for fut in concurrent.futures.as_completed(futs):
            u = futs[fut]
            r = fut.result()
            url_results[u] = r
            done += 1
            if r["ok"]:
                ok_cnt += 1
                if r["height"] >= MIN_HEIGHT_1080P or r["width"] >= MIN_WIDTH_1080P:
                    hd_cnt += 1
            elif r["error"] in ("vod_endlist", "blocked_fake_host"):
                vod_cnt += 1
            if done % 300 == 0 or done == len(all_urls):
                print(
                    f"      进度 {done}/{len(all_urls)} ({time.monotonic()-t0:.1f}s) | 可用: {ok_cnt} | >=1080p: {hd_cnt} | 已拒VOD假流: {vod_cnt}",
                    flush=True,
                )

    # 第三步：对所有 >=1080p 的 HLS 流等待 12 秒做二次滚动验证，彻底淘汰停播僵死流
    hd_hls_urls = [
        u for u, r in url_results.items()
        if r["ok"] and r["is_hls"] and (r["height"] >= MIN_HEIGHT_1080P or r["width"] >= MIN_WIDTH_1080P)
    ]
    print(f"[3/5] 等待 {int(ROLLING_WAIT_SEC)} 秒后复检 {len(hd_hls_urls)} 条高清 HLS 流的实时滚动性...", flush=True)
    time.sleep(ROLLING_WAIT_SEC)

    rolling_ok: Set[str] = set()
    frozen_cnt = 0
    with concurrent.futures.ThreadPoolExecutor(max_workers=MAX_WORKERS) as pool:
        futs = {pool.submit(verify_hls_rolling, url_results[u]): u for u in hd_hls_urls}
        for fut in concurrent.futures.as_completed(futs):
            u = futs[fut]
            if fut.result():
                rolling_ok.add(u)
            else:
                frozen_cnt += 1
                url_results[u]["ok"] = False
                url_results[u]["error"] = "frozen_hls"

    print(f"      滚动验证完成：真直播通过 {len(rolling_ok)} 条，淘汰僵死停播流 {frozen_cnt} 条", flush=True)

    # 第四步：跨频道重定向 & 首片内容碰撞检测（揪出多台指向同一假流的代理）
    print("[4/5] 执行跨频道流碰撞检测（剔除共享同一假视频的错台代理）...", flush=True)
    final_url_channels: Dict[str, Set[str]] = collections.defaultdict(set)
    content_fp_channels: Dict[str, Set[str]] = collections.defaultdict(set)
    for ch in domestic.values():
        base_n = ch.name.replace(" [真4K]", "").replace("4K", "")
        for u in ch.urls:
            r = url_results.get(u)
            if not r or not r["ok"] or not (r["height"] >= MIN_HEIGHT_1080P or r["width"] >= MIN_WIDTH_1080P):
                continue
            final_url_channels[r["final_url"]].add(base_n)
            if r["content_fp"]:
                content_fp_channels[r["content_fp"]].add(base_n)

    collided_urls: Set[str] = set()
    for u, r in url_results.items():
        if not r["ok"]:
            continue
        if len(final_url_channels.get(r["final_url"], set())) >= 3:
            collided_urls.add(u)
            r["ok"] = False
            r["error"] = "multi_channel_same_final_url"
        elif r["content_fp"] and len(content_fp_channels.get(r["content_fp"], set())) >= 3:
            collided_urls.add(u)
            r["ok"] = False
            r["error"] = "multi_channel_same_content"
    print(f"      跨频道碰撞剔除: {len(collided_urls)} 条", flush=True)

    # 第五步：按 6 大组（央视频道首位 + CCTV4K 置顶）生成高可信、真直播 >=1080p 列表
    print("[5/5] 生成最终 6 大组真直播 >=1080p 列表与维护目录...", flush=True)
    by_name: Dict[str, Tuple[ChannelItem, List[Dict]]] = {}
    backup_domestic: List[Tuple[ChannelItem, List[Dict]]] = []

    for ch in sorted(domestic.values(), key=channel_sort_key):
        ok_all = [url_results[u] for u in ch.urls if url_results.get(u, {}).get("ok")]
        if not ok_all:
            continue
        hd_list = [r for r in ok_all if r["height"] >= MIN_HEIGHT_1080P or r["width"] >= MIN_WIDTH_1080P]
        other_list = [r for r in ok_all if not (r["height"] >= MIN_HEIGHT_1080P or r["width"] >= MIN_WIDTH_1080P)]

        # 排序：真4K优先 -> URL语义自证可信度优先 -> 分辨率降序 -> 延迟升序
        hd_list.sort(
            key=lambda r: (
                0 if (r["height"] >= 2160 or r["width"] >= 3840) else 1,
                url_trust_score(ch.group, ch.name, r["url"]),
                -r["height"],
                -r["width"],
                r["latency_ms"],
            )
        )
        other_list.sort(key=lambda r: (-r["height"], r["latency_ms"]))

        if hd_list:
            # 央视/热门台若有语义自证匹配源(score==0)，剔除易串台的黑盒数字转发源(score==2)以防回退串台
            trusted = [r for r in hd_list if url_trust_score(ch.group, ch.name, r["url"]) < 2]
            selected = (trusted if (ch.group == GROUP_CCTV and trusted) else hd_list)[:MAX_URLS_PER_CHANNEL]
            item = ChannelItem(group=ch.group, name=ch.name, logo=ch.logo, urls=[r["url"] for r in selected])

            base_key = ch.name
            if base_key not in by_name:
                by_name[base_key] = (item, selected)
            else:
                bch, binfos = by_name[base_key]
                seen_u = {x["url"] for x in binfos}
                for r in selected:
                    if r["url"] not in seen_u and len(binfos) < MAX_URLS_PER_CHANNEL:
                        binfos.append(r)
                        seen_u.add(r["url"])

            extra = [r for r in hd_list if r not in selected] + other_list
            if extra:
                backup_domestic.append((ch, extra[:MAX_URLS_PER_CHANNEL]))
        elif other_list:
            backup_domestic.append((ch, other_list[:MAX_URLS_PER_CHANNEL]))

    final_channels = sorted(
        by_name.values(),
        key=lambda pair: channel_sort_key(
            pair[0],
            max((r.get("height", 0) for r in pair[1]), default=0),
        ),
    )
    write_m3u(RAW_DIR / "channels.txt", final_channels)

    # 写入可用在线订阅源清单
    src_lines = ["# ETV 备用在线订阅源清单（可在设置 -> 节目源中手动切换）"]
    for r in online_results:
        if r["ok"]:
            src_lines.append(r["url"])
    (RAW_DIR / "sources.txt").write_text("\n".join(src_lines) + "\n", encoding="utf-8")

    # 写入备用维护源
    write_m3u(SOURCES_DIR / "backup_domestic_other.m3u", backup_domestic)
    intl_lines = ["#EXTM3U"]
    for g, name, logo, urls in international:
        logo_attr = f' tvg-logo="{logo}"' if logo else ""
        intl_lines.append(f'#EXTINF:-1 tvg-name="{name}"{logo_attr} group-title="{g}",{name}')
        intl_lines.extend(urls)
    (SOURCES_DIR / "backup_international.m3u").write_text("\n".join(intl_lines) + "\n", encoding="utf-8")

    gc = collections.OrderedDict()
    for ch, _ in final_channels:
        gc[ch.group] = gc.get(ch.group, 0) + 1

    report = {
        "generated_at": time.strftime("%Y-%m-%d %H:%M:%S"),
        "total_domestic_urls_tested": len(all_urls),
        "rejected_vod_or_fake_host": vod_cnt,
        "rejected_frozen_hls": frozen_cnt,
        "rejected_cross_channel_collision": len(collided_urls),
        "default_playlist_channels": len(final_channels),
        "default_playlist_urls": sum(len(u) for _, u in final_channels),
        "backup_domestic_channels": len(backup_domestic),
        "backup_international_channels": len(international),
        "online_sources": online_results,
        "group_counts": dict(gc),
    }
    (SOURCES_DIR / "report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")

    print("\n================ 最终纯净真直播 >=1080p 汇总 ================")
    print(f"测试国内去重流 : {len(all_urls)} 条")
    print(f"剔除假流/VOD   : {vod_cnt} 条")
    print(f"剔除僵死停播流 : {frozen_cnt} 条")
    print(f"剔除碰撞串台流 : {len(collided_urls)} 条")
    print(f"最终默认播放表 : {len(final_channels)} 台 / {report['default_playlist_urls']} 条真直播高清流 / {len(gc)} 大组")
    for idx, (g, c) in enumerate(gc.items(), 1):
        print(f"  {idx}. {g}: {c} 台")

    print("\n--- 📺 央视频道全清单核查 ---")
    for ch, infos in final_channels:
        if ch.group == GROUP_CCTV:
            print(f"  {ch.name:12s} ({len(infos)}条) 优选首流 -> {infos[0]['url']}")


if __name__ == "__main__":
    main()
