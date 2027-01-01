#!/usr/bin/env python3
"""
High-throughput autonomous batch runner for Arabic Islamic high-activity channels.
Features:
  - 800-1,500+ raw candidates per batch via parallelized rotated search + Innertube continuation
  - Strict RSS verification: 0-14 days last upload AND >=4 uploads in last 30 days
  - Official YouTube /about country + description + phone-code enrichment for accepted channels
    (hard-rejects Pakistan/India/Bangladesh/Afghanistan/Iran/Indonesia foreign channels!)
  - Zero in-run retries on HTTP 429 (saves to retry_queue.json and continues)
  - Backup checkpoint every 3 batches
  - Auto-stop if duplicates > 80% for 2 consecutive batches
  - Prints comprehensive summary every 5 batches (or at completion/stop)
"""

import argparse
import concurrent.futures
import datetime
import html as html_lib
import json
import os
import random
import re
import shutil
import sys
import threading
import time
import urllib.error
import urllib.request
from collections import Counter

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import discover_batch as db
import queries_bank as qb

ARAB_LEAGUE_COUNTRIES = {
    "Saudi Arabia", "Egypt", "Morocco", "Algeria", "Iraq", "Jordan",
    "Tunisia", "Syria", "Palestine", "Kuwait", "United Arab Emirates",
    "Qatar", "Oman", "Bahrain", "Yemen", "Sudan", "Libya", "Lebanon",
    "Mauritania", "Somalia", "Djibouti", "Comoros",
}

YT_COUNTRY_ALIASES = {
    "Palestinian Territories": "Palestine",
    "West Bank": "Palestine",
    "Gaza Strip": "Palestine",
    "Türkiye": "Turkey",
    "Turkiye": "Turkey",
    "United States of America": "United States",
    "USA": "United States",
    "UK": "United Kingdom",
    "UAE": "United Arab Emirates",
    "KSA": "Saudi Arabia",
    "Syrian Arab Republic": "Syria",
}

HARD_REJECT_COUNTRIES = {
    "Pakistan", "India", "Bangladesh", "Afghanistan", "Iran",
    "Nepal", "Sri Lanka", "Indonesia", "Nigeria", "Philippines",
    "Thailand", "Vietnam", "China", "Russia", "Azerbaijan",
    "Kazakhstan", "Uzbekistan", "Tajikistan", "Kyrgyzstan",
    "Turkmenistan", "Ethiopia", "Kenya", "Ghana", "Senegal",
    "Niger", "Mali", "Tanzania", "Uganda", "South Africa",
}

ALLOWED_DIASPORA_COUNTRIES = {
    "Turkey", "United Kingdom", "United States", "Canada", "France",
    "Germany", "Sweden", "Netherlands", "Belgium", "Spain", "Italy",
    "Switzerland", "Austria", "Norway", "Denmark", "Finland", "Ireland",
    "Australia", "New Zealand", "Brazil", "Argentina", "Malaysia",
    "Singapore", "Japan", "South Korea", "Poland", "Greece", "Portugal",
    "Romania", "Hungary", "Luxembourg", "Ukraine", "Georgia", "Bosnia and Herzegovina",
}

# International phone prefixes commonly listed in Arab channel descriptions (WhatsApp/contact)
PHONE_COUNTRY_PATTERNS = [
    ("Saudi Arabia", re.compile(r"(?:\+|00)966[\s\-]?5\d")),
    ("Egypt", re.compile(r"(?:\+|00)20[\s\-]?1[0125]")),
    ("Morocco", re.compile(r"(?:\+|00)212[\s\-]?[567]")),
    ("Algeria", re.compile(r"(?:\+|00)213[\s\-]?[567]")),
    ("Tunisia", re.compile(r"(?:\+|00)216[\s\-]?[2459]")),
    ("Iraq", re.compile(r"(?:\+|00)964[\s\-]?7[3-9]")),
    ("Jordan", re.compile(r"(?:\+|00)962[\s\-]?7[789]")),
    ("Kuwait", re.compile(r"(?:\+|00)965[\s\-]?[569]")),
    ("United Arab Emirates", re.compile(r"(?:\+|00)971[\s\-]?5[024568]")),
    ("Qatar", re.compile(r"(?:\+|00)974[\s\-]?[3567]")),
    ("Oman", re.compile(r"(?:\+|00)968[\s\-]?[79]")),
    ("Bahrain", re.compile(r"(?:\+|00)973[\s\-]?3\d")),
    ("Yemen", re.compile(r"(?:\+|00)967[\s\-]?7[01378]")),
    ("Sudan", re.compile(r"(?:\+|00)249[\s\-]?[19]")),
    ("Libya", re.compile(r"(?:\+|00)218[\s\-]?9[124]")),
    ("Lebanon", re.compile(r"(?:\+|00)961[\s\-]?[378]")),
    ("Syria", re.compile(r"(?:\+|00)963[\s\-]?9[3-9]")),
    ("Palestine", re.compile(r"(?:\+|00)970[\s\-]?5[69]")),
    ("Mauritania", re.compile(r"(?:\+|00)222[\s\-]?[234]")),
]

# Extra dialect / institution clues found in channel descriptions
EXTRA_COUNTRY_RE = [
    ("Saudi Arabia", re.compile(r"(\.sa\b|هيئة\s+الأوقاف\s+السعودية|الشؤون\s+الإسلامية\s+السعودية|جمعية\s+تحفيظ\s+القرآن\s+ب|مسجد\s+الحرم|حلقات\s+الرياض|إمام\s+وخطيب\s+في\s+السعودية)")),
    ("Egypt", re.compile(r"(\.eg\b|الأزهر\s+الشريف|وزارة\s+الأوقاف\s+المصرية|دار\s+الإفتاء\s+المصرية|محافظة\s+(القاهرة|الجيزة|الإسكندرية|الشرقية|الدقهلية|المنوفية|الغربية|البحيرة|القليوبية|المنيا|أسيوط|سوهاج|قنا|الفيوم|بني\s+سويف|دمياط|كفر\s+الشيخ|الإسماعيلية|السويس|بورسعيد|أسوان|الأقصر))")),
    ("Morocco", re.compile(r"(\.ma\b|المجلس\s+العلمي|وزارة\s+الأوقاف\s+والشؤون\s+الإسلامية\s+المغربية|الزاوية\s+المغربية|إقليم\s+(الناظور|الحسيمة|الخميسات|الصويرة|خريبكة|برشيد|القنيطرة|سيدي))")),
    ("Algeria", re.compile(r"(\.dz\b|وزارة\s+الشؤون\s+الدينية\s+والأوقاف\s+الجزائرية|ولاية\s+(الجزائر|وهران|قسنطينة|تلمسان|عنابة|سطيف|باتنة|بجاية|البليدة|الشلف|ورقلة|بسكرة|غرداية|تيزي\s+وزو|جيجل|المدية|المسيلة|برج\s+بوعريريج|تيارت|معسكر|الأغواط|الوادي|أم\s+البواقي|تبسة|سيدي\s+بلعباس|مستغانم|غليزان|تيبازة|بومرداس|البويرة))")),
    ("Iraq", re.compile(r"(\.iq\b|ديوان\s+الوقف\s+السني|محافظة\s+(نينوى|الأنبار|البصرة|صلاح\s+الدين|ديالى|كركوك|بغداد|بابل|واسط|ذي\s+قار))")),
    ("Jordan", re.compile(r"(\.jo\b|وزارة\s+الأوقاف\s+الأردنية|دائرة\s+الإفتاء\s+الأردنية)")),
    ("Tunisia", re.compile(r"(\.tn\b|وزارة\s+الشؤون\s+الدينية\s+التونسية|ولاية\s+(تونس|صفاقس|سوسة|القيروان|نابل|بنزرت|المنستير|قابس|مدنين|أريانة|بن\s+عروس|منوبة|قفصة|باجة|القصرين|جندوبة|الكاف|المهدية|تطاوين|توزر|قبلي|زغوان|سليانة|سيدي\s+بوزيد))")),
    ("Kuwait", re.compile(r"(\.kw\b|الأوقاف\s+الكويتية|جمعية\s+إحياء\s+التراث|لجنة\s+التعريف\s+بالإسلام)")),
    ("United Arab Emirates", re.compile(r"(\.ae\b|الهيئة\s+العامة\s+للشؤون\s+الإسلامية\s+والأوقاف|مجمع\s+القرآن\s+الكريم\s+بالشارقة)")),
    ("Qatar", re.compile(r"(\.qa\b|وزارة\s+الأوقاف\s+والشؤون\s+الإسلامية\s+قطر|إسلام\s+ويب)")),
    ("Oman", re.compile(r"(\.om\b|وزارة\s+الأوقاف\s+والشؤون\s+الدينية\s+عمان|ولاية\s+(مسقط|صلالة|صحار|نزوى|السيب|بوشر|مطرح|إبراء|البريمي|عبري|الرستاق|السويق|بركاء))")),
    ("Yemen", re.compile(r"(\.ye\b|وزارة\s+الأوقاف\s+والإرشاد\s+اليمنية|محافظة\s+(صنعاء|عدن|تعز|حضرموت|إب|الحديدة|ذمار|صعدة|مأرب|شبوة|أبين|لحج|الضالع|البيضاء|حجة|عمران|المحويت|ريمة|المهرة|سقطرى))")),
    ("Libya", re.compile(r"(\.ly\b|الهيئة\s+العامة\s+للأوقاف\s+والشؤون\s+الإسلامية\s+ليبيا|دار\s+الإفتاء\s+الليبية)")),
    ("Sudan", re.compile(r"(\.sd\b|ولاية\s+(الخرطوم|الجزيرة|البحر\s+الأحمر|كسلا|القضارف|النيل\s+الأبيض|النيل\s+الأزرق|نهر\s+النيل|الشمالية|شمال\s+كردفان|دارفور|سنار))")),
    ("Syria", re.compile(r"(\.sy\b|وزارة\s+الأوقاف\s+السورية|ريف\s+دمشق|ريف\s+حلب|ريف\s+إدلب|ريف\s+حمص|ريف\s+حماة|ريف\s+درعا)")),
    ("Palestine", re.compile(r"(\.ps\b|وزارة\s+الأوقاف\s+الفلسطينية|المسجد\s+الأقصى\s+المبارك|قطاع\s+غزة)")),
]


def parse_subs_text(text):
    if not text:
        return None
    t = text.strip().replace(",", "").replace(" ", "").lower()
    m = re.search(r"([\d.]+)([kmb])?", t)
    if not m:
        return None
    try:
        val = float(m.group(1))
        suf = m.group(2)
        if suf == "k":
            val *= 1_000
        elif suf == "m":
            val *= 1_000_000
        elif suf == "b":
            val *= 1_000_000_000
        return int(round(val))
    except Exception:
        return None


def fetch_channel_about(channel_id, timeout=10):
    """
    Lightweight fetch of /channel/{cid}/about?hl=en.
    Returns (status, yt_country, description, subs_int)
    No retries on 429!
    """
    url = f"https://www.youtube.com/channel/{channel_id}/about?hl=en"
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": db.USER_AGENT,
            "Accept-Language": "en-US,en;q=0.9",
            "Cookie": "CONSENT=YES+cb.20210328-17-p0.en+FX+999",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            page = resp.read().decode("utf-8", errors="ignore")
    except urllib.error.HTTPError as e:
        return e.code, None, "", None
    except Exception:
        return -1, None, "", None

    # Official country from aboutChannelViewModel
    yt_country = None
    m_country = re.search(r'"country"\s*:\s*"([^"\\]+)"', page)
    if m_country:
        raw_c = m_country.group(1).strip()
        yt_country = YT_COUNTRY_ALIASES.get(raw_c, raw_c)

    # Description
    desc = ""
    m_desc = re.search(r'"description"\s*:\s*\{\s*"simpleText"\s*:\s*"((?:[^"\\]|\\.)*)"', page)
    if not m_desc:
        m_desc = re.search(r'"channelMetadataRenderer"\s*:\s*\{.*?"description"\s*:\s*"((?:[^"\\]|\\.)*)"', page, re.DOTALL)
    if m_desc:
        try:
            desc = json.loads('"' + m_desc.group(1) + '"')
        except Exception:
            desc = m_desc.group(1).replace("\\n", "\n")

    # Subscriber count
    subs = None
    m_subs = re.search(r'"subscriberCountText"\s*:\s*"([^"]+)"', page)
    if not m_subs:
        m_subs = re.search(r'"subscriberCountText"\s*:\s*\{\s*"simpleText"\s*:\s*"([^"]+)"', page)
    if m_subs:
        subs = parse_subs_text(m_subs.group(1))

    return 200, yt_country, desc, subs


def resolve_country_and_check_foreign(record, yt_country, about_desc, fallback_hint):
    """
    Combine official YouTube country, channel description, phone codes,
    and bounded Arabic keywords.
    Returns (keep_bool, country_label, evidence_level, reject_reason_if_any)
    """
    # 1. Check hard-reject non-Arab foreign keywords in about description
    if about_desc:
        if len(db.NON_ARABIC_EXT_RE.findall(about_desc)) >= 3:
            return False, None, None, "non_arab_urdu_persian_desc"
        if len(db.FOREIGN_SCRIPT_RE.findall(about_desc)) >= 8:
            return False, None, None, "non_arabic_foreign_script_desc"
        for pat in db.FOREIGN_LATIN_PATTERNS:
            if pat.search(about_desc):
                return False, None, None, "pakistani_or_foreign_desc"
        if db.FOREIGN_ARABIC_STYLE_RE.search(about_desc):
            return False, None, None, "pakistani_or_foreign_desc"

    # 2. Check official YouTube country first
    if yt_country:
        if yt_country in HARD_REJECT_COUNTRIES:
            return False, None, None, f"foreign_country:{yt_country}"
        if yt_country in ARAB_LEAGUE_COUNTRIES:
            return True, yt_country, "yt_official_country", None
        if yt_country in ALLOWED_DIASPORA_COUNTRIES:
            # Verify strong Arabic content for diaspora channels (already passed RSS Arabic check)
            return True, f"Diaspora ({yt_country})", "yt_official_diaspora", None
        # Other rare countries (e.g. South America/Africa): keep only if name/desc strongly Arab
        if about_desc and len(db.ARABIC_CHAR_RE.findall(about_desc)) >= 40:
            return True, f"Diaspora ({yt_country})", "yt_official_diaspora", None
        return False, None, None, f"foreign_country:{yt_country}"

    # 3. Phone code detection from about description
    if about_desc:
        for cname, pat in PHONE_COUNTRY_PATTERNS:
            if pat.search(about_desc):
                return True, cname, "confirmed_phone_prefix", None

    # 4. Extra institution/province/tld clues in about description
    if about_desc:
        for cname, pat in EXTRA_COUNTRY_RE:
            if pat.search(about_desc):
                return True, cname, "confirmed_desc_clue", None

    # 5. Bounded COUNTRY_PATTERNS on about description
    if about_desc:
        best_c, best_h = None, 0
        for cname, pat in db.COUNTRY_PATTERNS:
            h = len(pat.findall(about_desc))
            if h > best_h:
                best_h, best_c = h, cname
        if best_c and best_h >= 1:
            return True, best_c, "confirmed_country", None

    # 6. Keep previously detected country from RSS titles/name
    if record.get("country") and record["country"] != "Unknown (Arab)":
        return True, record["country"], record.get("evidenceLevel", "confirmed_country"), None

    return True, "Unknown (Arab)", "rss_verified_arabic", None


def enrich_existing_batch1_countries():
    """Backfill official /about country + subs for any Unknown (Arab) entries in Batch 1."""
    accepted = db.load_json(db.OUTPUT_FILE, [])
    unknowns = [r for r in accepted if r.get("country") == "Unknown (Arab)" or r.get("subs") is None]
    if not unknowns:
        return
    print(f"Enriching country/subs via /about for {len(unknowns)} existing Batch 1 records...")
    to_remove = set()
    updated = 0
    with concurrent.futures.ThreadPoolExecutor(max_workers=12) as ex:
        futs = {ex.submit(fetch_channel_about, r["id"]): r for r in unknowns}
        for fut in concurrent.futures.as_completed(futs):
            r = futs[fut]
            status, yt_c, desc, subs = fut.result()
            if status == 200:
                if subs is not None and r.get("subs") is None:
                    r["subs"] = subs
                keep, c_label, ev_level, rej = resolve_country_and_check_foreign(r, yt_c, desc, None)
                if not keep:
                    print(f"  REMOVE foreign from Batch 1: {r['id']} ({r['name']}) -> {rej}")
                    to_remove.add(r["id"])
                elif c_label != r["country"]:
                    r["country"] = c_label
                    r["evidenceLevel"] = ev_level
                    r["desc"] = f"[excellent | {ev_level} | {r['subcategory']}]"
                    updated += 1
    if to_remove:
        accepted = [r for r in accepted if r["id"] not in to_remove]
        state = db.load_json(db.STATE_FILE, {})
        rej_ids = set(state.get("checked_rejected_ids", []))
        rej_ids.update(to_remove)
        state["checked_rejected_ids"] = sorted(rej_ids)
        state["total_accepted"] = len(accepted)
        db.save_json(db.STATE_FILE, state)
    db.save_json(db.OUTPUT_FILE, accepted)
    c_dist = Counter(r["country"] for r in accepted)
    print(f"Batch 1 enrichment done: updated={updated}, removed_foreign={len(to_remove)}, remaining={len(accepted)}")
    print(f"Batch 1 countries: {dict(c_dist.most_common())}")


def run_single_batch(all_queries, existing_app_ids, removed_pk_ids, prev_used_queries,
                     state, accepted_records, retry_queue, batch_logs,
                     queries_per_batch=34, pages_per_query=4,
                     search_workers=5, rss_workers=20, about_workers=14):
    now_utc = datetime.datetime.now(datetime.timezone.utc)
    accepted_ids = {r["id"] for r in accepted_records}
    rejected_ids = set(state.get("checked_rejected_ids", []))
    retry_ids = {r["id"] for r in retry_queue}
    used_queries = set(state.get("used_queries", []))

    batch_num = state["batch_number"] + 1
    fresh_pool = []
    for q_text, mode, country_hint, subcat_hint in all_queries:
        key = f"{q_text} [{mode}]"
        if q_text in prev_used_queries or key in used_queries:
            continue
        fresh_pool.append((q_text, mode, country_hint, subcat_hint))

    if not fresh_pool:
        print("POOL_EXHAUSTED: No unused queries remaining!")
        return None, "pool_exhausted"

    selected_queries = fresh_pool[:queries_per_batch]
    t0 = time.time()

    # Stage 1: Parallelized YouTube search discovery
    discovered = {}
    dup_existing = dup_removed_pk = dup_batch_acc = dup_batch_rej = dup_intra = dup_retry = 0
    raw_total_seen = 0
    search_429 = 0
    batch_used_keys = [f"{q[0]} [{q[1]}]" for q in selected_queries]

    def search_worker(item):
        q_text, mode, country_hint, subcat_hint = item
        time.sleep(random.random() * 0.25)
        found, status = db.search_youtube(q_text, mode=mode, max_pages=pages_per_query)
        return item, found, status

    with concurrent.futures.ThreadPoolExecutor(max_workers=search_workers) as ex:
        for (q_text, mode, country_hint, subcat_hint), found, status in ex.map(search_worker, selected_queries):
            if status == 429:
                search_429 += 1
            raw_total_seen += len(found)
            for cid, cname in found.items():
                if not db.CHANNEL_ID_RE.match(cid):
                    continue
                if cid in existing_app_ids:
                    dup_existing += 1
                elif cid in removed_pk_ids:
                    dup_removed_pk += 1
                elif cid in accepted_ids:
                    dup_batch_acc += 1
                elif cid in rejected_ids:
                    dup_batch_rej += 1
                elif cid in retry_ids:
                    dup_retry += 1
                elif cid in discovered:
                    dup_intra += 1
                else:
                    discovered[cid] = (cname, q_text, mode, country_hint, subcat_hint)

    total_dups = dup_existing + dup_removed_pk + dup_batch_acc + dup_batch_rej + dup_intra + dup_retry
    dup_pct = (total_dups / raw_total_seen * 100.0) if raw_total_seen > 0 else 0.0

    # Stage 2: Strict RSS verification (0 in-run retries on HTTP 429)
    candidates = list(discovered.items())
    rss_accepted_prelim = []
    rejected_reasons = Counter()
    retry_added = 0
    rss_429 = 0

    def rss_worker(item):
        cid, (cname, q_text, mode, country_hint, subcat_hint) = item
        time.sleep(random.random() * 0.06)
        return cid, cname, q_text, mode, db.fetch_and_verify_rss(
            cid, cname, q_text, mode, country_hint, subcat_hint, now_utc
        )

    with concurrent.futures.ThreadPoolExecutor(max_workers=rss_workers) as ex:
        for cid, cname, q_text, mode, (tag, payload) in ex.map(rss_worker, candidates):
            if tag == "accepted":
                payload["batch"] = batch_num
                rss_accepted_prelim.append(payload)
            elif tag == "rejected":
                rejected_reasons[payload] += 1
                rejected_ids.add(cid)
            elif tag == "retry":
                if payload == "http_429":
                    rss_429 += 1
                rejected_reasons[f"retry_queued:{payload}"] += 1
                if cid not in retry_ids:
                    retry_queue.append({
                        "id": cid, "name": cname, "query": q_text, "mode": mode,
                        "reason": payload, "queuedAt": now_utc.isoformat(), "batch": batch_num,
                    })
                    retry_ids.add(cid)
                    retry_added += 1

    # Stage 3: Official YouTube /about country + foreign-filter enrichment for RSS-accepted channels
    accepted_now = []
    about_429 = 0

    def about_worker(rec):
        time.sleep(random.random() * 0.05)
        st, yt_c, desc, subs = fetch_channel_about(rec["id"])
        return rec, st, yt_c, desc, subs

    with concurrent.futures.ThreadPoolExecutor(max_workers=about_workers) as ex:
        for rec, st, yt_c, desc, subs in ex.map(about_worker, rss_accepted_prelim):
            if st == 429:
                about_429 += 1
            if st == 200:
                if subs is not None:
                    rec["subs"] = subs
                keep, c_label, ev_level, rej = resolve_country_and_check_foreign(rec, yt_c, desc, None)
                if not keep:
                    rejected_reasons[rej] += 1
                    rejected_ids.add(rec["id"])
                    continue
                rec["country"] = c_label
                rec["evidenceLevel"] = ev_level
                rec["desc"] = f"[excellent | {ev_level} | {rec['subcategory']}]"
            # Guard zero overlap / zero duplicates
            cid = rec["id"]
            if cid not in existing_app_ids and cid not in removed_pk_ids and cid not in accepted_ids:
                accepted_now.append(rec)
                accepted_ids.add(cid)

    # Append & strict global integrity check
    accepted_records.extend(accepted_now)
    seen_check = set()
    for r in accepted_records:
        cid = r["id"]
        assert cid not in seen_check, f"DUPLICATE ID in output: {cid}"
        assert cid not in existing_app_ids, f"OVERLAP with existing 40,816: {cid}"
        assert cid not in removed_pk_ids, f"OVERLAP with removed Pakistani IDs: {cid}"
        seen_check.add(cid)

    # Persist outputs
    db.save_json(db.OUTPUT_FILE, accepted_records)
    db.save_json(db.RETRY_QUEUE_FILE, retry_queue)

    used_queries.update(batch_used_keys)
    consec_high_dup = state.get("consecutive_high_dup_batches", 0)
    if dup_pct > 80.0:
        consec_high_dup += 1
    else:
        consec_high_dup = 0
    stopped_high_dup = consec_high_dup >= 2

    state.update({
        "batch_number": batch_num,
        "used_queries": sorted(used_queries),
        "checked_rejected_ids": sorted(rejected_ids),
        "consecutive_high_dup_batches": consec_high_dup,
        "stopped_due_to_high_dup": stopped_high_dup,
        "last_updated_utc": now_utc.isoformat(),
        "total_accepted": len(accepted_records),
    })
    db.save_json(db.STATE_FILE, state)

    backup_created = None
    if batch_num % 3 == 0:
        ts = now_utc.strftime("%Y%m%dT%H%M%SZ")
        backup_created = os.path.join(db.BACKUP_DIR, f"channels_arab_batch_9_b{batch_num:03d}_{ts}.json")
        shutil.copy2(db.OUTPUT_FILE, backup_created)
        shutil.copy2(db.STATE_FILE, os.path.join(db.BACKUP_DIR, f"state_b{batch_num:03d}_{ts}.json"))

    elapsed = round(time.time() - t0, 1)
    report = {
        "batch": batch_num,
        "elapsed_sec": elapsed,
        "timestamp_utc": now_utc.isoformat(),
        "queries_run": len(selected_queries),
        "search_429_queries": search_429,
        "rss_429_count": rss_429,
        "about_429_count": about_429,
        "raw_candidates_seen": raw_total_seen,
        "duplicates_total": total_dups,
        "duplicates_pct": round(dup_pct, 2),
        "duplicate_breakdown": {
            "existing_40816": dup_existing,
            "removed_pakistani": dup_removed_pk,
            "previous_new_accepted": dup_batch_acc,
            "previous_new_rejected": dup_batch_rej,
            "intra_batch": dup_intra,
            "already_in_retry_queue": dup_retry,
        },
        "rss_candidates_checked": len(candidates),
        "rejected_reasons": dict(rejected_reasons.most_common()),
        "retry_queued_added": retry_added,
        "retry_queue_total": len(retry_queue),
        "net_new_very_active_added": len(accepted_now),
        "cumulative_accepted": len(accepted_records),
        "target": db.TARGET_TOTAL,
        "batch_countries": dict(Counter(r["country"] for r in accepted_now).most_common()),
        "batch_subcategories": dict(Counter(r["subcategory"] for r in accepted_now).most_common()),
        "consecutive_high_dup_batches": consec_high_dup,
        "stopped_due_to_high_dup": stopped_high_dup,
        "backup_created": backup_created,
    }
    batch_logs.append(report)
    db.save_json(db.BATCH_LOGS_FILE, batch_logs)

    print(
        f"[B{batch_num:02d}] {elapsed:5.1f}s | q={len(selected_queries)} | raw={raw_total_seen} | "
        f"dup={dup_pct:5.1f}% | rss={len(candidates)} | net=+{len(accepted_now)} | "
        f"cum={len(accepted_records)}/{db.TARGET_TOTAL} | 429(s/r/a)={search_429}/{rss_429}/{about_429}"
        + (f" | BACKUP={os.path.basename(backup_created)}" if backup_created else ""),
        flush=True,
    )

    if len(accepted_records) >= db.TARGET_TOTAL:
        return report, "target_reached"
    if stopped_high_dup:
        return report, "stopped_high_dup"
    return report, "ok"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--enrich-batch1", action="store_true")
    parser.add_argument("--count", type=int, default=5, help="Number of batches to run in this call")
    parser.add_argument("--queries", type=int, default=34, help="Queries per batch")
    parser.add_argument("--pages", type=int, default=4, help="Pages per query")
    parser.add_argument("--search-workers", type=int, default=5)
    parser.add_argument("--rss-workers", type=int, default=20)
    parser.add_argument("--about-workers", type=int, default=14)
    args = parser.parse_args()

    os.makedirs(db.STATE_DIR, exist_ok=True)
    os.makedirs(db.BACKUP_DIR, exist_ok=True)
    _lock_fh = db.acquire_runner_lock()

    if args.enrich_batch1:
        enrich_existing_batch1_countries()

    existing_app_ids = db.load_existing_app_ids()
    removed_pk_ids = db.load_removed_pakistani_ids()
    prev_used_queries = db.load_previously_used_queries()
    all_queries = qb.build_all_queries()
    state = db.load_json(db.STATE_FILE, {
        "batch_number": 0, "used_queries": [], "checked_rejected_ids": [],
        "consecutive_high_dup_batches": 0, "stopped_due_to_high_dup": False,
    })
    accepted_records = db.load_json(db.OUTPUT_FILE, [])
    retry_queue = db.load_json(db.RETRY_QUEUE_FILE, [])
    batch_logs = db.load_json(db.BATCH_LOGS_FILE, [])

    print(
        f"Loaded existing={len(existing_app_ids)}, removed_pk={len(removed_pk_ids)}, "
        f"prev_used_q={len(prev_used_queries)}, pool={len(all_queries)}, "
        f"accepted={len(accepted_records)}/{db.TARGET_TOTAL}, start_batch={state['batch_number']+1}",
        flush=True,
    )

    if state.get("stopped_due_to_high_dup"):
        print("STOPPED_HIGH_DUP: Two consecutive batches exceeded 80% duplicates.")
        sys.exit(2)

    group_reports = []
    status = "ok"
    for _ in range(args.count):
        rep, status = run_single_batch(
            all_queries, existing_app_ids, removed_pk_ids, prev_used_queries,
            state, accepted_records, retry_queue, batch_logs,
            queries_per_batch=args.queries, pages_per_query=args.pages,
            search_workers=args.search_workers, rss_workers=args.rss_workers,
            about_workers=args.about_workers,
        )
        if rep:
            group_reports.append(rep)
        if status != "ok":
            break

    # Print aggregate summary for this group of batches
    if group_reports:
        total_raw = sum(r["raw_candidates_seen"] for r in group_reports)
        total_dup = sum(r["duplicates_total"] for r in group_reports)
        total_rss = sum(r["rss_candidates_checked"] for r in group_reports)
        total_net = sum(r["net_new_very_active_added"] for r in group_reports)
        agg_rej = Counter()
        agg_c = Counter()
        agg_sc = Counter()
        for r in group_reports:
            agg_rej.update(r["rejected_reasons"])
            agg_c.update(r["batch_countries"])
            agg_sc.update(r["batch_subcategories"])
        unknown_cnt = agg_c.get("Unknown (Arab)", 0)
        unknown_pct = (unknown_cnt / total_net * 100.0) if total_net else 0.0
        summary = {
            "batches": f"{group_reports[0]['batch']}-{group_reports[-1]['batch']}",
            "status": status,
            "total_raw": total_raw,
            "duplicates_pct": round(total_dup / total_raw * 100.0, 2) if total_raw else 0.0,
            "rss_checked": total_rss,
            "net_added": total_net,
            "cumulative": f"{len(accepted_records)}/{db.TARGET_TOTAL}",
            "unknown_country_pct": round(unknown_pct, 1),
            "top_rejections": dict(agg_rej.most_common(15)),
            "countries": dict(agg_c.most_common()),
            "subcategories": dict(agg_sc.most_common()),
            "retry_queue_total": len(retry_queue),
            "backups": [r["backup_created"] for r in group_reports if r["backup_created"]],
        }
        print("=== GROUP SUMMARY ===")
        print(json.dumps(summary, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
