#!/usr/bin/env python3
"""
High-speed Arabic religious YouTube channel collector (Batch 10 -> Target 20,000 net new).

Strict mandatory rules enforced:
  1. Arabic ONLY: channel name & video titles primarily in Arabic.
     Rejects Urdu, Persian, Kurdish, Indonesian, Bengali, Turkish & any foreign content.
  2. Truly religious: >= 80% of last 15 RSS video titles are direct religious content
     (Quran, recitation, tafsir, hadith, seerah, fiqh, dua, adhkar, lessons, khutbah, nasheed).
  3. Strip hashtags (#...) BEFORE calculating religious ratio.
  4. Reject mixed channels (news, sports, cooking, gaming, comedy, pranks, drama/series,
     music, politics, tech, finance, lifestyle) even if they upload some religious videos.
  5. If fewer than 15 videos in RSS: require >= 5 videos and >= 80% religious ratio.
  6. Recency: last video uploaded <= 180 days ago (UTC).
  7. Zero duplicates against ALL 44,224 existing app channels (JSON + aq1.txt),
     ALL 9,446 removed_pakistani_ids.txt, ALL accepted in this task, and ALL
     permanently rejected IDs in this task.
  8. Real RSS verification for EVERY channel. Borderline 70%-80% triggers deep check
     of /channel/{id}/videos (~30 titles) instead of guessing.
  9. No subs/views/activity-strength/uploads-per-month filtering. No /about or playlist waste.
 10. Multi-source discovery: YouTube Channels search (sp=EgIQAg%3D%3D, deep continuation),
     Year/Month video search, AND seed-channel watch-page related-channel crawling!
"""

import argparse
import concurrent.futures
import datetime
import fcntl
import glob
import html as html_lib
import json
import os
import random
import re
import shutil
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from collections import Counter

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import query_pool as qp

ASSETS_DIR = "app/src/main/assets"
OUTPUT_FILE = os.path.join(ASSETS_DIR, "channels_arab_batch_10.json")
REMOVED_PK_FILE = os.path.join(ASSETS_DIR, "removed_pakistani_ids.txt")
AQ1_FILE = os.path.join(ASSETS_DIR, "aq1.txt")

STATE_DIR = "tools/arab_batch10"
STATE_FILE = os.path.join(STATE_DIR, "state.json")
LOGS_FILE = os.path.join(STATE_DIR, "batch_logs.json")
REJECTED_FILE = os.path.join(STATE_DIR, "permanently_rejected_ids.txt")
BACKUP_DIR = os.path.join(STATE_DIR, "backups")
LOCK_FILE = os.path.join(STATE_DIR, "runner.lock")

TARGET_TOTAL = 20000
MAX_DAYS_OLD = 180.0
MIN_VIDEOS = 5
MAX_RSS_VIDEOS = 15
ACCEPT_RATIO = 0.80
BORDERLINE_RATIO = 0.70

CHANNEL_ID_RE = re.compile(r"^UC[A-Za-z0-9_-]{22}$")
USER_AGENT = (
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
)

SP_MODES = {
    "channels": "EgIQAg%3D%3D",
    "year": "EgIIBQ%3D%3D",
    "month": "EgIIBA%3D%3D",
    "week": "EgIIAw%3D%3D",
    "today": "EgIIAg%3D%3D",
    "newest": "CAI%3D",
    "relevance": "",
}

# Cleanup before ratio calculation (Rule 3: strip hashtags BEFORE computing ratio!)
HASHTAG_RE = re.compile(r"#[^\s#]+")
URL_RE = re.compile(r"https?://\S+|www\.\S+")
MENTION_RE = re.compile(r"@[\w.\-]+")

# Extended Arabic chars used in Urdu, Persian, Pashto, Sindhi, Kurdish (EXCLUDING U+0671 alef wasla used in Uthmani Quran!)
NON_ARABIC_EXT_RE = re.compile(
    r"[\u0679\u0688\u0691\u06BA\u06BE\u06D2\u067E\u0686\u0698\u06AF\u06A9\u06CC"
    r"\u06C1\u06C2\u06C3\u06C6\u06CE\u06B5\u0695\u06D5\u067C\u0681\u0685\u0693"
    r"\u0696\u069A\u06A4\u06AB\u06B1\u06B3\u06BB\u06BF\u06D0\u06D3\u06BC\u06CD"
    r"\u06D4\u06EE\u06EF\u06FF\u0750-\u077F]"
)
# Non-Arabic scripts (Devanagari, Bengali, Gurmukhi, Gujarati, Tamil, Telugu, Malayalam, Thai, Cyrillic, CJK, Hangul, Hebrew, Ethiopic, Myanmar, Khmer)
FOREIGN_SCRIPT_RE = re.compile(
    r"[\u0900-\u097F\u0980-\u09FF\u0A00-\u0A7F\u0A80-\u0AFF\u0B00-\u0B7F\u0B80-\u0BFF"
    r"\u0C00-\u0C7F\u0C80-\u0CFF\u0D00-\u0D7F\u0E00-\u0E7F\u0400-\u04FF\u3040-\u30FF"
    r"\u4E00-\u9FFF\uAC00-\uD7AF\u0590-\u05FF\u1200-\u137F\u1000-\u109F\u1780-\u17FF]"
)
ARABIC_CHAR_RE = re.compile(r"[\u0621-\u064A\u0671]")
LATIN_CHAR_RE = re.compile(r"[A-Za-z]")
# Normalize Arabic diacritics/tatweel for reliable matching
ARABIC_DIACRITICS_RE = re.compile(r"[\u0610-\u061A\u064B-\u065F\u0670\u06D6-\u06ED\u0640]")

def normalize_ar(text):
    if not text:
        return ""
    t = ARABIC_DIACRITICS_RE.sub("", text)
    # Normalize Alef variants and Uthmani alef wasla for matching
    t = t.replace("\u0671", "ا").replace("أ", "ا").replace("إ", "ا").replace("آ", "ا")
    t = t.replace("ى", "ي").replace("ؤ", "و").replace("ئ", "ي")
    return t

def strip_hashtags_and_urls(text):
    if not text:
        return ""
    t = HASHTAG_RE.sub(" ", text)
    t = URL_RE.sub(" ", t)
    t = MENTION_RE.sub(" ", t)
    t = re.sub(r"\s+", " ", t).strip()
    return t

FOREIGN_LATIN_RE = re.compile(
    r"\b(pakistan|pakistani|urdu|hindi|punjabi|pashto|sindhi|karachi|lahore|islamabad|"
    r"peshawar|multan|rawalpindi|quetta|faisalabad|gujranwala|sialkot|naat|qawwali|"
    r"molana|maulana|tariq\s+jameel|dawateislami|dawat[\s-]?e[\s-]?islami|madani|"
    r"bangla|bengali|bangladesh|dhaka|kolkata|malayalam|tamil|telugu|deoband|barelvi|"
    r"indonesia|indonesian|malaysia|melayu|ustadz|ceramah|ngaji|sholawat|kajian|"
    r"murottal|tadarus|pengajian|dakwah|santri|pesantren|dzikir|subuh|jumat|syariah|"
    r"merdu|terjemahan|turkce|turkiye|turkish|kurdish|kurtce|kurdi|kuran\s+kerim|"
    r"sohbet|namaz|farsi|persian|iran|iranian|afghan|afghanistan|tajik|uzbek|kazakh|"
    r"somali|quraanka|wacdi|darsi|hausa|yoruba|swahili|bayan|hadees|tilawat[\s-]?e[\s-]?quran|"
    r"dua\s+in\s+urdu|islam\s+in\s+urdu|tarawih\s+merdu|murottal\s+quran|juz\s+amma\s+merdu|"
    r"kajian\s+islam|ceramah\s+singkat|nasyid|noha|majlis\s+aza|marsia|marsiya|manqabat)\b",
    re.IGNORECASE,
)

# Turkish-specific characters (rare in Arabic channels)
TURKISH_CHARS_RE = re.compile(r"[ğşıİĞŞ]")

FOREIGN_AR_KEYWORDS_RAW = (
    r"باكستان|پاکستان|اوردو|اردو|بالاردية|باللغة\s*الاردية|باللغة\s*الفارسية|بالفارسية|"
    r"بالكردية|بالبنغالية|بالاندونيسية|بالملايوية|بالتركية|بالصومالية|السواحلية|هوسا|"
    r"مولانا|سخنراني|مداحي|مناجات|زيارة\s*عاشوراء|زيارت\s*عاشورا|درس\s*كوردي|"
    r"ماموستا|ملا\s*فاتيح|تلاوت|نعت\s*شريف|بيان\s*اردو|نماز|به\s*زبان\s*فارسي|"
    r"قران\s*كريم\s*با\s*ترجمه|ترجمة\s*كردية|قورئان|سورة\s*.*بالكردي|قراءة\s*ايرانية"
)
FOREIGN_AR_RE = re.compile(FOREIGN_AR_KEYWORDS_RAW)

# Strict mixed-channel / non-religious keywords (normalized Arabic + Latin)
# Carefully avoid collisions like "الدوري" (recitation narration), "صلاة العشاء", "سورة النصر"!
MIXED_NON_RELIGIOUS_RE = re.compile(
    r"("
    # News & Politics
    r"اخبار\s*عاجلة|اخر\s*الاخبار|نشرة\s*الاخبار|بث\s*اخباري|اخبار\s*اليوم|اخبار\s*الرياضة|"
    r"اخبار\s*المغرب|اخبار\s*مصر|اخبار\s*السعودية|اخبار\s*الجزائر|اخبار\s*تونس|اخبار\s*العراق|"
    r"اخبار\s*سوريا|اخبار\s*فلسطين|اخبار\s*اليمن|اخبار\s*ليبيا|اخبار\s*السودان|اخبار\s*لبنان|"
    r"الاخبارية|انتخابات|برلمان|مجلس\s*النواب|وزير\s*الخارجية|رئيس\s*الوزراء|الرئيس\s*الامريكي|"
    r"سياسة\s*دولية|تحليل\s*سياسي|اسعار\s*الذهب|سعر\s*الذهب|سعر\s*الدولار|سعر\s*الصرف|"
    r"حالة\s*الطقس|النشرة\s*الجوية|الارصاد\s*الجوية|عاجل\s*:|عاجل\s*\||"
    # Sports
    r"مباراة\s*اليوم|ملخص\s*مباراة|بث\s*مباشر\s*مباراة|اهداف\s*مباراة|نتيجة\s*مباراة|"
    r"الدوري\s*(?:الاسباني|الانجليزي|السعودي|المصري|المغربي|الايطالي|الفرنسي|الالماني|الاوروبي|الممتاز|التونسي|الجزائري|العراقي)|"
    r"دوري\s*ابطال|كاس\s*العالم|كاس\s*افريقيا|كاس\s*اسيا|كاس\s*العرب|"
    r"ريال\s*مدريد|برشلونة|مانشستر\s*سيتي|ليفربول|نادي\s*الاهلي|نادي\s*الزمالك|نادي\s*الهلال|نادي\s*النصر|"
    r"نادي\s*الوداد|نادي\s*الرجاء|رونالدو|ميسي|امبابي|مبابي|محمد\s*صلاح|هالاند|"
    r"كرة\s*القدم|كورة|مصارعة|ملاكمة|كرة\s*السلة|المنتخب\s*المغربي|المنتخب\s*المصري|المنتخب\s*السعودي|"
    # Cooking & Food
    r"طبخ|مطبخ|وصفة\s+|وصفات\s+|مقادير|طريقة\s*عمل|كيكة|حلويات\s+|معجنات|بريوش|مسمن|حرشة|"
    r"طاجين|كسكس|شاورما|بيتزا|برجر|كبسة|مندي|محشي|مكرونة\s*بشاميل|كفتة|بسبوسة|كنافة|بقلاوة|"
    r"تتبيلة|عجينة|تورتة|شيف\s+|اكلات\s*سريعة|اكلات\s*شعبية|فطائر|مملحات|تخزين\s*الطعام|"
    # Gaming
    r"ببجي|فري\s*فاير|ماين\s*كرافت|روبلوكس|فورتنايت|جيمنج|جيمينج|العاب\s*فيديو|قيم\s*بلاي|"
    r"جيم\s*بلاي|تحديث\s*ببجي|شدات\s*ببجي|جواهر\s*فري|بلايستيشن|اكسبوكس|"
    r"\b(?:pubg|free\s*fire|minecraft|roblox|fortnite|gameplay|gaming|valorant|gta\s*5|pes\s*20|fc\s*2[456])\b|"
    # Comedy & Pranks & Challenges
    r"كوميديا|كوميدي|مقالب|مقلب\s+|تحدي\s*الاكل|تحديات\s*مضحكة|نكت\s*مضحكة|اسكتش|سكتش|مواقف\s*مضحكة|"
    r"اضحك\s*حتى|ضحك\s*ومزح|فيديو\s*مضحك|طرائف\s*ومواقف|برنك|prank|"
    # Series, Movies, Music, Dance, Celebs
    r"مسلسل\s+|مسلسلات|فيلم\s*كامل|فيلم\s*جديد|افلام\s*اكشن|افلام\s*رعب|سينما|اغنية|اغاني|كليب\s+|"
    r"فيديو\s*كليب|مهرجان\s*(?:شعبي|جديد|حمو|عصام|ويجز|كريم|عنبة|مسلم)|مهرجانات|"
    r"موسيقي\s*هادئة|موسيقي\s*حزينة|موسيقي\s*تصويرية|راب\s*عربي|طرب\s*اصلي|دندنة|عزف\s*عود|"
    r"عزف\s*بيانو|عزف\s*جيتار|رقص\s*شرقي|راقصة|رقص\s*شعبي|فضيحة\s+|حفل\s*غنائي|كواليس\s*مسلسل|"
    r"تتر\s*مسلسل|حفلة\s*موسيقية|دي\s*جي|dj\s+remix|official\s+music\s+video|official\s+audio|"
    # Tech, Reviews, Crypto, Finance, Beauty, Lifestyle, Horoscopes
    r"مراجعة\s*هاتف|فتح\s*صندوق|ايفون\s*1|سامسونج\s*جالاكسي|شاومي|اندرويد\s*1|تحديث\s*ويندوز|"
    r"تطبيق\s*مجاني|تطبيقات\s*اندرويد|افضل\s*تطبيقات|شروحات\s*تقنية|هواتف\s*ذكية|لابتوب|"
    r"تعلم\s*البرمجة|كورس\s*برمجة|تداول|فوركس|بيتكوين|عملات\s*رقمية|كريبتو|تعدين\s*العملات|"
    r"بورصة|اسهم\s*اليوم|الربح\s*من\s*الانترنت|الربح\s*من\s*اليوتيوب|تطبيقات\s*الربح|"
    r"مكياج|تجميل|عناية\s*بالبشرة|تفتيح\s*البشرة|تطويل\s*الشعر|خلطات\s*طبيعية|موضة|فستان|تنسيق\s*ملابس|"
    r"روتين\s*يومي|روتيني\s*اليومي|فلوق|فلوغ|جولة\s*في\s*بيتي|مشترياتي|دايت|رجيم|تخسيس|نحافة|"
    r"تاروت|ابراج\s*اليوم|برج\s*(?:الحمل|الثور|الجوزاء|السرطان|الاسد|العذراء|الميزان|العقرب|القوس|الجدي|الدلو|الحوت)|"
    r"قراءة\s*الفنجان|توقعات\s*الابراج|مراجعة\s*سيارة|اسعار\s*السيارات|عقارات\s*للبيع|شقة\s*للبيع|"
    r"شروط\s*الربح|زيادة\s*متابعين|زيادة\s*مشاهدات|تصميم\s*فوتوشوب|مونتاج\s*فيديو|"
    r"فيلم\s*هندي|مسلسل\s*تركي|مسلسل\s*رمضان|مسلسل\s*مصري|مسلسل\s*سوري|ملخص\s*فيلم|ملخص\s*مسلسل"
    r")",
    re.IGNORECASE,
)

# Channel-name specific mixed terms (even stricter than video titles)
MIXED_CHANNEL_NAME_RE = re.compile(
    r"(طبخ|مطبخ|وصفات|حلويات|شيف|ببجي|جيمنج|جيمينج|العاب|gaming|games|كوميدي|مقالب|"
    r"مسلسلات|افلام|سينما|اغاني|موسيقي|مهرجانات|تاروت|ابراج|مكياج|موضة|فاشون|"
    r"تكنولوجيا|تقنية|شروحات\s*تقنية|هواتف|برمجة|تداول|فوركس|كريبتو|بيتكوين|"
    r"كورة|رياضة|سبورت|sport|news|اخبار|سيارات|فلوق|فلوغ|تخسيس|دايت|رجيم|روتين|عقارات|مشاهير|ترند)",
    re.IGNORECASE,
)

# Direct religious content regex (applied to NORMALIZED, HASHTAG-STRIPPED titles!)
RELIGIOUS_RAW = (
    r"قران|القران|سورة|سوره|ايه\s+|اية\s+|ايات|تلاوة|تلاوه|تلاوات|ترتيل|مرتل|تجويد|مجود|"
    r"حفص|ورش|قالون|الدوري\s*عن|السوسي|شعبة|البزي|قنبل|الكسائي|خلف\s*عن\s*حمزة|روح\s*عن|رويس\s*عن|"
    r"القراءات\s*العشر|القراءات\s*السبع|مصحف|المصحف|قارئ|القارئ|مقرئ|المقرئ|قراءة\s*خاشعة|قراءة\s*هادئة|"
    r"الشيخ|شيخ\s+|الامام|مسجد|جامع|الحرم\s*المكي|الحرم\s*المدني|المسجد\s*الحرام|المسجد\s*النبوي|"
    r"المسجد\s*الاقصي|الاقصي|خطبة|خطبه|خطب|منبر|الجمعة|جمعه|"
    r"صلاة|صلاه|الصلاة|الفجر|الظهر|العصر|صلاة\s*المغرب|العشاء|التراويح|التهجد|الوتر|قيام\s*الليل|"
    r"الشفع|الضحي|الاستخارة|الكسوف|الخسوف|الاستسقاء|الجنازة|اذان|الاذان|مؤذن|اقامة\s*الصلاة|"
    r"دعاء|الدعاء|ادعية|الادعية|اذكار|الاذكار|ذكر\s*الله|الذكر|استغفار|الاستغفار|استغفر\s*الله|"
    r"تسبيح|التسبيح|تهليل|تكبير|تكبيرات|حوقلة|الحوقلة|باقيات\s*صالحات|اذكر\s*الله|الصلاة\s*علي\s*النبي|"
    r"اللهم|يارب|يا\s*رب|يا\s*الله|سبحان\s*الله|الحمد\s*لله|لا\s*اله\s*الا\s*الله|الله\s*اكبر|"
    r"لا\s*حول\s*ولا\s*قوة|حسبنا\s*الله|رضيت\s*بالله|استعيذ|اعوذ\s*بالله|بسم\s*الله|"
    r"رقية|رقيه|الرقية|تحصين|التحصين|ابطال\s*السحر|حرق\s*الجن|العين\s*والحسد|ايات\s*الشفاء|"
    r"ايات\s*السكينة|ايات\s*الرزق|ايات\s*الطمانينة|ايات\s*الحفظ|ايات\s*التثبيت|ايات\s*النوم|"
    r"تفسير|التفسير|تدبر|تأملات\s*قرانية|تاملات\s*قرانية|خواطر\s*قرانية|خواطر\s*ايمانية|خواطر\s*دينية|"
    r"معاني\s*القران|اعراب\s*القران|اعجاز\s*القران|بلاغة\s*القران|اسباب\s*النزول|علوم\s*القران|"
    r"غريب\s*القران|متشابهات\s*القران|وقف\s*وابتداء|مخارج\s*الحروف|صفات\s*الحروف|احكام\s*النون|احكام\s*الميم|احكام\s*المدود|"
    r"حديث|الحديث|احاديث|الاحاديث|البخاري|صحيح\s*مسلم|الترمذي|ابو\s*داود|النسائي|ابن\s*ماجه|"
    r"الموطا|مسند\s*احمد|رياض\s*الصالحين|الاربعين\s*النووية|بلوغ\s*المرام|عمدة\s*الاحكام|مصطلح\s*الحديث|"
    r"السنة\s*النبوية|اهل\s*السنة|سنن\s*مهجورة|تخريج\s*الحديث|شمائل\s*النبي|الشمائل\s*المحمدية|"
    r"السيرة|سيرة\s*النبي|سيرة\s*الرسول|النبي|الرسول|ﷺ|صلي\s*الله\s*عليه\s*وسلم|عليه\s*الصلاة\s*والسلام|"
    r"سيدنا\s*(?:محمد|ابراهيم|موسي|عيسي|يوسف|نوح|يونس|سليمان|داود|ايوب|ادم|يعقوب|اسماعيل|اسحاق|هود|صالح|شعيب|لوط|زكريا|يحيي|ابو\s*بكر|عمر|عثمان|علي|خالد|بلال|حمزة)|"
    r"الصحابة|الصحابي|التابعين|غزوة|غزوات|الهجرة\s*النبوية|الاسراء\s*والمعراج|صلح\s*الحديبية|فتح\s*مكة|"
    r"الرحيق\s*المختوم|قصص\s*الانبياء|قصة\s*نبي|قصص\s*الصحابة|قصص\s*القران|قصص\s*دينية|قصص\s*اسلامية|قصص\s*التائبين|قصص\s*الصالحين|"
    r"فقه|الفقه|فتوي|فتاوي|مفتي|المفتي|افتاء|الافتاء|احكام\s*(?:الصلاة|الصيام|الطهارة|الوضوء|الغسل|التيمم|الزكاة|الحج|العمرة|المواريث|الجنازة|الاضحية|العقيقة|الطلاق|الزواج|النكاح|البيوع|الربا|الحيض|النفاس|المسافر|المعاملات|الشريعة)|"
    r"اصول\s*الفقه|القواعد\s*الفقهية|الفرائض|المواريث|المالكي|الشافعي|الحنفي|الحنبلي|زاد\s*المستقنع|مختصر\s*خليل|ابن\s*عاشر|منهج\s*السالكين|نور\s*الايضاح|ابي\s*شجاع|منهاج\s*الطالبين|"
    r"عقيدة|العقيدة|توحيد|التوحيد|الواسطية|الطحاوية|الاصول\s*الثلاثة|كشف\s*الشبهات|لمعة\s*الاعتقاد|نواقض\s*الاسلام|القواعد\s*الاربع|كتاب\s*التوحيد|التدمرية|الحموية|الايمان\s*بالله|اسماء\s*الله\s*الحسني|"
    r"الاسلام|اسلامي|اسلامية|ديني|دينية|شرعي|شرعية|العلم\s*الشرعي|طالب\s*علم|طلب\s*العلم|دعوة|الدعوة|الدعاة|العلماء|المسلم|المسلمين|المسلمة|المومنين|المؤمنين|"
    r"تحفيظ|حفظ\s*القران|تسميع|مقراة|اجازة\s*قرانية|تلقين|القاعدة\s*النورانية|نور\s*البيان|القاعدة\s*البغدادية|تحفة\s*الاطفال|الجزرية|الشاطبية|الدرة|البيقونية|الاجرومية|الفية\s*ابن\s*مالك|"
    r"محاضرة|محاضرات|موعظة|مواعظ|تذكير|تذكرة|درس\s+|دروس\s+|شرح\s*(?:كتاب|متن|منظومة|صحيح|سنن|رياض|الاربعين|بلوغ|عمدة|زاد|مختصر|رسالة|الورقات|تفسير|سورة|اية|حديث)|"
    r"رقائق|تزكية|التزكية|اعمال\s*القلوب|التوكل\s*علي\s*الله|حسن\s*الظن\s*بالله|الرضا\s*بالقضاء|الصبر\s*علي\s*البلاء|الاخلاص|التقوي|الورع|الزهد|الخوف\s*من\s*الله|الرجاء|محبة\s*الله|"
    r"التوبة|التوبه|الاستقامة|الثبات|الهداية|نور\s*الهداية|طريق\s*الجنة|الجنة|النار|جهنم|الاخرة|القبر|الموت|يوم\s*القيامة|الصراط|الميزان|الشفاعة|علامات\s*الساعة|الملائكة|الشياطين|ابليس|"
    r"رمضان|صيام|الصيام|السحور|الافطار|ليلة\s*القدر|العشر\s*الاواخر|زكاة|الزكاة|صدقة|الصدقة|الصدقة\s*الجارية|الانفاق\s*في\s*سبيل\s*الله|"
    r"الحج|مناسك\s*الحج|العمرة|مناسك\s*العمرة|يوم\s*عرفة|عرفة|ذي\s*الحجة|التروية|عيد\s*الفطر|عيد\s*الاضحي|عاشوراء|المولد\s*النبوي|شعبان|رجب|محرم|"
    r"بر\s*الوالدين|عقوق\s*الوالدين|صلة\s*الرحم|حق\s*الجار|اكرام\s*اليتيم|الغيبة|النميمة|حفظ\s*اللسان|غض\s*البصر|الحجاب|النقاب|العفة|العفاف|الفاحشة|الزنا|الربا|الحلال\s*والحرام|الكبائر|الذنوب|المعاصي|الاستعانة\s*بالله|الذنب|المغفرة|رحمة\s*الله|فضل\s*الله|نعمة\s*الله|شكر\s*الله|"
    r"ابتهال|ابتهالات|تواشيح|انشودة|اناشيد|نشيد\s*(?:ديني|اسلامي|بدون\s*موسيقي|بدون\s*ايقاع)|انشاد\s*ديني|مديح|مدائح\s*نبوية|صلوات\s*علي\s*النبي|قصيدة\s*دينية|مناجاة|"
    r"جزء\s*عم|جزء\s*تبارك|جزء\s*قد\s*سمع|الجزء\s*\d+|الحزب\s*\d+|ربع\s*\d+|اية\s*الكرسي|المعوذتين|المعوذات|الفاتحة|البقرة|ال\s*عمران|الكهف|الاسراء|الواقعة|الرحمن|الملك|يس|يوسف|مريم|طه|الانبياء|الزمر|غافر|فصلت|الحجر|الفتح|الحديد|الحشر|القيامة|المزمل|المدثر|النبا|النازعات|"
    r"خشوع|خاشعة|خاشع|مبكية|تبكي\s*القلوب|تريح\s*القلب|طمأنينة|طمانينة|سكينة|السكينة|هدوء\s*النفس|مقام\s*(?:الصبا|البيات|الرست|النهاوند|الحجاز|السيكاه|الكرد|العجم)|"
    r"الله\s*تعالي|ربنا|عز\s*وجل|جل\s*جلاله|تبارك\s*وتعالي|رحمه\s*الله|حفظه\s*الله|قال\s*الله|قال\s*النبي|قال\s*الرسول|فتوي\s*ابن|ابن\s*باز|ابن\s*عثيمين|الالباني|الفوزان|ابن\s*تيمية|ابن\s*القيم|الشعراوي|النابلسي|المنشاوي|الحصري|عبد\s*الباسط|مصطفي\s*اسماعيل|الطبلاوي|العفاسي|السديس|الشريم|المعيقلي|الدوسري|القطامي|الغامدي|ادريس\s*ابكر|ماهر\s*المعيقلي|عثمان\s*الخميس|بدر\s*المشاري|سعيد\s*الكملي|عمر\s*عبد\s*الكافي|محمد\s*حسان|الحويني|يعقوب|العدوي|سمير\s*مصطفي|الراشد|الشقيري|المغامسي|الجبيلان|العريفي|القرني|العوضي|الطريفي|الكشري|البنا|البهتيمي|الرفعت|غلوش|النقشبندي|طوبار|الفشني|"
    r"مسالة\s*فقهية|سؤال\s*وجواب\s*شرعي|الفرق\s*بين\s*.*في\s*الاسلام|ما\s*حكم\s+|هل\s*يجوز|حكم\s*(?:من|ترك|اكل|شرب|لبس|صيام|صلاة|دفع|قراءة|سماع|الاستماع|استعمال|العمل|الزواج|الطلاق|النذر|الحلف|اليمين|الغيبة|الكذب|النوم|الوضوء|الزكاة|الصدقة|الاحتفال|التهنئة|الدعاء|السفر|الجمع|القصر)|"
    r"كفارة|فدية|نذر|يمين|عقيقة|اضحية|مسجد|جامع|مصحف|مكة|المدينة\s*المنورة|الحرم|الكعبة|الطواف|السعي|زمزم|الصفا\s*والمروة|الروضة\s*الشريفة|الاذكار|الصباح\s*والمساء|الداء\s*والدواء|مدارج\s*السالكين|الوابل\s*الصيب|الفوائد|زاد\s*المعاد|حلية\s*طالب\s*العلم|الكبائر|تلبيس\s*ابليس|الاسلام\s*سؤال\s*وجواب|دعوة\s*الي\s*الله|الامر\s*بالمعروف|النهي\s*عن\s*المنكر|البدعة|الشرك|النفاق|الرياء|الكبر|التواضع|الحياء|الصبر|الشكر|اليقين|الخلافة\s*الراشدة|الخلفاء\s*الراشدين|الاندلس\s*الاسلامية|الفتوحات\s*الاسلامية|معركة\s*(?:بدر|احد|الخندق|حنين|تبوك|اليرموك|القادسية|حطين|عين\s*جالوت)|"
    r"القران\s*الكريم|المعجزة|السماوات\s*والارض|يوم\s*الحساب|البرزخ|النفخ\s*في\s*الصور|الحوض|البعث|النشور|الجنة\s*والنار|المجاهدين\s*في\s*سبيل|القرءان|تلاوتي|ختم\s*القران|الختمة|سورة\s*\w+|"
    r"قال\s*الامام|قال\s*الشيخ|شرح\s*حديث|شرح\s*اية|معني\s*قوله\s*تعالي|قوله\s*تعالي|في\s*قوله\s*تعالي|من\s*سورة|من\s*الاية|آية|اية|تراويح|تهجد|سحور|صائم|فطر|تصدق|صدقات|وقف\s*اسلامي|صدقه\s*جاريه|اربعين\s*النوويه|خطبه\s*الجمعه|المسجد\s*العتيق|دار\s*القران|مركز\s*تحفيظ|معهد\s*شرعي"
)
RELIGIOUS_TITLE_RE = re.compile(RELIGIOUS_RAW, re.IGNORECASE)

# Subcategory rules (normalized text)
SUBCATEGORY_RULES = [
    ("تلاوة القرآن", re.compile(r"(تلاوة|تلاوات|قراءة\s*خاشعة|قراءة\s*هادئة|ترتيل|مرتل|سورة|القارئ|المقرئ|المصحف|حفص|ورش|قالون|مقام\s*(?:الصبا|البيات|الرست|النهاوند|الحجاز|السيكاه|الكرد))")),
    ("تحفيظ وتجويد", re.compile(r"(تحفيظ|حفظ\s*القران|تجويد|تسميع|مقراة|اجازة|تلقين|مخارج\s*الحروف|تصحيح\s*التلاوة|تحفة\s*الاطفال|الجزرية|الشاطبية|القاعدة\s*النورانية|نور\s*البيان)")),
    ("خطب الجمعة", re.compile(r"(خطبة|خطب\s*الجمعة|خطب\s*دينية|منبر|خطبة\s*العيد)")),
    ("دعاء وأذكار ورقية", re.compile(r"(دعاء|ادعية|اذكار|رقية|استغفار|تسبيح|قنوت|تهليل|حوقلة|اذان)")),
    ("تفسير القرآن", re.compile(r"(تفسير|تدبر|تاملات\s*قرانية|خواطر\s*قرانية|معاني\s*القران|اعراب\s*القران|اسباب\s*النزول)")),
    ("الحديث والسنة", re.compile(r"(حديث|احاديث|البخاري|صحيح\s*مسلم|رياض\s*الصالحين|الاربعين\s*النووية|مصطلح\s*الحديث|السنة\s*النبوية|بلوغ\s*المرام|عمدة\s*الاحكام)")),
    ("السيرة النبوية", re.compile(r"(السيرة|سيرة\s*النبي|قصص\s*الانبياء|قصص\s*الصحابة|الصحابة|الشمائل|الغزوات|الرحيق\s*المختوم)")),
    ("الفقه والفتاوى", re.compile(r"(فقه|فتوي|فتاوي|احكام|الصيام|الزكاة|الحج|العمرة|المالكي|الشافعي|الحنفي|الحنبلي|زاد\s*المستقنع|مختصر\s*خليل)")),
    ("العقيدة", re.compile(r"(عقيدة|توحيد|الطحاوية|الواسطية|الاصول\s*الثلاثة|كتاب\s*التوحيد|نواقض\s*الاسلام|كشف\s*الشبهات|اسماء\s*الله)")),
    ("ابتهالات وأناشيد", re.compile(r"(ابتهال|ابتهالات|تواشيح|انشودة|اناشيد|مدائح\s*نبوية|مديح|انشاد)")),
    ("دروس ومحاضرات دينية", re.compile(r"(درس|دروس|محاضرة|محاضرات|موعظة|مواعظ|تذكير|مسجد|جامع|رقائق|شرح\s*كتاب)")),
]


def load_json(path, default):
    if os.path.exists(path):
        with open(path, "r", encoding="utf-8") as fh:
            return json.load(fh)
    return default


def save_json(path, data):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as fh:
        json.dump(data, fh, ensure_ascii=False, indent=2)
    os.replace(tmp, path)


def load_excluded_sets():
    """Load ALL 44,224 app IDs (all assets/*.json except batch_10 + aq1.txt) + 9,446 removed PK IDs."""
    app_ids = set()
    for f in sorted(glob.glob(os.path.join(ASSETS_DIR, "*.json"))):
        if os.path.abspath(f) == os.path.abspath(OUTPUT_FILE):
            continue
        with open(f, "r", encoding="utf-8") as fh:
            data = json.load(fh)
        if isinstance(data, list):
            for x in data:
                if isinstance(x, dict):
                    cid = (x.get("id") or x.get("channelId") or x.get("channel_id") or "").strip()
                    if CHANNEL_ID_RE.match(cid):
                        app_ids.add(cid)
    if os.path.exists(AQ1_FILE):
        with open(AQ1_FILE, "r", encoding="utf-8", errors="ignore") as fh:
            for line in fh:
                parts = line.strip().split(";")
                if len(parts) >= 2 and CHANNEL_ID_RE.match(parts[1].strip()):
                    app_ids.add(parts[1].strip())

    pk_ids = set()
    if os.path.exists(REMOVED_PK_FILE):
        with open(REMOVED_PK_FILE, "r", encoding="utf-8", errors="ignore") as fh:
            for line in fh:
                s = line.strip()
                if CHANNEL_ID_RE.match(s):
                    pk_ids.add(s)

    rej_ids = set()
    if os.path.exists(REJECTED_FILE):
        with open(REJECTED_FILE, "r", encoding="utf-8", errors="ignore") as fh:
            for line in fh:
                s = line.strip()
                if CHANNEL_ID_RE.match(s):
                    rej_ids.add(s)

    return app_ids, pk_ids, rej_ids


def append_rejected_ids(new_ids):
    if not new_ids:
        return
    os.makedirs(STATE_DIR, exist_ok=True)
    with open(REJECTED_FILE, "a", encoding="utf-8") as fh:
        for cid in sorted(new_ids):
            fh.write(cid + "\n")


def acquire_lock():
    os.makedirs(STATE_DIR, exist_ok=True)
    fh = open(LOCK_FILE, "a+")
    try:
        fcntl.flock(fh.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        fh.close()
        raise RuntimeError(f"Another runner holds lock: {LOCK_FILE}")
    fh.seek(0)
    fh.truncate()
    fh.write(f"pid={os.getpid()} started={datetime.datetime.now(datetime.timezone.utc).isoformat()}\n")
    fh.flush()
    return fh


def extract_cids_and_names(obj, out_map):
    if isinstance(obj, dict):
        # channelRenderer
        cr = obj.get("channelRenderer")
        if isinstance(cr, dict):
            cid = cr.get("channelId", "")
            if CHANNEL_ID_RE.match(cid):
                title = cr.get("title", {}).get("simpleText") or ""
                if not title:
                    runs = cr.get("title", {}).get("runs") or []
                    title = "".join(r.get("text", "") for r in runs)
                out_map.setdefault(cid, title.strip())
        # videoRenderer
        vr = obj.get("videoRenderer")
        if isinstance(vr, dict):
            owner_runs = vr.get("ownerText", {}).get("runs") or vr.get("longBylineText", {}).get("runs") or []
            for run in owner_runs:
                cid = run.get("navigationEndpoint", {}).get("browseEndpoint", {}).get("browseId", "")
                if CHANNEL_ID_RE.match(cid):
                    out_map.setdefault(cid, run.get("text", "").strip())
        # compactVideoRenderer (watch-page related!)
        cvr = obj.get("compactVideoRenderer")
        if isinstance(cvr, dict):
            runs = cvr.get("longBylineText", {}).get("runs") or cvr.get("shortBylineText", {}).get("runs") or []
            for run in runs:
                cid = run.get("navigationEndpoint", {}).get("browseEndpoint", {}).get("browseId", "")
                if CHANNEL_ID_RE.match(cid):
                    out_map.setdefault(cid, run.get("text", "").strip())
        # channelId / browseId fallback
        cid_val = obj.get("channelId")
        if isinstance(cid_val, str) and CHANNEL_ID_RE.match(cid_val):
            out_map.setdefault(cid_val, "")
        be = obj.get("browseEndpoint")
        if isinstance(be, dict):
            bid = be.get("browseId", "")
            if isinstance(bid, str) and CHANNEL_ID_RE.match(bid):
                out_map.setdefault(bid, "")
        for v in obj.values():
            extract_cids_and_names(v, out_map)
    elif isinstance(obj, list):
        for item in obj:
            extract_cids_and_names(item, out_map)


def find_all_continuation_tokens(obj, out):
    if isinstance(obj, dict):
        cir = obj.get("continuationItemRenderer")
        if isinstance(cir, dict):
            tok = cir.get("continuationEndpoint", {}).get("continuationCommand", {}).get("token")
            if tok:
                out.append(tok)
        for v in obj.values():
            find_all_continuation_tokens(v, out)
    elif isinstance(obj, list):
        for item in obj:
            find_all_continuation_tokens(item, out)


def search_youtube_deep(query, mode="channels", max_pages=10, gl="SA", timeout=12):
    """Deep YouTube search with continuation token chaining (fixed Origin/Referer/Cookie headers)."""
    sp = SP_MODES.get(mode, "")
    q_enc = urllib.parse.quote(query)
    url = f"https://www.youtube.com/results?search_query={q_enc}&hl=ar"
    if sp:
        url += f"&sp={sp}"
    cookie = f"CONSENT=YES+cb.20210328-17-p0.en+FX+999; PREF=hl=ar&gl={gl}"
    hdrs = {
        "User-Agent": USER_AGENT,
        "Accept-Language": "ar,ar-SA;q=0.9,en;q=0.5",
        "Cookie": cookie,
    }
    out = {}
    status = 200
    try:
        with urllib.request.urlopen(urllib.request.Request(url, headers=hdrs), timeout=timeout) as resp:
            page_html = resp.read().decode("utf-8", errors="ignore")
    except urllib.error.HTTPError as e:
        return {}, e.code
    except Exception:
        return {}, -1

    m = re.search(r"var ytInitialData\s*=\s*(\{.*?\});\s*</script>", page_html, re.DOTALL)
    key_m = re.search(r'"INNERTUBE_API_KEY":"([^"]+)"', page_html)
    ver_m = re.search(r'"INNERTUBE_CLIENT_VERSION":"([^"]+)"', page_html)

    tok = None
    seen_toks = set()
    if m:
        try:
            data = json.loads(m.group(1))
            extract_cids_and_names(data, out)
            toks = []
            find_all_continuation_tokens(data, toks)
            tok = toks[-1] if toks else None
        except Exception:
            pass

    if not out:
        for cid in re.findall(r'"browseId":"(UC[A-Za-z0-9_-]{22})"', page_html):
            out.setdefault(cid, "")

    api_key = key_m.group(1) if key_m else None
    client_ver = ver_m.group(1) if ver_m else "2.20261222.00.00"
    page = 1
    while page < max_pages and tok and api_key and tok not in seen_toks:
        seen_toks.add(tok)
        page += 1
        time.sleep(0.08 + random.random() * 0.10)
        payload = json.dumps({
            "context": {
                "client": {
                    "hl": "ar",
                    "gl": gl,
                    "clientName": "WEB",
                    "clientVersion": client_ver,
                }
            },
            "continuation": tok,
        }).encode("utf-8")
        c_req = urllib.request.Request(
            f"https://www.youtube.com/youtubei/v1/search?key={api_key}",
            data=payload,
            headers={
                "User-Agent": USER_AGENT,
                "Content-Type": "application/json",
                "Accept-Language": "ar,en;q=0.5",
                "Origin": "https://www.youtube.com",
                "Referer": url,
                "Cookie": cookie,
            },
            method="POST",
        )
        try:
            with urllib.request.urlopen(c_req, timeout=timeout) as c_resp:
                c_data = json.loads(c_resp.read().decode("utf-8", errors="ignore"))
            extract_cids_and_names(c_data, out)
            toks = []
            find_all_continuation_tokens(c_data, toks)
            tok = toks[-1] if toks else None
        except urllib.error.HTTPError as e:
            if e.code == 429:
                status = 429
            break
        except Exception:
            break

    return out, status


def crawl_related_from_video(video_id, gl="SA", timeout=10):
    """Extract related channel IDs from a YouTube video watch page."""
    url = f"https://www.youtube.com/watch?v={video_id}&hl=ar"
    hdrs = {
        "User-Agent": USER_AGENT,
        "Accept-Language": "ar,en;q=0.5",
        "Cookie": f"CONSENT=YES+cb.20210328-17-p0.en+FX+999; PREF=hl=ar&gl={gl}",
    }
    try:
        with urllib.request.urlopen(urllib.request.Request(url, headers=hdrs), timeout=timeout) as resp:
            page_html = resp.read().decode("utf-8", errors="ignore")
    except urllib.error.HTTPError as e:
        return {}, e.code
    except Exception:
        return {}, -1
    out = {}
    m = re.search(r"var ytInitialData\s*=\s*(\{.*?\});\s*</script>", page_html, re.DOTALL)
    if m:
        try:
            data = json.loads(m.group(1))
            extract_cids_and_names(data, out)
        except Exception:
            pass
    if not out:
        for cid in re.findall(r'"browseId":"(UC[A-Za-z0-9_-]{22})"', page_html):
            out.setdefault(cid, "")
    return out, 200


def parse_iso_utc(s):
    if not s:
        return None
    try:
        if s.endswith("Z"):
            s = s[:-1] + "+00:00"
        dt = datetime.datetime.fromisoformat(s)
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=datetime.timezone.utc)
        return dt.astimezone(datetime.timezone.utc)
    except Exception:
        return None


def evaluate_titles_and_name(author_name, raw_titles, sample_descs=None):
    """
    Core strict Arabic + non-mixed + hashtag-stripped religious ratio evaluator.
    Returns (decision, religious_ratio, mixed_count, relig_count, checked_count)
      decision in: 'accept', 'borderline', or rejection reason string.
    """
    clean_name = strip_hashtags_and_urls(author_name)
    norm_name = normalize_ar(clean_name)

    clean_titles = [strip_hashtags_and_urls(t) for t in raw_titles]
    clean_titles = [t for t in clean_titles if t]
    n = len(clean_titles)
    if n < MIN_VIDEOS:
        return "lt_5_videos", 0.0, 0, 0, n

    combined_text = clean_name + "\n" + "\n".join(clean_titles)
    desc_text = "\n".join(sample_descs[:5]) if sample_descs else ""
    full_check = combined_text + ("\n" + desc_text if desc_text else "")

    # Rule 1a: Urdu / Persian / Pashto / Kurdish / Sindhi extended Arabic script
    if len(NON_ARABIC_EXT_RE.findall(clean_name)) >= 1:
        return "non_arab_ext_script_name", 0.0, 0, 0, n
    ext_title_hits = sum(1 for t in clean_titles if NON_ARABIC_EXT_RE.search(t))
    if ext_title_hits >= 2 or len(NON_ARABIC_EXT_RE.findall(full_check)) >= 3:
        return "non_arab_ext_script", 0.0, 0, 0, n

    # Rule 1b: Other foreign scripts (Bengali, Hindi, Cyrillic, CJK, Hebrew, etc.)
    if len(FOREIGN_SCRIPT_RE.findall(clean_name)) >= 1:
        return "foreign_script_name", 0.0, 0, 0, n
    if len(FOREIGN_SCRIPT_RE.findall(combined_text)) >= 3:
        return "foreign_script", 0.0, 0, 0, n

    # Rule 1c: Turkish characters
    if len(TURKISH_CHARS_RE.findall(clean_name)) >= 1 or len(TURKISH_CHARS_RE.findall(combined_text)) >= 3:
        return "turkish_script", 0.0, 0, 0, n

    # Rule 1d: Foreign religious/country keywords
    norm_full = normalize_ar(full_check)
    if FOREIGN_AR_RE.search(norm_name) or FOREIGN_LATIN_RE.search(clean_name):
        return "foreign_keyword_name", 0.0, 0, 0, n
    foreign_title_hits = sum(
        1 for t in clean_titles
        if FOREIGN_AR_RE.search(normalize_ar(t)) or FOREIGN_LATIN_RE.search(t)
    )
    if foreign_title_hits >= 2:
        return "foreign_keyword_titles", 0.0, 0, 0, n
    if FOREIGN_AR_RE.search(normalize_ar(desc_text)) or len(FOREIGN_LATIN_RE.findall(desc_text)) >= 2:
        return "foreign_keyword_desc", 0.0, 0, 0, n

    # Rule 1e: Arabic dominance on channel name AND titles (hashtag-stripped!)
    name_ar = len(ARABIC_CHAR_RE.findall(clean_name))
    name_lat = len(LATIN_CHAR_RE.findall(clean_name))
    if name_ar < 2:
        return "name_not_arabic", 0.0, 0, 0, n
    if name_lat >= 8 and name_lat > name_ar * 2.0:
        return "name_latin_dominant", 0.0, 0, 0, n

    ar_title_count = 0
    total_ar = name_ar
    total_lat = name_lat
    for t in clean_titles:
        ta = len(ARABIC_CHAR_RE.findall(t))
        tl = len(LATIN_CHAR_RE.findall(t))
        total_ar += ta
        total_lat += tl
        if ta >= 6 and ta >= tl * 0.9:
            ar_title_count += 1
    if ar_title_count / n < 0.70:
        return "titles_not_arabic_dominant", 0.0, 0, 0, n
    if total_ar < 40 or (total_lat > total_ar * 0.85):
        return "overall_not_arabic", 0.0, 0, 0, n

    # Rule 4: Mixed-channel rejection (news, sports, cooking, gaming, comedy, series, music, politics, tech, lifestyle)
    if MIXED_CHANNEL_NAME_RE.search(norm_name):
        return "mixed_channel_name", 0.0, 0, 0, n

    mixed_count = 0
    relig_count = 0
    for t in clean_titles:
        nt = normalize_ar(t)
        is_mixed = bool(MIXED_NON_RELIGIOUS_RE.search(nt))
        if is_mixed:
            mixed_count += 1
            # Do NOT count as religious even if it has a religious word/hashtag!
            continue
        if RELIGIOUS_TITLE_RE.search(nt):
            relig_count += 1

    # Strict mixed rejection: >=2 mixed titles or >=15% mixed
    if mixed_count >= 2 or (mixed_count / n >= 0.15):
        return "mixed_channel_content", relig_count / n, mixed_count, relig_count, n

    ratio = relig_count / n
    if ratio >= ACCEPT_RATIO:
        return "accept", ratio, mixed_count, relig_count, n
    if ratio >= BORDERLINE_RATIO:
        return "borderline", ratio, mixed_count, relig_count, n
    return "religious_ratio_lt_70", ratio, mixed_count, relig_count, n


def deep_check_channel_videos(channel_id, author_name, timeout=10):
    """Only called for borderline channels (70%-80%). Extracts up to ~30 video titles from /videos."""
    url = f"https://www.youtube.com/channel/{channel_id}/videos?hl=ar"
    hdrs = {
        "User-Agent": USER_AGENT,
        "Accept-Language": "ar,en;q=0.5",
        "Cookie": "CONSENT=YES+cb.20210328-17-p0.en+FX+999; PREF=hl=ar&gl=SA",
    }
    try:
        with urllib.request.urlopen(urllib.request.Request(url, headers=hdrs), timeout=timeout) as resp:
            page_html = resp.read().decode("utf-8", errors="ignore")
    except urllib.error.HTTPError as e:
        return "retry" if e.code == 429 else "deep_fetch_failed", 0.0, 0
    except Exception:
        return "retry", 0.0, 0

    m = re.search(r"var ytInitialData\s*=\s*(\{.*?\});\s*</script>", page_html, re.DOTALL)
    if not m:
        return "deep_no_data", 0.0, 0
    try:
        data = json.loads(m.group(1))
    except Exception:
        return "deep_parse_error", 0.0, 0

    titles = []
    def walk(obj):
        if isinstance(obj, dict):
            vr = obj.get("videoRenderer")
            if isinstance(vr, dict):
                t = vr.get("title", {}).get("simpleText") or ""
                if not t:
                    runs = vr.get("title", {}).get("runs") or []
                    t = "".join(r.get("text", "") for r in runs)
                if t.strip():
                    titles.append(t.strip())
            rr = obj.get("reelItemRenderer")
            if isinstance(rr, dict):
                t = rr.get("headline", {}).get("simpleText") or ""
                if t.strip():
                    titles.append(t.strip())
            for v in obj.values():
                walk(v)
        elif isinstance(obj, list):
            for v in obj:
                walk(v)

    walk(data)
    # Deduplicate preserving order, cap at 30
    seen = set()
    uniq = []
    for t in titles:
        if t not in seen:
            seen.add(t)
            uniq.append(t)
    uniq = uniq[:30]
    if len(uniq) < MIN_VIDEOS:
        return "deep_lt_5_videos", 0.0, len(uniq)
    decision, ratio, mixed_c, relig_c, checked = evaluate_titles_and_name(author_name, uniq, None)
    if decision == "accept":
        return "accept", ratio, checked
    return f"deep_{decision}", ratio, checked


def verify_channel_rss(cid, fallback_name, source_query, mode, subcat_hint, now_utc):
    """
    Fetch and strictly verify a channel's RSS feed.
    Returns (status_tag, payload_or_reason)
      status_tag in: 'accepted', 'rejected', 'transient'
    """
    url = f"https://www.youtube.com/feeds/videos.xml?channel_id={cid}"
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": USER_AGENT,
            "Accept": "application/atom+xml,application/xml;q=0.9,*/*;q=0.8",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=11) as resp:
            raw = resp.read()
    except urllib.error.HTTPError as e:
        if e.code == 429 or e.code in (500, 502, 503, 504):
            return "transient", f"http_{e.code}"
        if e.code == 404:
            return "rejected", "rss_404_dead"
        return "rejected", f"rss_http_{e.code}"
    except Exception:
        return "transient", "rss_timeout_or_net"

    try:
        root = ET.fromstring(raw)
    except Exception:
        return "rejected", "rss_invalid_xml"

    ns = {
        "atom": "http://www.w3.org/2005/Atom",
        "yt": "http://www.youtube.com/xml/schemas/2015",
        "media": "http://search.yahoo.com/mrss/",
    }
    author_name = (
        root.findtext("atom:author/atom:name", "", ns)
        or root.findtext("atom:title", "", ns)
        or fallback_name
    ).strip()
    entries = root.findall("atom:entry", ns)
    if len(entries) < MIN_VIDEOS:
        return "rejected", "lt_5_videos"

    # Sort / take up to latest 15 videos
    parsed_entries = []
    for e in entries:
        pub = parse_iso_utc(e.findtext("atom:published", "", ns))
        t = html_lib.unescape((e.findtext("atom:title", "", ns) or "").strip())
        vid = (e.findtext("yt:videoId", "", ns) or "").strip()
        d = ""
        mg = e.find("media:group", ns)
        if mg is not None:
            d = html_lib.unescape((mg.findtext("media:description", "", ns) or "").strip()[:300])
        if pub is not None and t:
            parsed_entries.append((pub, t, vid, d))

    if len(parsed_entries) < MIN_VIDEOS:
        return "rejected", "lt_5_valid_entries"

    parsed_entries.sort(key=lambda x: x[0], reverse=True)
    latest = parsed_entries[:MAX_RSS_VIDEOS]
    newest_dt = latest[0][0]
    days_since_last = (now_utc - newest_dt).total_seconds() / 86400.0
    if days_since_last < 0:
        days_since_last = 0.0

    # Rule 6: <= 180 days since last video
    if days_since_last > MAX_DAYS_OLD:
        return "rejected", "inactive_gt_180d"

    titles = [x[1] for x in latest]
    descs = [x[3] for x in latest if x[3]]
    latest_vid = latest[0][2]

    decision, ratio, mixed_c, relig_c, checked = evaluate_titles_and_name(author_name, titles, descs)
    deep_checked = False
    if decision == "borderline":
        deep_checked = True
        d_dec, d_ratio, d_checked = deep_check_channel_videos(cid, author_name)
        if d_dec == "accept":
            decision = "accept"
            ratio = d_ratio
            checked = d_checked
        elif d_dec == "retry":
            return "transient", "deep_http_429"
        else:
            return "rejected", d_dec

    if decision != "accept":
        return "rejected", decision

    # Classify subcategory cleanly from normalized name + stripped titles
    norm_comb = normalize_ar(strip_hashtags_and_urls(author_name) + " " + " ".join(strip_hashtags_and_urls(t) for t in titles))
    subcat = subcat_hint or "دروس ومحاضرات دينية"
    for sc_name, sc_pat in SUBCATEGORY_RULES:
        if sc_pat.search(normalize_ar(author_name)) or len(sc_pat.findall(norm_comb)) >= 3:
            subcat = sc_name
            break

    uploads_30d = sum(1 for x in latest if (now_utc - x[0]).total_seconds() / 86400.0 <= 30.0)
    ev = "rss_deep_verified_arabic" if deep_checked else "rss_verified_arabic"
    rec = {
        "id": cid,
        "name": author_name or cid,
        "subs": None,
        "country": "Unknown (Arab)",
        "desc": f"[verified | {ev} | {subcat}]",
        "tier": 3,
        "activityClass": "active_180d",
        "checkSchedule": "daily" if days_since_last <= 14 else "weekly",
        "evidenceLevel": ev,
        "subcategory": subcat,
        "sourceQuery": f"{source_query} [{mode}]",
        "lastUploadDate": newest_dt.strftime("%Y-%m-%d"),
        "uploadsLast30Days": uploads_30d,
        "daysSinceLastUpload": round(days_since_last, 1),
        "religiousRatio": round(ratio, 3),
        "videosChecked": checked,
        "seedVideoId": latest_vid,
        "batch": None,
    }
    return "accepted", rec


def run_batch(all_queries, app_ids, pk_ids, rej_ids, state, accepted_records, logs,
              queries_per_batch=30, pages_per_query=8,
              search_workers=6, rss_workers=32,
              use_seed_expansion=False, seed_count=45, seed_workers=12):
    now_utc = datetime.datetime.now(datetime.timezone.utc)
    accepted_ids = {r["id"] for r in accepted_records}
    used_queries = set(state.get("used_queries", []))
    used_seed_vids = set(state.get("used_seed_video_ids", []))
    batch_num = state["batch_number"] + 1
    t0 = time.time()

    discovered = {}
    dup_app = dup_pk = dup_acc = dup_rej = dup_intra = 0
    raw_seen = 0
    search_429 = 0
    batch_used_q = []
    batch_used_seeds = []
    source_label = "search"

    if use_seed_expansion:
        source_label = "seed"
        # Pick fresh seed video IDs from accepted records (newest first, mixed)
        seeds = []
        for r in reversed(accepted_records):
            vid = r.get("seedVideoId")
            if vid and vid not in used_seed_vids:
                seeds.append((vid, r.get("subcategory", "دروس ومحاضرات دينية"), r.get("name", "")))
                if len(seeds) >= seed_count:
                    break
        if not seeds:
            use_seed_expansion = False
            source_label = "search"
        else:
            def seed_worker(item):
                vid, sc, sname = item
                time.sleep(random.random() * 0.12)
                gl = qp.ARAB_GL_CODES[hash(vid) % len(qp.ARAB_GL_CODES)]
                found, st = crawl_related_from_video(vid, gl=gl)
                return item, found, st

            with concurrent.futures.ThreadPoolExecutor(max_workers=seed_workers) as ex:
                for (vid, sc, sname), found, st in ex.map(seed_worker, seeds):
                    batch_used_seeds.append(vid)
                    if st == 429:
                        search_429 += 1
                    raw_seen += len(found)
                    for cid, cname in found.items():
                        if not CHANNEL_ID_RE.match(cid):
                            continue
                        if cid in app_ids:
                            dup_app += 1
                        elif cid in pk_ids:
                            dup_pk += 1
                        elif cid in accepted_ids:
                            dup_acc += 1
                        elif cid in rej_ids:
                            dup_rej += 1
                        elif cid in discovered:
                            dup_intra += 1
                        else:
                            discovered[cid] = (cname, f"seed:{vid}", "seed", sc)

    if not use_seed_expansion:
        fresh = []
        for q_text, mode, subcat, gl in all_queries:
            key = f"{q_text} [{mode}]"
            if key in used_queries:
                continue
            fresh.append((q_text, mode, subcat, gl))
        if not fresh:
            print("POOL_EXHAUSTED: No unused queries left!", flush=True)
            return None, "pool_exhausted"

        selected = fresh[:queries_per_batch]
        batch_used_q = [f"{q[0]} [{q[1]}]" for q in selected]

        def s_worker(item):
            q_text, mode, subcat, gl = item
            time.sleep(random.random() * 0.12)
            pages = pages_per_query if mode == "channels" else max(4, pages_per_query // 2)
            found, st = search_youtube_deep(q_text, mode=mode, max_pages=pages, gl=gl)
            return item, found, st

        with concurrent.futures.ThreadPoolExecutor(max_workers=search_workers) as ex:
            for (q_text, mode, subcat, gl), found, st in ex.map(s_worker, selected):
                if st == 429:
                    search_429 += 1
                raw_seen += len(found)
                for cid, cname in found.items():
                    if not CHANNEL_ID_RE.match(cid):
                        continue
                    if cid in app_ids:
                        dup_app += 1
                    elif cid in pk_ids:
                        dup_pk += 1
                    elif cid in accepted_ids:
                        dup_acc += 1
                    elif cid in rej_ids:
                        dup_rej += 1
                    elif cid in discovered:
                        dup_intra += 1
                    else:
                        discovered[cid] = (cname, q_text, mode, subcat)

    total_dups = dup_app + dup_pk + dup_acc + dup_rej + dup_intra
    dup_pct = (total_dups / raw_seen * 100.0) if raw_seen > 0 else 0.0

    # Stage 2: Parallel RSS verification (borderline 70-80% triggers /videos deep check)
    candidates = list(discovered.items())
    accepted_now = []
    new_rejected = set()
    rej_reasons = Counter()
    transient_429 = 0
    transient_other = 0

    def r_worker(item):
        cid, (cname, q_text, mode, subcat) = item
        time.sleep(random.random() * 0.03)
        return cid, verify_channel_rss(cid, cname, q_text, mode, subcat, now_utc)

    with concurrent.futures.ThreadPoolExecutor(max_workers=rss_workers) as ex:
        for cid, (tag, payload) in ex.map(r_worker, candidates):
            if tag == "accepted":
                if cid not in app_ids and cid not in pk_ids and cid not in accepted_ids:
                    payload["batch"] = batch_num
                    accepted_now.append(payload)
                    accepted_ids.add(cid)
            elif tag == "rejected":
                rej_reasons[payload] += 1
                new_rejected.add(cid)
                rej_ids.add(cid)
            else:
                if "429" in payload:
                    transient_429 += 1
                else:
                    transient_other += 1

    # Strict global integrity assertion
    accepted_records.extend(accepted_now)
    seen_verify = set()
    for r in accepted_records:
        cid = r["id"]
        assert cid not in seen_verify, f"DUPLICATE ID: {cid}"
        assert cid not in app_ids, f"APP OVERLAP: {cid}"
        assert cid not in pk_ids, f"PK OVERLAP: {cid}"
        seen_verify.add(cid)

    # Persist state & outputs atomically
    save_json(OUTPUT_FILE, accepted_records)
    append_rejected_ids(new_rejected)

    used_queries.update(batch_used_q)
    used_seed_vids.update(batch_used_seeds)

    state.update({
        "batch_number": batch_num,
        "used_queries": sorted(used_queries),
        "used_seed_video_ids": sorted(used_seed_vids),
        "total_accepted": len(accepted_records),
        "total_permanently_rejected": len(rej_ids),
        "last_updated_utc": now_utc.isoformat(),
        "last_dup_pct": round(dup_pct, 2),
    })
    save_json(STATE_FILE, state)

    if batch_num % 5 == 0:
        os.makedirs(BACKUP_DIR, exist_ok=True)
        ts = now_utc.strftime("%Y%m%dT%H%M%SZ")
        shutil.copy2(OUTPUT_FILE, os.path.join(BACKUP_DIR, f"batch10_b{batch_num:03d}_{ts}.json"))
        shutil.copy2(STATE_FILE, os.path.join(BACKUP_DIR, f"state_b{batch_num:03d}_{ts}.json"))

    elapsed = round(time.time() - t0, 1)
    rep = {
        "batch": batch_num,
        "source": source_label,
        "elapsed_sec": elapsed,
        "timestamp_utc": now_utc.isoformat(),
        "raw": raw_seen,
        "dups": total_dups,
        "dup_pct": round(dup_pct, 2),
        "dup_breakdown": {
            "app_44224": dup_app,
            "removed_pk": dup_pk,
            "prev_accepted": dup_acc,
            "prev_rejected": dup_rej,
            "intra_batch": dup_intra,
        },
        "checked": len(candidates),
        "net_accepted": len(accepted_now),
        "cumulative": len(accepted_records),
        "search_429": search_429,
        "rss_429": transient_429,
        "rss_other_err": transient_other,
        "top_rejections": dict(rej_reasons.most_common(10)),
        "subcategories": dict(Counter(r["subcategory"] for r in accepted_now).most_common()),
    }
    logs.append(rep)
    save_json(LOGS_FILE, logs)

    print(
        f"B{batch_num:03d} [{source_label:6s}] {elapsed:5.1f}s | raw={raw_seen:4d} | dup={total_dups:4d} ({dup_pct:5.1f}%) | "
        f"chk={len(candidates):4d} | net=+{len(accepted_now):4d} | cum={len(accepted_records):5d}/{TARGET_TOTAL} | "
        f"429={search_429}/{transient_429}",
        flush=True,
    )

    if len(accepted_records) >= TARGET_TOTAL:
        return rep, "target_reached"
    if dup_pct > 80.0:
        return rep, "high_dup"
    return rep, "ok"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--batches", type=int, default=5)
    parser.add_argument("--queries", type=int, default=26)
    parser.add_argument("--pages", type=int, default=8)
    parser.add_argument("--search-workers", type=int, default=6)
    parser.add_argument("--rss-workers", type=int, default=32)
    parser.add_argument("--seed-every", type=int, default=0, help="Run seed expansion every Nth batch (e.g. 4)")
    parser.add_argument("--seed-count", type=int, default=55)
    parser.add_argument("--seed-only", action="store_true")
    parser.add_argument("--report-table", action="store_true")
    parser.add_argument("--sample20", action="store_true")
    args = parser.parse_args()

    os.makedirs(STATE_DIR, exist_ok=True)
    os.makedirs(BACKUP_DIR, exist_ok=True)

    if args.report_table:
        logs = load_json(LOGS_FILE, [])
        print("| رقم الدفعة | مرشح خام | مكرر | مفحوص | مقبول صافي | المجموع التراكمي من 20,000 | نسبة التكرار |")
        print("|---:|---:|---:|---:|---:|---:|---:|")
        for r in logs:
            print(f"| {r['batch']} | {r['raw']} | {r['dups']} | {r['checked']} | {r['net_accepted']} | {r['cumulative']} / 20,000 | {r['dup_pct']:.1f}% |")
        return

    if args.sample20:
        data = load_json(OUTPUT_FILE, [])
        random.seed(42)
        sample = random.sample(data, min(20, len(data)))
        for i, r in enumerate(sample, 1):
            print(f"{i}. {r['name']} — https://www.youtube.com/channel/{r['id']} (ديني: {r.get('religiousRatio',0)*100:.0f}%، آخر فيديو: {r.get('lastUploadDate','')})")
        return

    _lock = acquire_lock()
    app_ids, pk_ids, rej_ids = load_excluded_sets()
    all_queries = qp.build_query_pool()
    state = load_json(STATE_FILE, {
        "batch_number": 0,
        "used_queries": [],
        "used_seed_video_ids": [],
        "total_accepted": 0,
        "total_permanently_rejected": 0,
    })
    accepted_records = load_json(OUTPUT_FILE, [])
    logs = load_json(LOGS_FILE, [])

    print(
        f"START batch={state['batch_number']+1} | app_excl={len(app_ids)} | pk_excl={len(pk_ids)} | "
        f"perm_rej={len(rej_ids)} | pool={len(all_queries)} | used_q={len(state.get('used_queries',[]))} | "
        f"acc={len(accepted_records)}/{TARGET_TOTAL}",
        flush=True,
    )

    last_high_dup = False
    for i in range(args.batches):
        next_b = state["batch_number"] + 1
        do_seed = args.seed_only or (args.seed_every > 0 and next_b % args.seed_every == 0 and len(accepted_records) >= 50)
        # Rule 3: if previous batch had >80% dup, automatically pivot to seed expansion if seeds available!
        if last_high_dup and len(accepted_records) >= 50:
            do_seed = True
        rep, status = run_batch(
            all_queries, app_ids, pk_ids, rej_ids, state, accepted_records, logs,
            queries_per_batch=args.queries, pages_per_query=args.pages,
            search_workers=args.search_workers, rss_workers=args.rss_workers,
            use_seed_expansion=do_seed, seed_count=args.seed_count,
        )
        if status == "high_dup":
            last_high_dup = True
        else:
            last_high_dup = False
        if status in ("target_reached", "pool_exhausted"):
            print(f"STATUS={status}", flush=True)
            break

    # Print summary table for the last N batches
    recent = logs[-args.batches:]
    if recent:
        print("\n| رقم الدفعة | مرشح خام | مكرر | مفحوص | مقبول صافي | المجموع التراكمي من 20,000 | نسبة التكرار |")
        print("|---:|---:|---:|---:|---:|---:|---:|")
        for r in recent:
            print(f"| {r['batch']} | {r['raw']} | {r['dups']} | {r['checked']} | {r['net_accepted']} | {r['cumulative']} / 20,000 | {r['dup_pct']:.1f}% |")


if __name__ == "__main__":
    main()
