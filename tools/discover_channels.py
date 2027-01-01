#!/usr/bin/env python3
"""
Automatic daily discovery of net-new Arabic religious YouTube channels.

Strict guarantees:
- Hard quota cap: 9,000 / 10,000 YouTube Data API v3 units per day (500 in --dry-run).
- Immediately halts on HTTP 403 / quotaExceeded without retry loops.
- 3-layer deduplication: loads ALL existing channel IDs from app/src/main/assets/*
  (JSON + aq1.txt + removed_*.txt) and data/channels_delta.json BEFORE verification.
- Never modifies or deletes existing asset JSON files; only appends atomically to
  data/channels_delta.json (temp file + os.replace).
- Outputs records matching the exact schema of channels_arab_batch_9.json so
  ChannelFileParser.kt parses them without any changes.
"""

from __future__ import annotations

import argparse
import datetime as dt
import json
import os
import re
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from collections import Counter
from pathlib import Path
from typing import Any

# ---------------------------------------------------------------------------
# Paths & Constants
# ---------------------------------------------------------------------------
REPO_ROOT = Path(__file__).resolve().parent.parent
ASSETS_DIR = REPO_ROOT / "app" / "src" / "main" / "assets"
DATA_DIR = REPO_ROOT / "data"
DELTA_PATH = DATA_DIR / "channels_delta.json"
STATE_PATH = DATA_DIR / "discovery_state.json"
LOG_PATH = DATA_DIR / "last_run_log.json"

API_BASE = "https://www.googleapis.com/youtube/v3"

# YouTube Data API v3 costs
COST_SEARCH = 100
COST_CHANNELS = 1       # up to 50 channel IDs per call
COST_PLAYLIST_ITEMS = 1 # up to 50 video items per call

# Hard quota limits (NEVER exceeded)
DAILY_HARD_LIMIT = 9_000
MAX_SEARCHES_DAILY = 80         # 80 * 100 = 8,000 units max -> leaves >= 1,000 units for verification
DRY_RUN_HARD_LIMIT = 500
MAX_SEARCHES_DRY_RUN = 4        # 4 * 100 = 400 units max -> leaves >= 100 units for verification

CID_RE = re.compile(r"^UC[a-zA-Z0-9_-]{20,26}$")
ARABIC_CHAR_RE = re.compile(r"[\u0600-\u06FF]")
LATIN_CHAR_RE = re.compile(r"[A-Za-z]")
# Urdu/Persian-specific letters not used in Standard Arabic
URDU_FA_RE = re.compile(r"[\u0679\u0688\u0691\u06BA\u06D2\u06AF\u067E\u0686\u0698]")

KEYWORDS: list[str] = [
    "قرآن",
    "تلاوة",
    "تفسير",
    "فقه",
    "دعوة",
    "خطبة",
    "السيرة النبوية",
    "أذكار",
    "رقية شرعية",
    "تجويد",
    "حديث",
    "فتاوى",
    "دروس إسلامية",
    "محاضرة إسلامية",
    "تحفيظ القرآن",
    "عقيدة",
    "سورة",
    "خطبة الجمعة",
    "الحديث الشريف",
    "دعاء مستجاب",
    "صحيح البخاري",
    "مواعظ دينية",
]

REGION_CODES: list[str] = [
    "MA", "SA", "EG", "DZ", "TN", "IQ", "JO", "KW", "AE", "QA",
    "LY", "SD", "YE", "OM", "PS", "SY", "LB", "MR", "BH",
]

COUNTRY_MAP: dict[str, str] = {
    "MA": "Morocco",
    "SA": "Saudi Arabia",
    "EG": "Egypt",
    "DZ": "Algeria",
    "TN": "Tunisia",
    "IQ": "Iraq",
    "JO": "Jordan",
    "KW": "Kuwait",
    "AE": "United Arab Emirates",
    "QA": "Qatar",
    "LY": "Libya",
    "SD": "Sudan",
    "YE": "Yemen",
    "OM": "Oman",
    "PS": "Palestine",
    "SY": "Syria",
    "LB": "Lebanon",
    "MR": "Mauritania",
    "BH": "Bahrain",
}

# Active bundled asset files loaded into the app + removed exclusion lists
REMOVED_FILES = [
    "removed_pakistani_ids.txt",
    "removed_non_religious_ids.txt",
    "removed_non_religious_2731_ids.txt",
]


# ---------------------------------------------------------------------------
# Normalization & Classification Rules
# ---------------------------------------------------------------------------
def norm_ar(text: str) -> str:
    s = text.lower()
    # Strip Arabic diacritics (tashkeel) and tatweel
    s = re.sub(r"[\u0610-\u061A\u064B-\u065F\u0670\u06D6-\u06ED\u0640]", "", s)
    s = re.sub(r"[أإآٱ]", "ا", s)
    s = s.replace("ى", "ي").replace("ة", "ه")
    return s


RELIGIOUS_VIDEO_RE = re.compile(
    r"(?:ال)?قران(?:ي|يه)?|تلاو[هة]|تلاوات|ترتيل|مصحف|ختم[هة]\s+(?:القران|كامله)|"
    r"سوره\s+\S+|ايه\s+(?:من|\d|الكرسي)|ايات\s+(?:من|القران|قران|خاشع|مبكي)|"
    r"قاري|القاري|تجويد|تحفيظ\s+القران|فجري[هة]|"
    r"تفسير\s+(?:سوره|ايه|القران|جزء)|تدبر\s+(?:القران|ايات|سوره)|"
    r"اذكار|الاذكار|استغفر|الاستغفار|تسبيح|سبحان\s+الله|الحمد\s+لله|الله\s+اكبر|لا\s+اله\s+الا\s+الله|"
    r"ادعيه|الادعيه|دعاء\s+(?:الصباح|المساء|النوم|الرزق|الشفاء|الفرج|مستجاب|قصير|جميل|خاشع|مبكي|تيسير|الهم|الكرب|الميت|الصالح|السفر|الوالدين|المريض|التحصين|الوضوء|الاستخاره|عرفه|رمضان|الجمعه|المطر|يوم|ليله)|"
    r"#دعاء(?:\s|$|#)|"
    r"حديث\s+(?:نبوي|شريف|قدسي)|احاديث|صحيح\s+(?:البخاري|مسلم)|السنه\s+النبوي|سنه\s+نبوي|"
    r"السيره\s+النبوي|سيره\s+(?:النبي|الرسول|الصحابه)|غزوه|الصحابه|رسول\s+الله|النبي\s+محمد|صلي\s+الله\s+عليه|صلوا\s+علي|اللهم\s+صل|"
    r"فقه|الفقه|فتوي|فتاوي|حلال|حرام|احكام\s+(?:الصلاه|الصيام|الزكاه|الحج|الوضوء|التجويد|الطهاره|الطلاق|الزواج|الميراث)|"
    r"عقيده|العقيده|توحيد|التوحيد|الشرك|البدعه|اركان\s+(?:الاسلام|الايمان)|"
    r"رقيه\s+شرعي|الرقيه\s+الشرعي|الرقيه|"
    r"خطبه\s+الجمعه|خطب\s+(?:الجمعه|ديني|اسلام)|منبر|موعظه|مواعظ|درس\s+ديني|دروس\s+(?:ديني|اسلام|علمي)|محاضره\s+(?:ديني|اسلام)|محاضرات\s+(?:ديني|اسلام)|"
    r"اذان|الاذان|صلاه\s+(?:الفجر|الظهر|العصر|المغرب|العشاء|الجمعه|الوتر|التراويح|الاستخاره|الضحي|قيام)|"
    r"قيام\s+الليل|التراويح|العمره|مناسك\s+الحج|الزكاه|صدقه\s+جاريه|توبه|التوبه|الجنه|النار|القبر|يوم\s+القيامه|حسن\s+الخاتمه|"
    r"بذكر\s+الله|تطمئن\s+القلوب|اناشيد\s+(?:اسلام|ديني)|مقاطع\s+ديني|دعوي|دعوه|الاسلام|المسلمين|ديننا|"
    r"اللهم\s+(?:اغفر|ارحم|اهد|اشف|ارزق|بارك|يسر|فرج|اني|اعني|تقبل|اجعل|وفق|احفظ|اصلح)|"
    r"قصص\s+(?:الانبياء|القران|الصحابه)|تؤجر\s+عليه|اكتب\s+شي\s+تؤجر|انشر\s+الخير|"
    r"الشيخ\s+(?:الشعراوي|العفاسي|السديس|الشريم|المعيقلي|الحصري|المنشاوي|عبد\s*الباسط|الطبلاوي|الدوسري|القطامي|العريفي|الحويني|الالباني|ابن\s+باز|ابن\s+عثيمين|عثمان\s+الخميس|بدر\s+المشاري|سمير\s+مصطفي|محمد\s+حسان|يعقوب|كشك|القرني|النابلسي|فريد\s+الانصاري|سعد\s+العتيق|صالح\s+الفوزان|الشنقيطي|سعيد\s+الكملي|رعد\s+الكردي|هزاع\s+البلوشي|ادريس\s+ابكر|منصور\s+السالمي|اسلام\s+صبحي|عبدالرحمن\s+مسعد|شريف\s+مصطفي)"
)

NON_RELIGIOUS_EXCLUDE_RE = re.compile(
    r"فري\s+فاير|free\s*fire|ببجي|pubg|ماين\s*كرافت|minecraft|قراند|grand|gta|فيفا|fifa|روبلوكس|roblox|"
    r"موسيقي|اغنيه|اغاني|كليب|مهرجان|رقص|عزف|music|song|"
    r"طبخ|وصفه|طريقه\s+عمل|مكياج|روتين|تحدي|مقلب|فلوج|vlog|كيك|حلويات|معجنات|"
    r"تفسير\s+(?:الاحلام|حلم|منام|رؤي|الحلم)|برجك|الابراج|تاروت|فنجان|جلب\s+الحبيب|"
    r"انجيل|يسوع|المسيح|كنيسه|ترنيمه|تراتيل|ترانيم|صليب|العذراء|القداس|bible|jesus|christ|church|gospel|christian|"
    r"لطميه|لطميات|الرادود|حسينيه|مواكب|كربلاء|عاشوراء|باسم\s+الكربلائي|مجلس\s+حسيني|زياره\s+عاشوراء|السيستاني|مقتدي\s+الصدر|ياسر\s+الحبيب|"
    r"\b(?:dzikir|zikir|pembuka|rezeki|penenang|sholawat|ustadz|ceramah|kajian|tausiyah|pengajian|namaz|suresi|duasi|ayet|kuran|hadis|urdu|hindi|bengali|bangla|somali)\b"
)

SUBCATEGORY_RULES: list[tuple[str, re.Pattern[str]]] = [
    ("تحفيظ وتجويد", re.compile(r"تحفيظ|تجويد|مخارج\s+الحروف|احكام\s+النون|احكام\s+التلاوه|نور\s+البيان|القاعده\s+النورانيه|حفظ\s+القران")),
    ("تفسير القرآن", re.compile(r"تفسير\s+(?:القران|سوره|ايه|جزء)|تدبر\s+(?:القران|ايات|سوره)|معاني\s+(?:القران|كلمات\s+القران)|خواطر\s+الشعراوي|الشعراوي")),
    ("تلاوة القرآن", re.compile(r"تلاو[هة]|تلاوات|ترتيل|مصحف|ختم[هة]|القاري|قاري|سوره\s+\S+|قران\s+كريم|القران\s+الكريم|فجري[هة]")),
    ("دعاء وأذكار ورقية", re.compile(r"رقيه|الرقيه|اذكار|الاذكار|دعاء|ادعيه|استغفر|الاستغفار|تسبيح|التحصين")),
    ("خطب الجمعة", re.compile(r"خطبه\s+الجمعه|خطب\s+الجمعه|خطبه|خطب\s+ديني|منبر")),
    ("الحديث والسنة", re.compile(r"حديث|احاديث|صحيح\s+البخاري|صحيح\s+مسلم|رياض\s+الصالحين|السنه\s+النبوي|شرح\s+الاربعين")),
    ("السيرة النبوية", re.compile(r"السيره|سيره\s+(?:النبي|الرسول|الصحابه)|غزوه|الصحابه|قصص\s+الانبياء|السيرة")),
    ("الفقه والفتاوى", re.compile(r"فقه|فتوي|فتاوي|احكام\s+(?:الصلاه|الصيام|الزكاه|الحج|الوضوء|الطهاره|الطلاق|الزواج|الميراث)|المعاملات|اسال\s+الشيخ")),
    ("العقيدة", re.compile(r"عقيده|العقيده|توحيد|التوحيد|الشرك|البدعه|اركان\s+(?:الاسلام|الايمان)|اهل\s+السنه|اصول\s+الدين")),
    ("دروس ومحاضرات دينية", re.compile(r"دروس|درس\s+ديني|محاضره|محاضرات|موعظه|مواعظ|دعوه|دعوي|اسلامي")),
]


def assign_subcategory(combined_text: str) -> str:
    nt = norm_ar(combined_text)
    for label, pattern in SUBCATEGORY_RULES:
        if pattern.search(nt):
            return label
    return "دروس ومحاضرات دينية"


def is_predominantly_arabic(text: str) -> bool:
    ar = len(ARABIC_CHAR_RE.findall(text))
    lat = len(LATIN_CHAR_RE.findall(text))
    if ar == 0:
        return False
    return ar >= lat


# ---------------------------------------------------------------------------
# Quota Guard & Error Handling
# ---------------------------------------------------------------------------
class QuotaExhaustedError(RuntimeError):
    """Raised immediately on local quota cap hit or API 403/quotaExceeded."""


class QuotaTracker:
    def __init__(self, limit: int, max_searches: int) -> None:
        self.limit = limit
        self.max_searches = max_searches
        self.used = 0
        self.search_calls = 0
        self.channel_calls = 0
        self.playlist_calls = 0
        self.stopped_reason: str | None = None

    @property
    def remaining(self) -> int:
        return max(0, self.limit - self.used)

    def can_spend(self, cost: int, is_search: bool = False) -> bool:
        if self.stopped_reason is not None:
            return False
        if is_search and self.search_calls >= self.max_searches:
            return False
        return (self.used + cost) <= self.limit

    def record(self, cost: int, kind: str) -> None:
        if (self.used + cost) > self.limit:
            self.stopped_reason = f"local_hard_limit_{self.limit}"
            raise QuotaExhaustedError(self.stopped_reason)
        self.used += cost
        if kind == "search":
            self.search_calls += 1
        elif kind == "channels":
            self.channel_calls += 1
        elif kind == "playlist":
            self.playlist_calls += 1


# ---------------------------------------------------------------------------
# Atomic File I/O & Existing Channel Loading (Layer 1 Dedup)
# ---------------------------------------------------------------------------
def atomic_write_json(path: Path, data: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=f".{path.name}.", suffix=".tmp", dir=str(path.parent))
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as tmp_file:
            json.dump(data, tmp_file, ensure_ascii=False, indent=2)
            tmp_file.flush()
            os.fsync(tmp_file.fileno())
        os.replace(tmp_name, path)
    except Exception:
        try:
            os.unlink(tmp_name)
        except OSError:
            pass
        raise


def load_json_safe(path: Path, default: Any) -> Any:
    if not path.exists():
        return default
    with path.open("r", encoding="utf-8-sig") as f:
        return json.load(f)


def load_existing_channel_ids() -> tuple[set[str], dict[str, int]]:
    """Load every channel ID from ALL app JSON/txt asset files, removed lists, and existing delta."""
    existing: set[str] = set()
    counts: dict[str, int] = {}

    if ASSETS_DIR.exists():
        # All JSON files inside app/src/main/assets/
        for json_file in sorted(ASSETS_DIR.glob("*.json")):
            file_ids = 0
            try:
                data = load_json_safe(json_file, [])
                items = data if isinstance(data, list) else data.get("channels", [])
                for item in items:
                    if isinstance(item, dict):
                        cid = str(
                            item.get("id")
                            or item.get("channelId")
                            or item.get("channel_id")
                            or ""
                        ).strip()
                        if CID_RE.match(cid):
                            existing.add(cid)
                            file_ids += 1
            except Exception as exc:
                print(f"[WARN] Could not read {json_file.name}: {exc}", file=sys.stderr)
            counts[json_file.name] = file_ids

        # aq1.txt semicolon-delimited channel list
        aq1 = ASSETS_DIR / "aq1.txt"
        if aq1.exists():
            aq_ids = 0
            with aq1.open("r", encoding="utf-8-sig") as f:
                for line in f:
                    line = line.strip()
                    if not line or line.startswith("channelCountry;"):
                        continue
                    parts = line.split(";")
                    if len(parts) >= 2 and CID_RE.match(parts[1].strip()):
                        existing.add(parts[1].strip())
                        aq_ids += 1
            counts["aq1.txt"] = aq_ids

        # Exclusion lists of previously removed channels
        for rem_name in REMOVED_FILES:
            rem_path = ASSETS_DIR / rem_name
            if rem_path.exists():
                rem_ids = 0
                with rem_path.open("r", encoding="utf-8-sig") as f:
                    for line in f:
                        cid = line.strip()
                        if CID_RE.match(cid):
                            existing.add(cid)
                            rem_ids += 1
                counts[rem_name] = rem_ids

    # Previously discovered delta channels
    delta_data = load_json_safe(DELTA_PATH, [])
    delta_ids = 0
    if isinstance(delta_data, list):
        for item in delta_data:
            if isinstance(item, dict):
                cid = str(item.get("id") or "").strip()
                if CID_RE.match(cid):
                    existing.add(cid)
                    delta_ids += 1
    counts["data/channels_delta.json"] = delta_ids

    return existing, counts


def load_state() -> dict[str, Any]:
    default_state = {
        "keyword_index": 0,
        "country_index": 0,
        "last_run_date": None,
        "runs_count": 0,
        "total_discovered_lifetime": 0,
        "last_run_summary": {},
    }
    raw = load_json_safe(STATE_PATH, default_state)
    if not isinstance(raw, dict):
        return default_state
    for k, v in default_state.items():
        raw.setdefault(k, v)
    return raw


# ---------------------------------------------------------------------------
# YouTube Data API Client with Hard Stop on 403 / quotaExceeded
# ---------------------------------------------------------------------------
def yt_api_get(
    endpoint: str,
    params: dict[str, Any],
    api_key: str,
    quota: QuotaTracker,
    cost: int,
    kind: str,
) -> dict[str, Any]:
    if not quota.can_spend(cost, is_search=(kind == "search")):
        quota.stopped_reason = quota.stopped_reason or f"budget_guard_{quota.limit}"
        raise QuotaExhaustedError(quota.stopped_reason)

    full_params = dict(params)
    full_params["key"] = api_key
    url = f"{API_BASE}/{endpoint}?{urllib.parse.urlencode(full_params)}"

    # Charge quota before making request so even failed server-side calls are conservatively accounted for
    quota.record(cost, kind)

    max_retries = 2
    for attempt in range(max_retries + 1):
        req = urllib.request.Request(url, headers={"Accept": "application/json", "User-Agent": "YTMonitorDiscovery/1.0"})
        try:
            with urllib.request.urlopen(req, timeout=20) as resp:
                return json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as exc:
            body_text = ""
            try:
                body_text = exc.read().decode("utf-8", errors="ignore")
            except Exception:
                pass
            # Immediate hard stop on HTTP 403 or quota/limit errors (NO retry loop!)
            if exc.code == 403 or any(
                tok in body_text for tok in ("quotaExceeded", "dailyLimitExceeded", "keyInvalid", "accessNotConfigured")
            ):
                quota.stopped_reason = f"http_{exc.code}_quota_or_auth"
                raise QuotaExhaustedError(f"YouTube API HTTP {exc.code}: {body_text[:240]}") from exc
            if exc.code in (429, 500, 502, 503, 504) and attempt < max_retries:
                time.sleep(1.5 * (attempt + 1))
                continue
            raise RuntimeError(f"YouTube API HTTP {exc.code} on {endpoint}: {body_text[:240]}") from exc
        except (urllib.error.URLError, TimeoutError, OSError) as exc:
            if attempt < max_retries:
                time.sleep(1.5 * (attempt + 1))
                continue
            raise RuntimeError(f"Network error on {endpoint}: {exc}") from exc

    raise RuntimeError(f"Exhausted retries on {endpoint}")


def parse_iso_utc(raw: str | None) -> dt.datetime | None:
    if not raw:
        return None
    s = raw.strip()
    try:
        if s.endswith("Z"):
            s = s[:-1] + "+00:00"
        parsed = dt.datetime.fromisoformat(s)
        if parsed.tzinfo is None:
            parsed = parsed.replace(tzinfo=dt.timezone.utc)
        return parsed.astimezone(dt.timezone.utc)
    except ValueError:
        return None


# ---------------------------------------------------------------------------
# Verification & Schema Builder
# ---------------------------------------------------------------------------
def build_tier_metadata(uploads_last_30d: int, days_since_last: float | None) -> tuple[int, str, str]:
    """Matches exact tier/activityClass/checkSchedule rules in channels_arab_batch_8/9.json."""
    if uploads_last_30d >= 4 or (days_since_last is not None and days_since_last <= 7.0):
        return 3, "excellent", "daily"
    if uploads_last_30d >= 1 or (days_since_last is not None and days_since_last <= 30.0):
        return 4, "normal", "every_3_days"
    return 5, "inactive", "weekly"


def verify_and_build_record(
    ch_item: dict[str, Any],
    uploads_items: list[dict[str, Any]],
    source_query: str,
    now_utc: dt.datetime,
) -> tuple[dict[str, Any] | None, str | None]:
    cid = str(ch_item.get("id") or "").strip()
    if not CID_RE.match(cid):
        return None, "invalid_id"

    snippet = ch_item.get("snippet") or {}
    stats = ch_item.get("statistics") or {}
    name = re.sub(r"\s+", " ", str(snippet.get("title") or "")).strip()
    if not name:
        return None, "missing_name"

    if stats.get("hiddenSubscriberCount") is False:
        subs: int | None = int(stats["subscriberCount"]) if stats.get("subscriberCount") is not None else None
    else:
        subs = None

    video_count = int(stats["videoCount"]) if stats.get("videoCount") is not None else 0
    if video_count <= 0:
        return None, "no_videos"

    if URDU_FA_RE.search(name):
        return None, "urdu_persian_channel_name"

    ch_desc = str(snippet.get("description") or "")
    if NON_RELIGIOUS_EXCLUDE_RE.search(norm_ar(name)):
        return None, "excluded_channel_title"

    if not uploads_items:
        return None, "empty_uploads_playlist"

    # Score recent upload titles
    titles: list[str] = []
    latest_pub: dt.datetime | None = None
    uploads_30d = 0
    thirty_days_ago = now_utc - dt.timedelta(days=30)

    for pl_item in uploads_items:
        ps = pl_item.get("snippet") or {}
        t = re.sub(r"\s+", " ", str(ps.get("title") or "")).strip()
        if not t or t.lower() in ("deleted video", "private video"):
            continue
        titles.append(t)
        pub_dt = parse_iso_utc(ps.get("publishedAt"))
        if pub_dt is not None:
            if latest_pub is None or pub_dt > latest_pub:
                latest_pub = pub_dt
            if pub_dt >= thirty_days_ago:
                uploads_30d += 1

    if len(titles) < 2:
        return None, "too_few_public_videos"

    # Check recency (reject dormant channels inactive for > 180 days)
    days_since_last: float | None = None
    if latest_pub is not None:
        days_since_last = round(max(0.0, (now_utc - latest_pub).total_seconds() / 86_400.0), 1)
        if days_since_last > 180.0:
            return None, "inactive_over_180d"
    else:
        return None, "missing_upload_date"

    ar_titles = 0
    rel_titles = 0
    bad_titles = 0
    for t in titles:
        nt = norm_ar(t)
        if URDU_FA_RE.search(t):
            bad_titles += 1
            continue
        if NON_RELIGIOUS_EXCLUDE_RE.search(nt):
            bad_titles += 1
            continue
        if is_predominantly_arabic(t):
            ar_titles += 1
        if RELIGIOUS_VIDEO_RE.search(nt):
            rel_titles += 1

    total_t = len(titles)
    ar_ratio = ar_titles / total_t
    rel_ratio = rel_titles / total_t

    if ar_ratio < 0.60:
        return None, "not_predominantly_arabic"
    if bad_titles >= max(2, int(total_t * 0.20) + 1):
        return None, "non_islamic_or_excluded_content"
    if rel_ratio < 0.50:
        return None, "below_50pct_religious_titles"

    # Assign country
    raw_cc = str(snippet.get("country") or "").strip().upper()
    country = COUNTRY_MAP.get(raw_cc, "Unknown (Arab)")

    # Assign subcategory
    subcategory = assign_subcategory(f"{name} {ch_desc[:400]} {' '.join(titles[:5])}")

    # Assign tier / schedule matching existing app schema
    tier, activity_class, check_schedule = build_tier_metadata(uploads_30d, days_since_last)

    joined_dt = parse_iso_utc(snippet.get("publishedAt"))
    joined_str = joined_dt.strftime("%Y-%m-%d") if joined_dt else None
    last_upload_str = latest_pub.strftime("%Y-%m-%d") if latest_pub else None

    record: dict[str, Any] = {
        "id": cid,
        "name": name,
        "subs": subs,
        "videos": video_count,
        "country": country,
        "joined": joined_str,
        "desc": f"[{activity_class} | yt_api_verified | {subcategory}]",
        "tier": tier,
        "activityClass": activity_class,
        "checkSchedule": check_schedule,
        "evidenceLevel": "yt_api_verified",
        "subcategory": subcategory,
        "sourceQuery": source_query,
        "lastUploadDate": last_upload_str,
        "uploadsLast30Days": uploads_30d,
        "daysSinceLastUpload": days_since_last,
        "batch": f"delta_{now_utc.strftime('%Y%m%d')}",
    }
    return record, None


# ---------------------------------------------------------------------------
# Main Discovery Pipeline
# ---------------------------------------------------------------------------
def run_discovery(dry_run: bool = False) -> int:
    api_key = os.environ.get("YT_API_KEY", "").strip()
    if not api_key:
        print("[ERROR] YT_API_KEY environment variable is not set.", file=sys.stderr)
        return 1

    hard_limit = DRY_RUN_HARD_LIMIT if dry_run else DAILY_HARD_LIMIT
    max_searches = MAX_SEARCHES_DRY_RUN if dry_run else MAX_SEARCHES_DAILY
    quota = QuotaTracker(limit=hard_limit, max_searches=max_searches)

    now_utc = dt.datetime.now(dt.timezone.utc)
    published_after = (now_utc - dt.timedelta(hours=48)).strftime("%Y-%m-%dT%H:%M:%SZ")

    existing_ids, source_counts = load_existing_channel_ids()
    state = load_state()

    kw_idx = int(state.get("keyword_index", 0)) % len(KEYWORDS)
    cc_idx = int(state.get("country_index", 0)) % len(REGION_CODES)

    print(
        f"=== Arabic Religious Channel Discovery {'[DRY-RUN]' if dry_run else '[LIVE]'} ===\n"
        f"Date (UTC): {now_utc.strftime('%Y-%m-%d %H:%M:%S')} | Hard Quota Cap: {hard_limit} | Max Searches: {max_searches}\n"
        f"Loaded existing + excluded IDs (Layer 1 dedup): {len(existing_ids):,}\n"
        f"Start rotation: keyword_index={kw_idx} ({KEYWORDS[kw_idx]}), country_index={cc_idx} ({REGION_CODES[cc_idx]})\n"
        f"publishedAfter={published_after}"
    )

    # Plan search rotation pairs
    candidates: dict[str, str] = {}  # channel_id -> source_query
    duplicates_discarded = 0
    raw_hits = 0

    try:
        while quota.can_spend(COST_SEARCH, is_search=True):
            kw = KEYWORDS[kw_idx]
            cc = REGION_CODES[cc_idx]
            source_query = f"{kw} | {cc}"

            data = yt_api_get(
                endpoint="search",
                params={
                    "part": "snippet",
                    "q": kw,
                    "regionCode": cc,
                    "relevanceLanguage": "ar",
                    "type": "video",
                    "order": "date",
                    "publishedAfter": published_after,
                    "maxResults": 50,
                },
                api_key=api_key,
                quota=quota,
                cost=COST_SEARCH,
                kind="search",
            )

            for item in data.get("items", []):
                cid = str((item.get("snippet") or {}).get("channelId") or "").strip()
                if not CID_RE.match(cid):
                    continue
                raw_hits += 1
                if cid in existing_ids or cid in candidates:
                    duplicates_discarded += 1
                    continue
                candidates[cid] = source_query

            # Advance rotation cleanly for next call / next day
            kw_idx = (kw_idx + 1) % len(KEYWORDS)
            if kw_idx == 0:
                cc_idx = (cc_idx + 1) % len(REGION_CODES)

            # Save a tiny safety reserve if dry-run
            if dry_run and quota.remaining <= 100:
                break
    except QuotaExhaustedError as exc:
        print(f"[INFO] Search phase stopped gracefully: {exc}")

    print(
        f"Search phase done: searches={quota.search_calls}, raw_hits={raw_hits}, "
        f"duplicates_discarded={duplicates_discarded}, net_candidates={len(candidates)}, "
        f"quota_used={quota.used}/{quota.limit}"
    )

    # Verification phase: channels.list in batches of 50 (1 unit per batch) + playlistItems.list (1 unit per channel)
    accepted_records: list[dict[str, Any]] = []
    rejected_reasons: Counter[str] = Counter()
    verified_checked = 0

    candidate_ids = list(candidates.keys())
    try:
        # Fetch channels metadata in batches of 50
        channel_items: list[dict[str, Any]] = []
        for i in range(0, len(candidate_ids), 50):
            if not quota.can_spend(COST_CHANNELS):
                quota.stopped_reason = f"local_hard_limit_{quota.limit}"
                break
            batch_ids = candidate_ids[i : i + 50]
            ch_data = yt_api_get(
                endpoint="channels",
                params={
                    "part": "snippet,statistics,contentDetails",
                    "id": ",".join(batch_ids),
                    "maxResults": 50,
                },
                api_key=api_key,
                quota=quota,
                cost=COST_CHANNELS,
                kind="channels",
            )
            channel_items.extend(ch_data.get("items", []))

        # Track deleted/private IDs not returned by channels.list
        returned_ids = {str(it.get("id") or "") for it in channel_items}
        missing_count = len(candidate_ids) - len(returned_ids)
        if missing_count > 0:
            rejected_reasons["deleted_or_missing_channel"] += missing_count

        # Fetch uploads playlist & score titles for each returned channel (while quota permits)
        for ch_item in channel_items:
            cid = str(ch_item.get("id") or "").strip()
            snippet = ch_item.get("snippet") or {}
            stats = ch_item.get("statistics") or {}
            name = re.sub(r"\s+", " ", str(snippet.get("title") or "")).strip()

            # Pre-filter BEFORE spending playlistItems quota unit
            if not CID_RE.match(cid) or cid in existing_ids:
                duplicates_discarded += 1
                continue
            if not name:
                rejected_reasons["missing_name"] += 1
                continue
            if int(stats.get("videoCount") or 0) <= 0:
                rejected_reasons["no_videos"] += 1
                continue
            if URDU_FA_RE.search(name):
                rejected_reasons["urdu_persian_channel_name"] += 1
                continue
            if NON_RELIGIOUS_EXCLUDE_RE.search(norm_ar(name)):
                rejected_reasons["excluded_channel_title"] += 1
                continue

            uploads_playlist = (
                ((ch_item.get("contentDetails") or {}).get("relatedPlaylists") or {}).get("uploads")
            )
            if not uploads_playlist:
                rejected_reasons["no_uploads_playlist"] += 1
                continue

            if not quota.can_spend(COST_PLAYLIST_ITEMS):
                quota.stopped_reason = f"local_hard_limit_{quota.limit}"
                print(f"[INFO] Verification stopped cleanly at quota cap: {quota.used}/{quota.limit}")
                break

            try:
                pl_data = yt_api_get(
                    endpoint="playlistItems",
                    params={
                        "part": "snippet",
                        "playlistId": uploads_playlist,
                        "maxResults": 15,
                    },
                    api_key=api_key,
                    quota=quota,
                    cost=COST_PLAYLIST_ITEMS,
                    kind="playlist",
                )
            except QuotaExhaustedError:
                raise
            except RuntimeError as exc:
                rejected_reasons["playlist_fetch_error"] += 1
                print(f"[WARN] Skipped {cid}: {exc}", file=sys.stderr)
                continue

            verified_checked += 1
            record, reason = verify_and_build_record(
                ch_item=ch_item,
                uploads_items=pl_data.get("items", []),
                source_query=candidates.get(cid, ""),
                now_utc=now_utc,
            )
            if record is not None:
                # Layer 2 dedup guarantee
                if record["id"] not in existing_ids:
                    existing_ids.add(record["id"])
                    accepted_records.append(record)
                else:
                    duplicates_discarded += 1
            else:
                rejected_reasons[reason or "unknown_rejection"] += 1
    except QuotaExhaustedError as exc:
        print(f"[INFO] Verification phase stopped gracefully: {exc}")

    # Hard assertion: never exceeded quota limit
    assert quota.used <= quota.limit, f"Quota invariant violated: {quota.used} > {quota.limit}"

    summary = {
        "date_utc": now_utc.strftime("%Y-%m-%dT%H:%M:%SZ"),
        "dry_run": dry_run,
        "quota_limit": quota.limit,
        "quota_used": quota.used,
        "search_calls": quota.search_calls,
        "channels_calls": quota.channel_calls,
        "playlist_calls": quota.playlist_calls,
        "stopped_reason": quota.stopped_reason or "completed",
        "raw_video_hits": raw_hits,
        "unique_candidates": len(candidates),
        "duplicates_discarded": duplicates_discarded,
        "verified_checked": verified_checked,
        "rejected_total": sum(rejected_reasons.values()),
        "rejected_reasons": dict(rejected_reasons),
        "net_new_added": len(accepted_records),
        "next_keyword_index": kw_idx,
        "next_country_index": cc_idx,
        "existing_sources_loaded": source_counts,
    }

    print("\n=== DAILY DISCOVERY SUMMARY ===")
    print(json.dumps(summary, ensure_ascii=False, indent=2))

    if dry_run:
        print(f"\n[DRY-RUN] Did NOT modify delta or state files. Sample accepted ({min(5, len(accepted_records))}):")
        for rec in accepted_records[:5]:
            print(f"  - {rec['id']} | {rec['name']} | {rec['country']} | {rec['subcategory']} | tier={rec['tier']}")
        return 0

    # Layer 2 dedup & atomic append to data/channels_delta.json
    existing_delta: list[dict[str, Any]] = load_json_safe(DELTA_PATH, [])
    if not isinstance(existing_delta, list):
        existing_delta = []
    seen_in_delta = {str(x.get("id") or "").strip() for x in existing_delta if isinstance(x, dict)}
    truly_new = [rec for rec in accepted_records if rec["id"] not in seen_in_delta]
    updated_delta = existing_delta + truly_new

    atomic_write_json(DELTA_PATH, updated_delta)

    # Atomic state update (always runs even if 0 new channels found)
    state["keyword_index"] = kw_idx
    state["country_index"] = cc_idx
    state["last_run_date"] = now_utc.strftime("%Y-%m-%d")
    state["runs_count"] = int(state.get("runs_count", 0)) + 1
    state["total_discovered_lifetime"] = len(updated_delta)
    state["last_run_summary"] = {
        k: v for k, v in summary.items() if k != "existing_sources_loaded"
    }
    atomic_write_json(STATE_PATH, state)
    atomic_write_json(LOG_PATH, summary)

    print(
        f"\n[DONE] Appended {len(truly_new)} net-new channels -> "
        f"delta total={len(updated_delta)}, quota used={quota.used}/{quota.limit}."
    )
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Daily Arabic religious YouTube channel discovery")
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help=f"Test run capped at {DRY_RUN_HARD_LIMIT} quota units; does not modify delta or state files.",
    )
    args = parser.parse_args()
    return run_discovery(dry_run=args.dry_run)


if __name__ == "__main__":
    raise SystemExit(main())
