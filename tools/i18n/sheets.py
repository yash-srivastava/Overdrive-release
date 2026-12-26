#!/usr/bin/env python3
"""Translation spreadsheets: one .xlsx per language out, checked translations back in.

  python3 tools/i18n/sheets.py export [--lang de ...] [--out DIR]
  python3 tools/i18n/sheets.py import SHEET.xlsx|.csv [--lang de] [--dry-run] [--allow-english]

--allow-english applies rows whose translation equals the English (loanwords, numbers, URLs)
over an existing translation; use it only after reviewing those rows.

OD_I18N_ROOT=<copy>/app/src/main works on a copy; glasskit and the launcher then come from
<copy>/glasskit and <copy>/private/launcher, so copy those too.
"""
import argparse, csv, io, json, os, re, sys
from collections import OrderedDict

ROOT = os.environ.get('OD_I18N_ROOT') or os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', '..', 'app', 'src', 'main')
# Android resource roots by row-id prefix, each read only when the checkout has it. "android" is the app, with the ids
# older sheets carry. The glass widgets library sits beside the app; the home launcher is in official builds only
# (the private overlay).
REPO = os.path.normpath(os.path.join(ROOT, '..', '..', '..'))
RES = OrderedDict([('android', os.path.join(ROOT, 'res')),
                   ('glasskit', os.path.join(REPO, 'glasskit', 'src', 'main', 'res')),
                   ('launcher', os.path.join(REPO, 'private', 'launcher', 'src', 'main', 'res'))])
# The sheet's "where" column, and what the How to tab says about each.
WHERE = OrderedDict([('android', ('App', "OverDrive's own screens")),
                     ('glasskit', ('Glass widgets', 'the widgets over the car screen, and the home screen cards')),
                     ('launcher', ('Launcher', 'the OverDrive home screen and its bar')),
                     ('web', ('Web UI', "OverDrive's web pages")),
                     ('server', ('Messages', 'notifications, Telegram messages and errors'))])
LANGS = ['zh-CN', 'zh-TW', 'pt-BR', 'es', 'de', 'fr', 'it', 'nb', 'nl', 'ja', 'ko', 'th', 'vi', 'hi', 'tr', 'ru', 'ar', 'cs', 'he']
NAMES = {'zh-CN': '简体中文', 'zh-TW': '繁體中文', 'pt-BR': 'Português (Brasil)', 'es': 'Español', 'de': 'Deutsch', 'fr': 'Français',
         'it': 'Italiano', 'nb': 'Norsk bokmål', 'nl': 'Nederlands', 'ja': '日本語', 'ko': '한국어', 'th': 'ไทย', 'vi': 'Tiếng Việt',
         'hi': 'हिन्दी', 'tr': 'Türkçe', 'ru': 'Русский', 'ar': 'العربية', 'cs': 'Čeština', 'he': 'עברית'}
ANDROID_DIR = {'zh-CN': 'zh-rCN', 'zh-TW': 'zh-rTW', 'pt-BR': 'pt-rBR'}
ALIASES = {'iw': 'he'}  # Java's legacy code for Hebrew, as LocaleManager.resolve maps it
# Plural forms each runtime picks for a language (web: core.js pluralRule; Android: CLDR); a missing form falls back to "other".
WEB_FORMS = {'cs': ['one', 'few', 'many', 'other'], 'ru': ['one', 'few', 'many', 'other'], 'he': ['one', 'two', 'other'],
             'ar': ['zero', 'one', 'two', 'few', 'many', 'other'], 'zh-CN': ['other'], 'zh-TW': ['other'], 'ja': ['other'],
             'ko': ['other'], 'th': ['other'], 'vi': ['other'], 'tr': ['other']}
ANDROID_FORMS = {'cs': ['one', 'few', 'many', 'other'], 'ru': ['one', 'few', 'many', 'other'], 'he': ['one', 'two', 'other'],
                 'ar': ['zero', 'one', 'two', 'few', 'many', 'other'], 'zh-CN': ['other'], 'zh-TW': ['other'], 'ja': ['other'],
                 'ko': ['other'], 'th': ['other'], 'vi': ['other']}
PLURAL = {'zero', 'one', 'two', 'few', 'many', 'other'}
BRANDS = ['OverDrive', 'Overdrive', 'RoadSense', 'ABRP', 'MQTT', 'Telegram', 'Tailscale', 'Zrok', 'Cloudflared', 'Sing-box',
          'WireGuard', 'BYD', 'DiLink', 'Home Assistant', 'Google', 'Spotify']
HEAD = ['id', 'english', 'translation', 'status']

# ------------------------------------------------------------------ catalogs


def jpath(area, lang):
    return os.path.join(ROOT, 'assets', 'web/i18n' if area == 'web' else 'server-i18n', lang + '.json')


def load_json(path):
    if not os.path.exists(path):
        return OrderedDict()
    with open(path, encoding='utf-8') as f:
        return json.load(f, object_pairs_hook=OrderedDict)


def is_plural(v):
    return isinstance(v, dict) and 'other' in v and set(v) <= PLURAL


def flat(d, pre=''):
    """Leaf strings by dotted key; plural objects stay whole so forms can be added per language."""
    for k, v in d.items():
        key = pre + k
        if key == '_meta':
            continue
        if is_plural(v):
            yield key, v
        elif isinstance(v, dict):
            yield from flat(v, key + '.')
        elif isinstance(v, str):
            yield key, v


def android_roots():
    """(id prefix, res dir) for each Android resource root this checkout has."""
    return [(area, res) for area, res in RES.items() if os.path.isdir(os.path.join(res, 'values'))]


def area_of(rid):
    return rid.split(':', 1)[0]


def is_android(rid):
    return area_of(rid) in RES


def android_files(res):
    d = os.path.join(res, 'values')
    def has_strings(f):  # strings kept next to other resources, e.g. dashboard_modern_resources.xml
        with open(os.path.join(d, f), encoding='utf-8') as fh:
            return re.search(r'<(string|plurals)\s', fh.read()) is not None
    return sorted(f for f in os.listdir(d) if f.endswith('.xml') and (f.startswith('strings') or f.endswith('_strings.xml') or has_strings(f)))


def adir(lang, res):
    # Hebrew is values-he everywhere: each module's build mirrors it into the legacy values-iw.
    return os.path.join(res, 'values-' + ANDROID_DIR.get(lang, lang))


STR_RE = re.compile(r'<string\s+name="([^"]+)"([^>]*?)(?:/>|>(.*?)</string>)', re.S)
PL_RE = re.compile(r'<plurals\s+name="([^"]+)"([^>]*)>(.*?)</plurals>', re.S)
ITEM_RE = re.compile(r'<item\s+quantity="([a-z]+)"\s*(?:/>|>(.*?)</item>)', re.S)


def blank_comments(text):
    return re.sub(r'<!--.*?-->', lambda m: ' ' * len(m.group(0)), text, flags=re.S)


def parse_android(path):
    """{name: (attrs, raw)} for strings and {name: {quantity: raw}} for plurals, raw = inner XML as written."""
    strings, plurals = OrderedDict(), OrderedDict()
    if not os.path.exists(path):
        return strings, plurals
    text = blank_comments(open(path, encoding='utf-8').read())
    for m in STR_RE.finditer(text):
        if 'translatable="false"' not in (m.group(2) or ''):
            strings[m.group(1)] = (m.group(2) or '', m.group(3) or '')
    for m in PL_RE.finditer(text):
        if 'translatable="false"' not in m.group(2):
            plurals[m.group(1)] = OrderedDict((q, raw or '') for q, raw in ITEM_RE.findall(m.group(3)))
    return strings, plurals

# ------------------------------------------------------------------ Android text <-> display text


def has_tags(raw):
    return re.search(r'<\s*/?\s*[A-Za-z]', raw) is not None


NCR = re.compile(r'&#(\d{1,7}|x[0-9a-fA-F]{1,6});')


def ncr_char(ref):
    """The character a numeric reference ("8209" or "x2011") stands for, or None."""
    n = int(ref[1:], 16) if ref[0] == 'x' else int(ref)
    return chr(n) if 0 < n <= 0x10FFFF else None


def decode_ncr(s):
    return NCR.sub(lambda m: ncr_char(m.group(1)) or m.group(0), s)


def a_display(raw):
    s = raw.strip()
    if len(s) >= 2 and s[0] == '"' and s[-1] == '"':
        s = s[1:-1]
    s = s.replace("\\'", "'").replace('\\"', '"').replace('\\@', '@').replace('\\?', '?')
    if not has_tags(s):
        # Numeric references before &amp;, so "&amp;#8209;" stays the literal text it is.
        s = decode_ncr(s)
        s = s.replace('&lt;', '<').replace('&gt;', '>').replace('&quot;', '"').replace('&apos;', "'").replace('&amp;', '&')
    return s


def a_raw(text, en_raw):
    """Display text back to resource XML in the English string's style (quoted, markup, character references)."""
    t = text.replace('\r\n', '\n').replace('\r', '\n').replace('\n', '\\n')
    tagged = has_tags(en_raw)
    if tagged:
        t = re.sub(r'&(?!(?:amp|lt|gt|quot|apos|#\d+|#x[0-9a-fA-F]+);)', '&amp;', t)
    else:
        # A numeric reference copied from an older sheet stays one instead of showing as text.
        t = re.sub(r'&(?!#\d+;|#x[0-9a-fA-F]+;)', '&amp;', t).replace('<', '&lt;').replace('>', '&gt;')
    for ref in set(NCR.findall(en_raw)):
        c = ncr_char(ref)
        if c and ord(c) > 0x7f:  # e.g. the non-breaking hyphen in "Wi&#8209;Fi"
            t = t.replace(c, '&#%s;' % ref)
    # Quotes inside tags (attribute values) stay as written.
    parts = re.split(r'(<[^>]*>)', t) if tagged else [t]
    for k in range(0, len(parts), 2):
        parts[k] = re.sub(r'(?<!\\)"', '\\"', re.sub(r"(?<!\\)'", "\\'", parts[k]))
    t = ''.join(parts)
    if t[:1] in ('@', '?'):
        t = '\\' + t
    s = en_raw.strip()
    return '"' + t + '"' if len(s) >= 2 and s[0] == '"' and s[-1] == '"' else t

# ------------------------------------------------------------------ rows


def rows_for(lang):
    """(id, english, current) for every translatable string, plural forms as the language needs them."""
    out = []
    for area, res in android_roots():
        for fn in android_files(res):
            en_s, en_p = parse_android(os.path.join(res, 'values', fn))
            tr_s, tr_p = parse_android(os.path.join(adir(lang, res), fn))
            for name, (_, raw) in en_s.items():
                cur = tr_s.get(name)
                out.append(('%s:%s:%s' % (area, fn, name), a_display(raw), a_display(cur[1]) if cur else None))
            for name, forms in en_p.items():
                want = ANDROID_FORMS.get(lang, ['one', 'other'])
                have = tr_p.get(name, {})
                for q in [q for q in ['zero', 'one', 'two', 'few', 'many', 'other'] if q in want or q in have]:
                    en_raw = forms.get(q, forms.get('other', ''))
                    out.append(('%s:%s:%s#%s' % (area, fn, name, q), a_display(en_raw), a_display(have[q]) if q in have else None))
    for area in ('web', 'server'):
        en = OrderedDict(flat(load_json(jpath(area, 'en'))))
        tr = OrderedDict(flat(load_json(jpath(area, lang))))
        for key, v in en.items():
            cur = tr.get(key)
            if isinstance(v, dict):
                have = cur if isinstance(cur, dict) else {}
                want = WEB_FORMS.get(lang, ['one', 'other'])
                for q in [q for q in ['zero', 'one', 'two', 'few', 'many', 'other'] if q in want or q in have]:
                    out.append(('%s:%s#%s' % (area, key, q), v.get(q, v['other']), have.get(q)))
            else:
                out.append(('%s:%s' % (area, key), v, cur if isinstance(cur, str) else None))
    return out


def status(en, cur):
    if cur is None or not cur.strip():
        return 'missing'
    if cur == en and re.search(r'[A-Za-z]{4,}', en):
        return 'check'
    return ''

# ------------------------------------------------------------------ export


def export(langs, out_dir):
    from openpyxl import Workbook
    from openpyxl.styles import Alignment, Font, PatternFill
    os.makedirs(out_dir, exist_ok=True)
    order = {'missing': 0, 'check': 1, '': 2}
    for lang in langs:
        rows = [(i, en, cur or '', status(en, cur)) for i, en, cur in rows_for(lang)]
        # Untranslated first; within each group the sources keep their order, so each "where" stays together.
        rows.sort(key=lambda r: order[r[3]])
        wb = Workbook()
        ws = wb.active
        ws.title = 'Translate'
        # The language rides in the header so a renamed file or a CSV copy still imports. Import finds the columns
        # by name, so sheets from before "where" existed still import too.
        ws.append(['where', 'english', 'translation (%s)' % lang, 'status', 'id'])
        for i, en, cur, st in rows:
            ws.append([WHERE[area_of(i)][0], en, cur, st, i])
        for col, w in zip('ABCDE', (14, 60, 60, 10, 28)):
            ws.column_dimensions[col].width = w
        wrap, top, grey = Alignment(wrap_text=True, vertical='top'), Alignment(vertical='top'), Font(color='888888', size=9)
        todo = PatternFill('solid', fgColor='FFF4CC')
        for c in ws[1]:
            c.font = Font(bold=True)
        for row in ws.iter_rows(min_row=2):
            for c in row[1:3]:
                if isinstance(c.value, str) and c.value.startswith('='):
                    c.data_type = 's'
            row[0].alignment = top
            row[4].font = grey
            row[1].alignment = row[2].alignment = wrap
            if row[3].value:
                row[2].fill = todo
        ws.freeze_panes = 'C2'
        ws.auto_filter.ref = 'A1:E%d' % (len(rows) + 1)
        how = wb.create_sheet('How to')
        areas = [a for a in WHERE if any(area_of(r[0]) == a for r in rows)]
        where = '\n'.join('   %s: %s' % WHERE[a] for a in areas)
        for line in HOWTO.format(name=NAMES[lang], lang=lang, where=where).strip().split('\n'):
            how.append([line])
        how.column_dimensions['A'].width = 110
        path = os.path.join(out_dir, 'OverDrive-%s.xlsx' % lang)
        wb.save(path)
        n = sum(1 for r in rows if r[3] == 'missing')
        done = sum(1 for r in rows if not r[3])
        print('%-6s %5d strings, %5d missing, %4d same as English, %3d%% translated -> %s' % (
            lang, len(rows), n, sum(1 for r in rows if r[3] == 'check'), round(100.0 * done / max(1, len(rows))), path))


HOWTO = """
OverDrive translation sheet: {name} ({lang})
1. Fill in the "translation" column (yellow cells still need translating). Leave "id" and "english" as they are.
2. The "where" column says where a line shows up (filter on it to do one part at a time):
{where}
3. Keep these exactly as they are: {{name}}, {{0}}, %s, %d, %1$s, ${{var:NAME}}, \\n, <b>...</b> and other tags.
   A name to type, like <file> in /download <file>, may be translated: keep the < > around it.
4. Don't translate brand names: OverDrive, BYD, DiLink, RoadSense, ABRP, MQTT, Telegram, Tailscale, Zrok, WireGuard...
5. You don't have to finish: translate what you can. Fix existing translations the same way.
6. Save (keep it as .xlsx, or CSV UTF-8) and attach the file to a "Translation update" issue on GitHub:
   https://github.com/yash-srivastava/Overdrive-release/issues/new/choose
Every line is checked before it ships, so a mistake can't break the app.
"""

# ------------------------------------------------------------------ import


def read_sheet(path):
    if path.lower().endswith(('.xlsx', '.xlsm')):
        from openpyxl import load_workbook
        wb = load_workbook(path, read_only=True, data_only=True)
        ws = wb['Translate'] if 'Translate' in wb.sheetnames else wb.worksheets[0]
        rows = [[('' if c is None else str(c)) for c in r] for r in ws.iter_rows(values_only=True)]
    else:
        data = open(path, 'rb').read()
        try:
            raw = data.decode('utf-8-sig')
        except UnicodeDecodeError:
            # Excel's plain "CSV" is the ANSI code page: fine for Latin text, already lossy for other scripts.
            raw = data.decode('cp1252', errors='replace')
            print('warning: %s is not UTF-8; save as .xlsx or "CSV UTF-8"' % os.path.basename(path))
        # Spreadsheets in many locales save with ";" or tabs; the header line tells which.
        first = raw.split('\n', 1)[0]
        rows = list(csv.reader(io.StringIO(raw), delimiter=max([',', ';', '\t'], key=first.count), quotechar='"', doublequote=True))
    head = [h.strip().lower() for h in rows[0]]
    idx, lang = {}, None
    for n, h in enumerate(head):
        k = h.split('(')[0].strip()
        if k in HEAD[:3] and k not in idx:
            idx[k] = n
            m = re.search(r'\(([a-z]{2}(?:-[a-z]{2})?)\)', h)
            lang = lang or (m and next((l for l in LANGS if l.lower() == m.group(1)), None))
    if len(idx) < 3:
        sys.exit('sheet needs id, english and translation columns')
    get = lambda r, k: r[idx[k]] if idx[k] < len(r) else ''
    return lang, [(get(r, 'id').strip(), get(r, 'english'), get(r, 'translation')) for r in rows[1:] if r and get(r, 'id').strip()]


FMT = r'%%|%(?:\d+\$)?[-#+0,(]*\d*(?:\.\d+)?[sdfxXc]'
PH = re.compile(FMT + r'|\$\{[^}]*\}|\{\{?\s*[\w.]+\s*\}?\}|\\n')
TUNNELS = ['Tailscale', 'Zrok', 'Cloudflared', 'Sing-box', 'WireGuard']
TAG = re.compile(r'</?\s*([A-Za-z][\w:-]*)[^>]*?>')
# "/download <file>": a bare name in angle brackets says what to type, so a JSON catalog may translate it.
# Known tags, tags closed later in the text, and machine-translation <unk> still count as markup.
ARG = re.compile(r'<(?=[^\W\d_])[^<>/=\"\'&]+>')
NOT_ARGS = {'a', 'b', 'i', 'u', 's', 'br', 'hr', 'wbr', 'em', 'strong', 'code', 'kbd', 'span', 'small', 'big', 'sub', 'sup',
            'font', 'p', 'div', 'ul', 'ol', 'li', 'img', 'input', 'script', 'style', 'iframe', 'svg', 'object', 'embed',
            'link', 'meta', 'unk'}


# Machine translation spells signs out (":warning:" for a warning sign), translates the commands a driver sends to
# the bot, and leaves a * or _ open, which makes Telegram refuse the whole message.
SPELLED = re.compile(r":[^\W\d_][\w'’-]*\s?:(?!//)")
COMMAND = re.compile(r'`(/[^`<\[{]+)`|(?<![\w/.:`<])(/[a-z]{2,})\b')


def is_open(text):
    """Whether a *, _ or ` never closes. What stands between a pair is plain text."""
    at = 0
    while True:
        m = re.search(r'[*_`]', text[at:])
        if not m:
            return False
        at = text.find(m.group(), at + m.end()) + 1
        if not at:
            return True


def args_out(text):
    """The text with its names in <...> blanked out, and how many there were."""
    tags = NOT_ARGS | {t.lower() for t in re.findall(r'</\s*([A-Za-z][\w:-]*)', text)}
    args = [a for a in ARG.findall(text) if a[1:-1].split()[0].lower() not in tags]
    for a in args:
        text = text.replace(a, ' ', 1)
    return text, len(args)


def check(en, tr, android):
    """Why the translation can't ship, or None."""
    if '\ufffd' in tr or ('???' in tr and '???' not in en):
        return 'characters were lost when the file was saved; save as .xlsx or "CSV UTF-8"'
    if sorted(PH.findall(en)) != sorted(PH.findall(tr)):
        return 'placeholders differ (%s vs %s)' % (' '.join(sorted(PH.findall(en))) or 'none', ' '.join(sorted(PH.findall(tr))) or 'none')
    en_t, tr_t = en, tr
    if not android:
        (en_t, n), (tr_t, m) = args_out(en), args_out(tr)
        if n != m:
            return 'names in <...> differ in number'
    if sorted(t.lower() for t in TAG.findall(en_t)) != sorted(t.lower() for t in TAG.findall(tr_t)):
        return 'markup tags differ'
    lost = [b for b in BRANDS if b in en and not has_brand(tr, b)] + \
        [b for b in TUNNELS if b in tr and b.lower() not in en.lower()]
    if lost:
        return 'brand name changed or missing: ' + ', '.join(lost)
    spelled = [w for w in SPELLED.findall(tr) if w not in en]
    if spelled:
        return 'a sign turned into a word: ' + spelled[0]
    commands = [a or b for a, b in COMMAND.findall(en) if (a or b)[1:] not in tr]  # right-to-left text may move the "/"
    if commands:
        return 'a command must stay as it is: ' + commands[0]
    if not is_open(en) and is_open(tr) and re.search(r'[*_`]', en):
        return 'a *, _ or ` is not closed'
    if android and re.search(FMT, en) and '%' in re.sub(FMT, '', tr):
        return 'stray % sign (write %% for a percent sign)'
    if android:
        import xml.etree.ElementTree as ET
        try:
            ET.fromstring('<string>%s</string>' % a_raw(tr, en_raw_of(en)))
        except ET.ParseError:
            return 'broken markup'
    return None


# BYD and Google have official Chinese names.
BRAND_SPELLINGS = {'OverDrive': ('OverDrive', 'Overdrive'), 'Overdrive': ('Overdrive', 'OverDrive'),
                   'BYD': ('BYD', '比亚迪', '比亞迪'), 'Google': ('Google', '谷歌')}


def has_brand(text, brand):
    return any(b in text for b in BRAND_SPELLINGS.get(brand, (brand,)))


def en_raw_of(en):
    """The English display text as resource XML (only markup matters for the check)."""
    return en if has_tags(en) else ''



def moved(rid, current):
    """The id a row has now. The glass widget strings left the app for glasskit; older sheets say android:<file>:<name>."""
    if rid in current or area_of(rid) != 'android':
        return rid
    alt = 'glasskit:' + rid.split(':', 1)[1]
    return alt if alt in current else rid


def gone(rid):
    """Why a sheet row has no string to go to."""
    res = RES.get(area_of(rid))
    if res and not os.path.isdir(os.path.join(res, 'values')):
        return '%s strings are not in this checkout (%s)' % (area_of(rid), res)
    return 'not in OverDrive any more'


def import_sheet(path, lang, dry, allow_english=False):
    sheet_lang, rows = read_sheet(path)
    if not lang:
        m = re.search(r'OverDrive-([A-Za-z]{2}(?:-[A-Za-z]{2})?)', os.path.basename(path))
        lang = sheet_lang or (m.group(1) if m else None)
    lang = ALIASES.get(lang, lang)
    if lang not in LANGS:
        sys.exit('language unknown: pass --lang (one of %s)' % ' '.join(LANGS))
    current = {i: (en, cur) for i, en, cur in rows_for(lang)}
    applied, changed, skipped = [], [], []
    for rid, en_sheet, tr in rows:
        tr = tr.replace('\ufeff', '')
        rid = moved(rid, current)
        if not tr.strip() or rid not in current:
            if tr.strip() and rid not in current:
                skipped.append((rid, gone(rid)))
            continue
        en, cur = current[rid]
        if is_android(rid) and not has_tags(en):
            # Sheets made before references were decoded show "Wi&#8209;Fi" as text.
            tr, en_sheet = decode_ncr(tr), decode_ncr(en_sheet)
        # Whitespace-only differences are not edits; new text loses stray edge spaces English doesn't have.
        if cur is not None and tr.strip() == cur.strip():
            continue
        if en == en.strip():
            tr = tr.strip()
        if en_sheet.strip() and en_sheet.strip() != en.strip():
            skipped.append((rid, 'English changed since the sheet was made; translate the new text'))
            continue
        if tr == en and cur and cur != en and not allow_english:
            skipped.append((rid, 'English pasted over an existing translation'))
            continue
        why = check(en, tr, is_android(rid))
        if why:
            skipped.append((rid, why))
            continue
        (changed if cur and cur.strip() and cur != en else applied).append((rid, tr))
    # A plural the language doesn't have yet needs its "other" form: without it Android throws and the web shows the key.
    plural = {}
    for rid, _ in applied + changed:
        if '#' in rid:
            plural.setdefault(rid.split('#')[0], set()).add(rid.split('#')[1])
    for base, forms in plural.items():
        if 'other' not in forms and current.get(base + '#other', (None, None))[1] is None:
            drop = {base + '#' + f for f in forms}
            applied = [x for x in applied if x[0] not in drop]
            changed = [x for x in changed if x[0] not in drop]
            skipped += [(r, 'translate the "#other" row of this plural too') for r in sorted(drop)]
    if not dry:
        write(lang, applied + changed)
    print('%s: %d new, %d changed, %d skipped%s' % (lang, len(applied), len(changed), len(skipped), ' (dry run)' if dry else ''))
    for rid, tr in changed:
        print('  changed  %s: %s -> %s' % (rid, current[rid][1][:60], tr[:60]))
    for rid, why in skipped:
        print('  skipped  %s: %s' % (rid, why))

# ------------------------------------------------------------------ write


def write(lang, items):
    """Render and check every touched file first, then replace each atomically: a bad file writes nothing."""
    by_file = OrderedDict()
    for rid, tr in items:
        area, rest = rid.split(':', 1)
        by_file.setdefault((area, rest.split(':', 1)[0] if area in RES else None), []).append((rest, tr))
    staged = []
    for (area, fn), entries in by_file.items():
        if area in RES:
            staged.append(render_android(RES[area], lang, fn, [(r.split(':', 1)[1], tr) for r, tr in entries]))
        else:
            staged.append(render_json(area, lang, entries))
    for path, text in staged:
        os.makedirs(os.path.dirname(path), exist_ok=True)
        tmp = path + '.sheets-tmp'
        with open(tmp, 'w', encoding='utf-8') as f:
            f.write(text)
        os.replace(tmp, path)


def render_json(area, lang, entries):
    path = jpath(area, lang)
    data = load_json(path)
    for key, tr in entries:
        key, form = (key.split('#', 1) + [None])[:2]
        parts, node = key.split('.'), data
        for p in parts[:-1]:
            if not isinstance(node.get(p), dict):
                node[p] = OrderedDict()
            node = node[p]
        leaf = parts[-1]
        if form:
            old = node.get(leaf)
            if not isinstance(old, dict):
                node[leaf] = OrderedDict([('other', old)]) if isinstance(old, str) else OrderedDict()
            node[leaf][form] = tr
        else:
            node[leaf] = tr
    text = json.dumps(data, ensure_ascii=False, indent=2) + '\n'
    json.loads(text)
    return path, text


def render_android(res, lang, fn, entries):
    import xml.etree.ElementTree as ET
    path = os.path.join(adir(lang, res), fn)
    en_path = os.path.join(res, 'values', fn)
    en_s, en_p = parse_android(en_path)
    if os.path.exists(path):
        text = open(path, encoding='utf-8').read()
    else:
        text = '<?xml version="1.0" encoding="utf-8"?>\n<resources>\n</resources>\n'
    for key, tr in entries:
        name, form = (key.split('#', 1) + [None])[:2]
        if form:
            en_raw = en_p.get(name, {}).get(form) or en_p.get(name, {}).get('other', '')
            raw = a_raw(tr, en_raw)
            text = put_plural(text, name, form, raw)
        else:
            attrs, en_raw = en_s[name]
            raw = a_raw(tr, en_raw)
            text = put_string(text, name, attrs, raw)
    text = declare_namespaces(text, open(en_path, encoding='utf-8').read())
    ET.fromstring(text.encode('utf-8'))
    return path, text


KNOWN_NS = {'tools': 'http://schemas.android.com/tools', 'xliff': 'urn:oasis:names:tc:xliff:document:1.2'}
ROOT_TAG = re.compile(r'<resources\b[^>]*>')


def declare_namespaces(text, en_text):
    """Declare on <resources> every prefix the file uses (tools:ignore copied from English, <xliff:g>), URIs as English has them."""
    m = ROOT_TAG.search(blank_comments(text))
    if not m:
        return text
    root = text[m.start():m.end()]
    body = blank_comments(text[m.end():])
    used = set(re.findall(r'\s([A-Za-z_][\w.-]*):[A-Za-z_][\w.-]*\s*=', body)) | set(re.findall(r'</?([A-Za-z_][\w.-]*):[A-Za-z_]', body))
    em = ROOT_TAG.search(blank_comments(en_text))
    en_root = en_text[em.start():em.end()] if em else ''
    add = ''
    for prefix in sorted(used - {'xmlns', 'xml'}):
        if re.search(r'\sxmlns:%s\s*=' % re.escape(prefix), root):
            continue
        um = re.search(r'\sxmlns:%s\s*=\s*"([^"]*)"' % re.escape(prefix), en_root)
        uri = um.group(1) if um else KNOWN_NS.get(prefix)
        if uri:
            add += ' xmlns:%s="%s"' % (prefix, uri)
    if not add:
        return text
    head, tail = (root[:-2], '/>') if root.endswith('/>') else (root[:-1], '>')
    return text[:m.start()] + head.rstrip() + add + tail + text[m.end():]


def _find(text, rx):
    for m in rx.finditer(blank_comments(text)):
        yield m


def put_string(text, name, attrs, raw):
    rx = re.compile(r'<string\s+name="%s"([^>]*?)(?:/>|>(.*?)</string>)' % re.escape(name), re.S)
    for m in _find(text, rx):
        return text[:m.start()] + '<string name="%s"%s>%s</string>' % (name, m.group(1).rstrip(), raw) + text[m.end():]
    extra = re.sub(r'\s*translatable="[^"]*"', '', attrs).rstrip()
    return insert_end(text, '    <string name="%s"%s>%s</string>\n' % (name, extra, raw))


def put_plural(text, name, form, raw):
    rx = re.compile(r'<plurals\s+name="%s"[^>]*>(.*?)</plurals>' % re.escape(name), re.S)
    for m in _find(text, rx):
        body = m.group(1)
        irx = re.compile(r'<item\s+quantity="%s"\s*(?:/>|>.*?</item>)' % form, re.S)
        item = '<item quantity="%s">%s</item>' % (form, raw)
        nb = irx.sub(lambda _: item, body, count=1) if irx.search(body) else body.rstrip() + '\n        ' + item + '\n    '
        return text[:m.start(1)] + nb + text[m.end(1):]
    return insert_end(text, '    <plurals name="%s">\n        <item quantity="%s">%s</item>\n    </plurals>\n' % (name, form, raw))


def insert_end(text, block):
    i = text.rfind('</resources>')
    return text[:i] + block + text[i:]


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest='cmd', required=True)
    e = sub.add_parser('export')
    e.add_argument('--lang', nargs='*', default=LANGS)
    e.add_argument('--out', default='translations')
    i = sub.add_parser('import')
    i.add_argument('sheet')
    i.add_argument('--lang')
    i.add_argument('--dry-run', action='store_true')
    i.add_argument('--allow-english', action='store_true')
    a = ap.parse_args()
    if a.cmd == 'export':
        export([ALIASES.get(l, l) for l in a.lang], a.out)
    else:
        import_sheet(a.sheet, a.lang, a.dry_run, a.allow_english)


if __name__ == '__main__':
    main()
