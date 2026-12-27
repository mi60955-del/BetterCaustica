#!/usr/bin/env python3
"""Single-file GUI for editing bettercaustica settings-screen language entries and merging missing keys.

Run with any Python 3.10+ interpreter (stdlib only, Tkinter required):
    python tools/lang_editor.py
    python tools/lang_editor.py --lang zh_cn --ref en_us
    python tools/lang_editor.py --self-test

Tabs:
  1. Settings-screen language editing: reads CausticaSettings / RtVideoOptions / CausticaRtSettingsScreen,
     rebuilds the hub and its pages, and edits each button label, tooltip and value label with live preview.
  2. Missing-key export / import: exports other languages' missing keys into one merged JSON file and imports
     translated grouped or flat JSON back into the language folder with preview, backup and atomic writes.
     File dialogs for language files recommend the largest language file in the language folder.
"""

from __future__ import annotations

import argparse
import copy
import json
import os
import re
import shutil
import sys
import tempfile
import time
from contextlib import contextmanager
from dataclasses import dataclass, field
from datetime import datetime
from pathlib import Path
from typing import Any, Callable, Iterable

import tkinter as tk
import tkinter.font as tkfont
from tkinter import colorchooser, filedialog, messagebox, ttk

MOD_ID = "bettercaustica"
LANG_REL = Path("src/main/resources/assets") / MOD_ID / "lang"
CATALOG_REL = Path("src/main/java/dev/comfyfluffy/caustica/client/CausticaSettings.java")
RTVIDEO_REL = Path("src/main/java/dev/comfyfluffy/caustica/client/RtVideoOptions.java")
HUB_REL = Path("src/main/java/dev/comfyfluffy/caustica/client/CausticaRtSettingsScreen.java")

LANG_CODE_RE = re.compile(r"[a-z0-9]{2,12}(?:_[a-z0-9]{2,12}){0,2}\Z")

PALETTE = {
    "bg": "#1e1f22",
    "panel": "#26282e",
    "card": "#2b2d34",
    "card_alt": "#32353e",
    "border": "#3d4049",
    "fg": "#e8eaed",
    "muted": "#a3a8b3",
    "accent": "#4f8cff",
    "accent_hover": "#6aa0ff",
    "mc_btn": "#3c3f47",
    "entry_bg": "#191a1e",
    "missing_bg": "#3a3020",
    "dirty_bg": "#20352b",
    "green": "#63c49a",
    "warn": "#e6b15c",
    "red": "#ef767a",
    "banner_bg": "#243247",
    "key_fg": "#8fb8ff",
}


# ---------------------------------------------------------------------------
# Generic helpers and file-format-preserving JSON I/O
# ---------------------------------------------------------------------------


def human_size(n: int) -> str:
    if n < 1024:
        return f"{n} B"
    if n < 1024 * 1024:
        return f"{n / 1024:.1f} KB"
    return f"{n / (1024 * 1024):.2f} MB"


def shorten(text: Any, limit: int = 70) -> str:
    s = str(text).replace("\r", " ").replace("\n", "\\n").replace("\t", " ")
    return s if len(s) <= limit else s[: limit - 1] + "…"


def natural_key(text: str) -> tuple:
    parts = re.split(r"(\d+)", text)
    return tuple((0, int(p)) if p.isdigit() else (1, p.lower()) for p in parts if p != "")


def is_valid_lang_code(code: str) -> bool:
    return bool(LANG_CODE_RE.fullmatch(code.strip().lower()))


def normalize_lang_code(raw: str) -> str:
    code = raw.strip().lower()
    if code.endswith(".json"):
        code = code[:-5]
    return code


def find_largest_lang_file(directory: Path | None) -> Path | None:
    """Return the largest top-level *.json file in directory (the recommended language file)."""
    if directory is None or not directory.is_dir():
        return None
    candidates = [
        p
        for p in directory.iterdir()
        if p.is_file() and p.suffix.lower() == ".json" and not p.name.startswith(".")
    ]
    if not candidates:
        return None
    return max(candidates, key=lambda p: (p.stat().st_size, p.name))


def list_lang_codes(lang_dir: Path) -> list[str]:
    if not lang_dir.is_dir():
        return []
    codes = {
        p.stem.lower()
        for p in lang_dir.iterdir()
        if p.is_file() and p.suffix.lower() == ".json" and not p.name.startswith(".")
    }
    return sorted(codes, key=natural_key)


def detect_project_root(start: Path | None) -> Path | None:
    if start is None:
        return None
    cur = start.resolve()
    if cur.is_file():
        cur = cur.parent
    for candidate in (cur, *cur.parents):
        if (candidate / "build.gradle").is_file() or (candidate / ".git").exists():
            return candidate
    return None


def find_default_lang_dir(explicit: str | None = None) -> Path:
    if explicit:
        return Path(explicit).expanduser().resolve()
    seeds = [Path.cwd(), Path(__file__).resolve().parent]
    for seed in seeds:
        for base in (seed, *seed.parents):
            candidate = base / LANG_REL
            if candidate.is_dir():
                return candidate.resolve()
    return (Path.cwd() / LANG_REL).resolve()


@dataclass(frozen=True)
class FileFormat:
    indent: str = "  "
    newline: str = "\n"
    bom: bool = False
    trailing_newline: bool = True

    @classmethod
    def from_bytes(cls, raw: bytes) -> "FileFormat":
        bom = raw.startswith(b"\xef\xbb\xbf")
        text = raw.decode("utf-8-sig")
        newline = "\r\n" if "\r\n" in text else "\n"
        norm = text.replace("\r\n", "\n")
        indent = "  "
        for line in norm.split("\n")[1:30]:
            stripped = line.lstrip(" \t")
            if stripped.startswith('"'):
                prefix = line[: len(line) - len(stripped)]
                if prefix:
                    indent = "\t" if prefix.startswith("\t") else prefix
                    break
        trailing = norm.endswith("\n")
        return cls(indent=indent, newline=newline, bom=bom, trailing_newline=trailing)

    def dumps(self, data: dict[str, Any]) -> bytes:
        text = json.dumps(data, ensure_ascii=False, indent=self.indent)
        if self.newline != "\n":
            text = text.replace("\n", self.newline)
        if self.trailing_newline:
            text += self.newline
        return text.encode("utf-8-sig" if self.bom else "utf-8")


def read_lang_file(path: Path) -> tuple[dict[str, Any], FileFormat]:
    raw = path.read_bytes()
    fmt = FileFormat.from_bytes(raw)
    data = json.loads(raw.decode("utf-8-sig"))
    if not isinstance(data, dict):
        raise ValueError(f"{path.name} 顶层不是 JSON 对象")
    return data, fmt


def write_lang_file_atomic(path: Path, data: dict[str, Any], fmt: FileFormat) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    payload = fmt.dumps(data)
    fd, tmp_name = tempfile.mkstemp(prefix=".lang_write_", suffix=".tmp", dir=str(path.parent))
    try:
        with os.fdopen(fd, "wb") as fh:
            fh.write(payload)
            fh.flush()
            os.fsync(fh.fileno())
        os.replace(tmp_name, path)
    except BaseException:
        try:
            os.unlink(tmp_name)
        except OSError:
            pass
        raise


def ordered_for_save(
    working: dict[str, Any],
    original_keys: Iterable[str],
    reference_order: Iterable[str],
) -> dict[str, Any]:
    orig = [k for k in original_keys if k in working]
    used = set(orig)
    ref_new = [k for k in reference_order if k in working and k not in used]
    used.update(ref_new)
    rest = [k for k in working if k not in used]
    return {k: working[k] for k in orig + ref_new + rest}


def unique_backup_dir(base: Path) -> Path:
    stamp = datetime.now().strftime("%Y%m%d_%H%M%S")
    cand = base / stamp
    n = 1
    while cand.exists():
        cand = base / f"{stamp}_{n}"
        n += 1
    return cand


def backup_root_for(lang_dir: Path, project_root: Path | None) -> Path:
    if project_root is not None:
        return project_root / "build" / "lang-backups"
    return lang_dir / "_backups"


# ---------------------------------------------------------------------------
# Java source parsing for the settings catalog
# ---------------------------------------------------------------------------


def strip_java_comments(src: str) -> str:
    out: list[str] = []
    i = 0
    n = len(src)
    while i < n:
        ch = src[i]
        nxt = src[i + 1] if i + 1 < n else ""
        if ch == '"':
            out.append(ch)
            i += 1
            while i < n:
                c = src[i]
                out.append(c)
                i += 1
                if c == "\\" and i < n:
                    out.append(src[i])
                    i += 1
                elif c == '"':
                    break
        elif ch == "'":
            out.append(ch)
            i += 1
            while i < n:
                c = src[i]
                out.append(c)
                i += 1
                if c == "\\" and i < n:
                    out.append(src[i])
                    i += 1
                elif c == "'":
                    break
        elif ch == "/" and nxt == "/":
            while i < n and src[i] != "\n":
                i += 1
        elif ch == "/" and nxt == "*":
            i += 2
            while i + 1 < n and not (src[i] == "*" and src[i + 1] == "/"):
                if src[i] == "\n":
                    out.append("\n")
                i += 1
            i += 2
        else:
            out.append(ch)
            i += 1
    return "".join(out)


def split_java_args(s: str, sep: str = ",") -> list[str]:
    args: list[str] = []
    cur: list[str] = []
    depth = 0
    in_str = False
    in_char = False
    i = 0
    while i < len(s):
        ch = s[i]
        if in_str or in_char:
            cur.append(ch)
            if ch == "\\" and i + 1 < len(s):
                cur.append(s[i + 1])
                i += 2
                continue
            if (in_str and ch == '"') or (in_char and ch == "'"):
                in_str = False
                in_char = False
        else:
            if ch == '"':
                in_str = True
                cur.append(ch)
            elif ch == "'":
                in_char = True
                cur.append(ch)
            elif ch in "({[":
                depth += 1
                cur.append(ch)
            elif ch in ")]}":
                depth -= 1
                cur.append(ch)
            elif ch == sep and depth == 0:
                args.append("".join(cur).strip())
                cur = []
            else:
                cur.append(ch)
        i += 1
    tail = "".join(cur).strip()
    if tail or args:
        args.append(tail)
    return args


def find_matching(text: str, open_idx: int, open_ch: str = "(", close_ch: str = ")") -> int:
    depth = 0
    in_str = False
    in_char = False
    i = open_idx
    while i < len(text):
        ch = text[i]
        if in_str or in_char:
            if ch == "\\":
                i += 2
                continue
            if (in_str and ch == '"') or (in_char and ch == "'"):
                in_str = False
                in_char = False
        else:
            if ch == '"':
                in_str = True
            elif ch == "'":
                in_char = True
            elif ch == open_ch:
                depth += 1
            elif ch == close_ch:
                depth -= 1
                if depth == 0:
                    return i
        i += 1
    raise ValueError("Unbalanced delimiter in Java source")


def unescape_java_string(lit: str) -> str:
    body = lit[1:-1]
    out: list[str] = []
    i = 0
    while i < len(body):
        c = body[i]
        if c == "\\" and i + 1 < len(body):
            n = body[i + 1]
            mapping = {"n": "\n", "r": "\r", "t": "\t", '"': '"', "'": "'", "\\": "\\"}
            if n in mapping:
                out.append(mapping[n])
                i += 2
                continue
            if n == "u" and i + 5 < len(body):
                try:
                    out.append(chr(int(body[i + 2 : i + 6], 16)))
                    i += 6
                    continue
                except ValueError:
                    pass
            out.append(n)
            i += 2
        else:
            out.append(c)
            i += 1
    return "".join(out)


def parse_java_string_concat(expr: str, constants: dict[str, str]) -> str | None:
    parts = split_java_args(expr.strip(), sep="+")
    out: list[str] = []
    for part in parts:
        p = part.strip()
        if len(p) >= 2 and p.startswith('"') and p.endswith('"'):
            out.append(unescape_java_string(p))
        elif p in constants:
            out.append(constants[p])
        else:
            return None
    return "".join(out)


def extract_balanced_calls(body: str, names: Iterable[str]) -> list[tuple[str, str]]:
    pattern = re.compile(r"\b(" + "|".join(re.escape(n) for n in names) + r")\s*\(")
    calls: list[tuple[str, str]] = []
    for m in pattern.finditer(body):
        open_idx = m.end() - 1
        close_idx = find_matching(body, open_idx)
        calls.append((m.group(1), body[open_idx + 1 : close_idx]))
    return calls


@dataclass
class SectionSpec:
    enum_name: str
    key: str
    title_key: str


@dataclass
class PageSpec:
    enum_name: str
    key: str
    section_enum: str
    title_key: str


@dataclass
class OptionSpec:
    page_enum: str
    group: str
    path: str
    name_key: str
    kind_label: str
    value_prefixes: list[str] = field(default_factory=list)
    value_exact: list[str] = field(default_factory=list)
    restart: bool = False

    @property
    def tooltip_key(self) -> str:
        return self.name_key + ".tooltip"


@dataclass
class SettingsCatalog:
    sections: list[SectionSpec]
    pages: list[PageSpec]
    groups_prefix: str
    options: list[OptionSpec]
    hub_title_key: str | None
    hub_extra_keys: list[str]

    def settings_key_universe(self, known_keys: set[str]) -> set[str]:
        """Translation keys that belong to the settings screens (labels, headers, values, tooltips)."""
        result: set[str] = set(k for k in self.hub_extra_keys if k in known_keys)
        if self.hub_title_key and self.hub_title_key in known_keys:
            result.add(self.hub_title_key)
        for s in self.sections:
            if s.title_key in known_keys:
                result.add(s.title_key)
        for p in self.pages:
            if p.title_key in known_keys:
                result.add(p.title_key)
        for k in known_keys:
            if k.startswith(self.groups_prefix):
                result.add(k)
        for opt in self.options:
            if opt.name_key in known_keys:
                result.add(opt.name_key)
            if opt.tooltip_key in known_keys:
                result.add(opt.tooltip_key)
            for p in opt.value_prefixes:
                for k in known_keys:
                    if k.startswith(p) and "." not in k[len(p) :] and len(k) > len(p):
                        result.add(k)
            for k in opt.value_exact:
                if k in known_keys:
                    result.add(k)
        # Also catch keys following option.nameKey + "." in known_keys for cycled values.
        for opt in self.options:
            pref = opt.name_key + "."
            for k in known_keys:
                if k.startswith(pref) and not k.endswith(".tooltip") and "." not in k[len(pref) :]:
                    result.add(k)
        return result


def _enum_block(src: str, enum_name: str) -> str:
    m = re.search(r"\benum\s+" + re.escape(enum_name) + r"\b[^{]*\{", src)
    if not m:
        return ""
    end = find_matching(src, m.end() - 1, "{", "}")
    return src[m.end() : end]


def parse_settings_catalog(project_root: Path | None) -> SettingsCatalog | None:
    if project_root is None:
        return None
    catalog_path = project_root / CATALOG_REL
    if not catalog_path.is_file():
        return None
    clean = strip_java_comments(catalog_path.read_text(encoding="utf-8"))
    constants: dict[str, str] = {}
    for m in re.finditer(r'\bString\s+(\w+)\s*=\s*"([^"]*)"\s*;', clean):
        constants[m.group(1)] = m.group(2)

    sec_prefix = "caustica.sodium.section."
    page_prefix = "caustica.sodium.page."
    groups_prefix = "caustica.sodium.group."
    sec_block = _enum_block(clean, "Section")
    page_block = _enum_block(clean, "Page")
    for m in re.finditer(r'return\s+"(caustica\.[^"]+)"\s*\+', sec_block):
        sec_prefix = m.group(1)
    for m in re.finditer(r'return\s+"(caustica\.[^"]+)"\s*\+', page_block):
        page_prefix = m.group(1)
    gm = re.search(r'groupKey\s*\([^)]*\)\s*\{\s*return\s+"([^"]+)"', clean)
    if gm:
        groups_prefix = gm.group(1)

    sections: list[SectionSpec] = []
    for m in re.finditer(r'\b([A-Z][A-Z0-9_]*)\s*\(\s*"([^"]+)"\s*\)', sec_block):
        sections.append(SectionSpec(m.group(1), m.group(2), sec_prefix + m.group(2)))

    pages: list[PageSpec] = []
    for m in re.finditer(
        r'\b([A-Z][A-Z0-9_]*)\s*\(\s*"([^"]+)"\s*,\s*Section\.([A-Z0-9_]+)\s*\)', page_block
    ):
        pages.append(PageSpec(m.group(1), m.group(2), m.group(3), page_prefix + m.group(2)))

    restart_paths: set[str] = set()
    rm = re.search(r"RESTART_PATHS\s*=\s*Set\.of\((.*?)\)\s*;", clean, re.S)
    if rm:
        restart_paths = set(re.findall(r'"([^"]+)"', rm.group(1)))

    fn_literals: dict[str, tuple[list[str], list[str]]] = {}
    for m in re.finditer(
        r"private\s+static\s+Component\s+(\w+)\s*\([^)]*\)\s*\{(.*?)\n    \}", clean, re.S
    ):
        body = m.group(2)
        prefixes: list[str] = []
        exact: list[str] = []
        for lm in re.finditer(
            r'(?:(RT|SETTING)\s*\+\s*"([^"]+)"|translatable\(\s*"([^"]+)")\s*(\+?)', body
        ):
            if lm.group(1):
                s = constants.get(lm.group(1), "") + lm.group(2)
            else:
                s = lm.group(3)
            if lm.group(4) == "+":
                prefixes.append(s)
            else:
                exact.append(s)
        fn_literals[m.group(1)] = (prefixes, exact)

    helpers = ["toggle", "count", "percent", "scaled", "cycled", "countWithReadout"]
    kind_map = {
        "toggle": "开关",
        "count": "整数滑条",
        "percent": "百分比",
        "scaled": "数值滑条",
        "cycled": "循环选项",
        "countWithReadout": "预设/回显",
    }
    options: list[OptionSpec] = []
    try:
        bstart = clean.index("List<Option> build()")
        bopen = clean.index("{", bstart)
        bclose = find_matching(clean, bopen, "{", "}")
        build_body = clean[bopen + 1 : bclose]
    except (ValueError, IndexError):
        build_body = ""

    for helper, argstr in extract_balanced_calls(build_body, helpers):
        a = split_java_args(argstr)
        if len(a) < 5:
            continue
        page_enum = a[1].strip().split(".")[-1]
        group = parse_java_string_concat(a[2], constants)
        path = parse_java_string_concat(a[3], constants)
        name_key = parse_java_string_concat(a[4], constants)
        if not page_enum or group is None or path is None or not name_key:
            continue
        value_prefixes: list[str] = []
        value_exact: list[str] = []
        if helper == "count":
            for extra in a[10:]:
                extra_s = extra.strip()
                if extra_s.startswith("Gate.") or extra_s.startswith("Impact."):
                    continue
                lit = parse_java_string_concat(extra_s, constants)
                if lit is not None and lit.endswith("."):
                    value_prefixes.append(lit)
        for fn_name in re.findall(r"(?:->|::)\s*(\w+)\s*\(", argstr):
            if fn_name in fn_literals:
                p, e = fn_literals[fn_name]
                value_prefixes.extend(p)
                value_exact.extend(e)
        options.append(
            OptionSpec(
                page_enum=page_enum,
                group=group,
                path=path,
                name_key=name_key,
                kind_label=kind_map.get(helper, helper),
                value_prefixes=list(dict.fromkeys(value_prefixes)),
                value_exact=list(dict.fromkeys(value_exact)),
                restart=path in restart_paths,
            )
        )

    hub_title_key: str | None = None
    hub_extra: list[str] = []
    for rel in (HUB_REL, RTVIDEO_REL):
        fpath = project_root / rel
        if not fpath.is_file():
            continue
        jtext = strip_java_comments(fpath.read_text(encoding="utf-8"))
        if rel == HUB_REL:
            tm = re.search(r'Component\.translatable\(\s*"([^"]+)"\s*\)', jtext)
            if tm:
                hub_title_key = tm.group(1)
            continue
        for tm in re.finditer(r'Component\.translatable\(\s*"([^"]+)"', jtext):
            key = tm.group(1)
            if key.startswith("options.") or key.startswith("caustica.sodium."):
                continue
            if key not in hub_extra:
                hub_extra.append(key)

    return SettingsCatalog(
        sections=sections,
        pages=pages,
        groups_prefix=groups_prefix,
        options=options,
        hub_title_key=hub_title_key,
        hub_extra_keys=hub_extra,
    )


# ---------------------------------------------------------------------------
# Navigation model (maps every language key to an editor location)
# ---------------------------------------------------------------------------


@dataclass
class NavNode:
    node_id: str
    section_enum: str | None
    title_key: str | None
    fallback_title: str
    page: PageSpec | None = None
    # blocks: ("group", group_key_or_None, hint_text) | ("page_button", PageSpec)
    #         | ("option", OptionSpec, value_keys_list) | ("key", key_str)
    blocks: list[tuple] = field(default_factory=list)


def resolve_option_value_keys(
    opt: OptionSpec,
    known_keys: list[str],
    option_name_keys: set[str],
    tooltip_keys: set[str],
) -> list[str]:
    found: set[str] = set(opt.value_exact)
    prefixes = list(opt.value_prefixes) + [opt.name_key + "."]
    for k in known_keys:
        if k in option_name_keys or k in tooltip_keys or k.endswith(".tooltip"):
            continue
        for p in prefixes:
            if k.startswith(p):
                rest = k[len(p) :]
                if rest and "." not in rest:
                    found.add(k)
                    break
    return sorted(found, key=lambda k: natural_key(k.rsplit(".", 1)[-1] + "|" + k))


def build_navigation(
    catalog: SettingsCatalog | None,
    known_keys: list[str],
) -> tuple[dict[str, NavNode], list[str], dict[str, str], set[str]]:
    """Build nodes for Tab 1 and guarantee every key in known_keys appears in a rendered block."""
    nodes: dict[str, NavNode] = {}
    order: list[str] = []
    key_to_node: dict[str, str] = {}
    placed: set[str] = set()
    known_set = set(known_keys)

    def add_block(node_id: str, block: tuple, block_keys: Iterable[str]) -> None:
        nodes[node_id].blocks.append(block)
        for k in block_keys:
            if k not in placed:
                placed.add(k)
                key_to_node[k] = node_id

    option_name_keys = {o.name_key for o in catalog.options} if catalog else set()
    option_tooltip_keys = {o.tooltip_key for o in catalog.options} if catalog else set()

    # 1. Hub: window/header/restart labels, section band titles and one button per page.
    hub = NavNode("hub", None, catalog.hub_title_key if catalog else None, "主界面与入口按钮")
    nodes[hub.node_id] = hub
    order.append(hub.node_id)

    hub_simple: list[str] = []
    if catalog and catalog.hub_title_key:
        hub_simple.append(catalog.hub_title_key)
    if catalog:
        for k in catalog.hub_extra_keys:
            if k not in hub_simple:
                hub_simple.append(k)
    for k in ("caustica.options.rt.restartNeeded", "caustica.options.rt.header"):
        if k in known_set and k not in hub_simple:
            hub_simple.append(k)

    add_block("hub", ("group", None, "窗口标题、分区入口标题与重启提示后缀"), [])
    for k in hub_simple:
        if k in known_set or (catalog and k in catalog.hub_extra_keys):
            add_block("hub", ("key", k), [k])

    if catalog:
        for sec in catalog.sections:
            add_block("hub", ("group", sec.title_key, f"{sec.title_key}（主界面分组带标题）"), [sec.title_key])
            for p in catalog.pages:
                if p.section_enum == sec.enum_name:
                    add_block("hub", ("page_button", p), [p.title_key])

    # 2. One node per catalog page, grouped by catalog groups in display order.
    if catalog:
        for p in catalog.pages:
            node_id = "page:" + p.enum_name
            page_opts = [o for o in catalog.options if o.page_enum == p.enum_name]
            node = NavNode(node_id, p.section_enum, p.title_key, p.key, page=p)
            nodes[node_id] = node
            order.append(node_id)
            groups: list[str] = []
            for o in page_opts:
                if o.group not in groups:
                    groups.append(o.group)
            for g in groups:
                gkey = catalog.groups_prefix + g
                g_opts = [o for o in page_opts if o.group == g]
                hint_suffix = "（本页仅一组时游戏内不显示此小标题）" if len(groups) <= 1 else ""
                add_block(node_id, ("group", gkey, gkey + hint_suffix), [gkey] if gkey in known_set else [])
                for opt in g_opts:
                    vkeys = resolve_option_value_keys(opt, known_keys, option_name_keys, option_tooltip_keys)
                    block_keys = [opt.name_key, opt.tooltip_key] + vkeys
                    add_block(node_id, ("option", opt, vkeys), block_keys)

    # 3. Remaining keys from any language file go to themed catch-all nodes so nothing is unreachable.
    def add_misc(node_id: str, short_title: str, full_desc: str, keys: list[str]) -> None:
        keys = [k for k in keys if k not in placed]
        if not keys:
            return
        n = NavNode(node_id, None, None, short_title)
        nodes[node_id] = n
        order.append(node_id)
        add_block(node_id, ("group", None, full_desc), [])
        for k in keys:
            add_block(node_id, ("key", k), [k])

    add_misc("misc:hotkeys", "按键绑定与快捷键", "按键绑定（key.*）与快捷键状态提示（caustica.hotkey.*）", [k for k in known_keys if k.startswith("caustica.hotkey.") or k.startswith("key.")])
    add_misc("misc:settings_extra", "其他设置键（未在目录中）", "caustica.setting.* 中未绑定到当前 CausticaSettings 目录的键（旧版遗留或其他语言专有键）", [k for k in known_keys if k not in placed and k.startswith("caustica.setting.")])
    add_misc("misc:messages", "其他光线追踪文本/消息", "其他 caustica.options.rt.* 键（截图与渲染消息、状态提示，或未绑定到具体按钮的文本）", [k for k in known_keys if k not in placed and k.startswith("caustica.options.rt.")])
    if catalog:
        add_misc("misc:groups", "其余分组标题键", "未在当前分页目录中显示的 caustica.sodium.group.* 分组标题键", [k for k in known_keys if k not in placed and k.startswith(catalog.groups_prefix)])
    add_misc("misc:other", "其余语言键", "其余所有未归类语言键", [k for k in known_keys if k not in placed])

    ordered_nodes = {nid: nodes[nid] for nid in order}
    return ordered_nodes, order, key_to_node, placed


def compute_missing_keys(
    ref_data: dict[str, Any],
    target_data: dict[str, Any],
    scope: str,
    settings_keys: set[str],
) -> list[str]:
    base_keys = [k for k, v in ref_data.items() if isinstance(v, str)]
    if scope == "仅设置界面键":
        base_keys = [k for k in base_keys if k in settings_keys]
    return [k for k in base_keys if k not in target_data]


# ---------------------------------------------------------------------------
# Missing-key export and translated import (pure logic)
# ---------------------------------------------------------------------------


def build_export_payload(
    missing_by_lang: dict[str, list[str]],
    ref_data: dict[str, Any],
    prefill: bool = True,
    flat: bool = False,
) -> dict[str, Any]:
    if flat:
        if len(missing_by_lang) != 1:
            raise ValueError("单语言扁平 JSON 只能包含 1 个目标语言")
        only_list = next(iter(missing_by_lang.values()))
        return {k: (ref_data.get(k, "") if prefill else "") for k in only_list}
    return {
        lang: {k: (ref_data.get(k, "") if prefill else "") for k in keys}
        for lang, keys in missing_by_lang.items()
    }


@dataclass
class ParsedImport:
    mode: str  # "grouped" or "flat"
    grouped: dict[str, dict[str, str]] = field(default_factory=dict)
    flat: dict[str, str] = field(default_factory=dict)
    warnings: list[str] = field(default_factory=list)


def _clean_entries(raw: dict[str, Any], label: str, warnings: list[str]) -> dict[str, str]:
    out: dict[str, str] = {}
    skipped = 0
    non_str = 0
    for k, v in raw.items():
        if not isinstance(k, str) or not k:
            skipped += 1
            continue
        if isinstance(v, str):
            out[k] = v
        elif isinstance(v, bool):
            out[k] = "true" if v else "false"
            non_str += 1
        elif isinstance(v, (int, float)):
            out[k] = str(v)
            non_str += 1
        elif v is None:
            out[k] = ""
            non_str += 1
        else:
            skipped += 1
    if non_str:
        warnings.append(f"{label} 中 {non_str} 个非字符串值已转换为文本")
    if skipped:
        warnings.append(f"{label} 忽略了 {skipped} 个非文本条目")
    return out


def parse_import_object(obj: Any) -> ParsedImport:
    if not isinstance(obj, dict):
        raise ValueError("导入文件的顶层必须是 JSON 对象（{}）")
    if not obj:
        return ParsedImport(mode="flat", flat={})

    meaningful = {k: v for k, v in obj.items() if not (isinstance(k, str) and k.startswith("_"))}
    if not meaningful:
        raise ValueError("文件只有 _ 开头的注释字段，没有可导入的翻译内容")

    dict_vals = [isinstance(v, dict) for v in meaningful.values()]
    if all(dict_vals):
        grouped: dict[str, dict[str, str]] = {}
        warnings: list[str] = []
        for raw_code, sub in meaningful.items():
            if not isinstance(raw_code, str):
                raise ValueError(f"分组键 {raw_code!r} 不是语言代码")
            code = normalize_lang_code(raw_code)
            if not is_valid_lang_code(code):
                raise ValueError(f"无效或不安全的语言代码：{raw_code!r}（应为如 zh_cn 的形式）")
            entries = _clean_entries(sub, code, warnings)
            if code in grouped:
                grouped[code].update(entries)
            else:
                grouped[code] = entries
        return ParsedImport(mode="grouped", grouped=grouped, warnings=warnings)

    if not any(dict_vals):
        warnings = []
        flat = _clean_entries(meaningful, "文件", warnings)
        return ParsedImport(mode="flat", flat=flat, warnings=warnings)

    raise ValueError(
        "顶层格式混杂：按语言分组时每个语言代码的值都必须是对象，例如 "
        '{"zh_cn": {"键": "译文"}}；单语言扁平格式则为 {"键": "译文"}'
    )


def parse_import_file(path: Path) -> ParsedImport:
    raw = path.read_bytes()
    try:
        text = raw.decode("utf-8-sig")
    except UnicodeDecodeError as exc:
        raise ValueError(f"文件不是有效的 UTF-8 编码：{exc}") from exc
    try:
        obj = json.loads(text)
    except json.JSONDecodeError as exc:
        raise ValueError(f"JSON 语法错误（第 {exc.lineno} 行，第 {exc.colno} 列）：{exc.msg}") from exc
    return parse_import_object(obj)


def infer_lang_from_filename(filename: str, known_codes: Iterable[str]) -> str | None:
    stem = Path(filename).stem.lower()
    known = {c.lower() for c in known_codes}
    if stem in known:
        return stem
    m = re.search(r"(?:^|[^a-z0-9])([a-z]{2}_[a-z]{2})(?:[^a-z0-9]|$)", stem)
    if m:
        return m.group(1)
    return None


@dataclass
class PlanRow:
    key: str
    action: str  # 新增 / 覆盖 / 无变化 / 跳过空值 / 跳过已有
    new_value: str
    old_value: Any


@dataclass
class TargetPlan:
    code: str
    path: Path
    exists: bool
    fmt: FileFormat
    merged: dict[str, Any]
    rows: list[PlanRow]
    added: int
    overwritten: int
    skipped: int
    unchanged: int

    @property
    def change_count(self) -> int:
        return self.added + self.overwritten


def plan_target_merge(
    code: str,
    entries: dict[str, str],
    original: dict[str, Any],
    path: Path,
    fmt: FileFormat,
    exists: bool,
    ignore_empty: bool,
    only_missing: bool,
) -> TargetPlan:
    merged = copy.deepcopy(original)
    rows: list[PlanRow] = []
    added = overwritten = skipped = unchanged = 0
    for k, v in entries.items():
        old = original.get(k, None)
        if ignore_empty and v == "":
            skipped += 1
            rows.append(PlanRow(k, "跳过空值", v, old))
        elif k in original and only_missing:
            skipped += 1
            rows.append(PlanRow(k, "跳过已有", v, old))
        elif k in original:
            if original[k] == v:
                unchanged += 1
                rows.append(PlanRow(k, "无变化", v, old))
            else:
                merged[k] = v
                overwritten += 1
                rows.append(PlanRow(k, "覆盖", v, old))
        else:
            merged[k] = v
            added += 1
            rows.append(PlanRow(k, "新增", v, None))
    return TargetPlan(code, path, exists, fmt, merged, rows, added, overwritten, skipped, unchanged)


def plan_entries_for(parsed: ParsedImport, code: str) -> dict[str, str]:
    if parsed.mode == "grouped":
        return parsed.grouped.get(code, {})
    return parsed.flat


def build_import_plans(
    parsed: ParsedImport,
    flat_targets: list[str],
    lang_dir: Path,
    fallback_fmt: FileFormat,
    ignore_empty: bool = True,
    only_missing: bool = False,
) -> list[TargetPlan]:
    incoming_codes: list[str] = []
    if parsed.mode == "grouped":
        for raw_code in parsed.grouped:
            code = normalize_lang_code(raw_code)
            if not is_valid_lang_code(code):
                raise ValueError(f"无效语言代码：{raw_code}")
            if code not in incoming_codes:
                incoming_codes.append(code)
    else:
        for raw_code in flat_targets:
            code = normalize_lang_code(raw_code)
            if not is_valid_lang_code(code):
                raise ValueError(f"无效目标语言代码：{raw_code!r}（应形如 zh_cn）")
            if code not in incoming_codes:
                incoming_codes.append(code)

    plans: list[TargetPlan] = []
    for code in incoming_codes:
        path = lang_dir / f"{code}.json"
        if path.parent.resolve() != lang_dir.resolve():
            raise ValueError(f"目标路径越界：{path}")
        exists = path.is_file()
        if exists:
            original, fmt = read_lang_file(path)
        else:
            original, fmt = {}, fallback_fmt
        plans.append(
            plan_target_merge(
                code, plan_entries_for(parsed, code), original, path, fmt, exists, ignore_empty, only_missing
            )
        )
    return plans


def execute_import_plans(
    parsed: ParsedImport,
    flat_targets: list[str],
    lang_dir: Path,
    fallback_fmt: FileFormat,
    ignore_empty: bool = True,
    only_missing: bool = False,
    backup: bool = True,
    project_root: Path | None = None,
) -> tuple[list[TargetPlan], Path | None]:
    """Apply import to disk; re-read and back up each target immediately before replacing it."""
    planned = build_import_plans(
        parsed, flat_targets, lang_dir, fallback_fmt, ignore_empty, only_missing
    )
    backup_dir: Path | None = None
    result_plans: list[TargetPlan] = []
    written_count = 0

    for plan in planned:
        entries = plan_entries_for(parsed, plan.code)
        if plan.path.is_file():
            disk_data, disk_fmt = read_lang_file(plan.path)
            exists = True
        else:
            disk_data, disk_fmt = {}, plan.fmt
            exists = False
        fresh = plan_target_merge(
            plan.code, entries, disk_data, plan.path, disk_fmt, exists, ignore_empty, only_missing
        )
        should_write = fresh.change_count > 0 or (not exists and bool(fresh.merged))
        if not should_write:
            result_plans.append(fresh)
            continue

        if backup and exists:
            if backup_dir is None:
                base = backup_root_for(lang_dir, project_root)
                backup_dir = unique_backup_dir(base)
                backup_dir.mkdir(parents=True, exist_ok=True)
            shutil.copy2(plan.path, backup_dir / plan.path.name)
        write_lang_file_atomic(plan.path, fresh.merged, disk_fmt)
        fresh.exists = True
        result_plans.append(fresh)
        written_count += 1

    if written_count == 0:
        return result_plans, None
    return result_plans, backup_dir


# ---------------------------------------------------------------------------
# Minecraft legacy § formatting codes (colors, styles, hex colors)
# ---------------------------------------------------------------------------

MC_COLORS: dict[str, str] = {
    "0": "#000000", "1": "#0000aa", "2": "#00aa00", "3": "#00aaaa",
    "4": "#aa0000", "5": "#aa00aa", "6": "#ffaa00", "7": "#aaaaaa",
    "8": "#555555", "9": "#5555ff", "a": "#55ff55", "b": "#55ffff",
    "c": "#ff5555", "d": "#ff55ff", "e": "#ffff55", "f": "#ffffff",
}

MC_STYLE_NAMES: dict[str, str] = {
    "k": "混淆", "l": "粗体", "m": "删除线", "n": "下划线", "o": "斜体", "r": "重置",
}

_OBF_ASCII = "abcdefghijklmnopqrstuvwxyz0123456789#%&*"
_OBF_CJK = "天地玄黄宇宙洪荒日月星辰山川草木风云雷电光影明暗"


@dataclass(frozen=True)
class McStyle:
    color: str = "#ffffff"
    bold: bool = False
    italic: bool = False
    underline: bool = False
    strikethrough: bool = False
    obfuscated: bool = False


@dataclass
class McRun:
    text: str
    style: McStyle


def _hex_color_from_sequence(text: str, i: int) -> str | None:
    """Parse vanilla Java §x§R§R§G§G§B§B (14 chars) starting at index i; return #rrggbb or None."""
    if i + 14 > len(text) or text[i] != "§" or text[i + 1].lower() != "x":
        return None
    digits: list[str] = []
    for offset in (2, 4, 6, 8, 10, 12):
        if text[i + offset] != "§":
            return None
        d = text[i + offset + 1].lower()
        if d not in "0123456789abcdef":
            return None
        digits.append(d)
    return "#" + "".join(digits)


def parse_mc_runs(text: str, default_color: str = "#ffffff") -> tuple[list[McRun], list[str]]:
    """Split a string with legacy § codes into styled runs. Newlines stay inside run text.

    Unknown § sequences are kept literally in the output and reported in warnings so mistakes stay visible.
    """
    runs: list[McRun] = []
    warnings: list[str] = []
    style = McStyle(color=default_color)
    buf: list[str] = []

    def flush() -> None:
        if buf:
            s = "".join(buf)
            if runs and runs[-1].style == style:
                runs[-1].text += s
            else:
                runs.append(McRun(s, style))
            buf.clear()

    i = 0
    n = len(text or "")
    s = text or ""
    while i < n:
        if s[i] != "§":
            buf.append(s[i])
            i += 1
            continue
        if i + 1 >= n:
            warnings.append("末尾有孤立的 §（后面缺少颜色/样式代码字符）")
            buf.append("§")
            i += 1
            continue
        code = s[i + 1].lower()
        if code == "x":
            hx = _hex_color_from_sequence(s, i)
            if hx is not None:
                flush()
                style = McStyle(
                    color=hx, bold=style.bold, italic=style.italic, underline=style.underline,
                    strikethrough=style.strikethrough, obfuscated=style.obfuscated,
                )
                i += 14
                continue
            warnings.append("不完整的 §x 颜色码（完整写法是 §x§R§R§G§G§B§B，共 14 个字符）")
            buf.append(s[i : i + 2])
            i += 2
            continue
        flush()
        if code in MC_COLORS:
            style = McStyle(
                color=MC_COLORS[code], bold=style.bold, italic=style.italic, underline=style.underline,
                strikethrough=style.strikethrough, obfuscated=style.obfuscated,
            )
        elif code == "k":
            style = McStyle(style.color, style.bold, style.italic, style.underline, style.strikethrough, True)
        elif code == "l":
            style = McStyle(style.color, True, style.italic, style.underline, style.strikethrough, style.obfuscated)
        elif code == "o":
            style = McStyle(style.color, style.bold, True, style.underline, style.strikethrough, style.obfuscated)
        elif code == "n":
            style = McStyle(style.color, style.bold, style.italic, True, style.strikethrough, style.obfuscated)
        elif code == "m":
            style = McStyle(style.color, style.bold, style.italic, style.underline, True, style.obfuscated)
        elif code == "r":
            style = McStyle(color=default_color)
        else:
            warnings.append(f"无法识别的格式码 §{s[i + 1]}（Minecraft Java 版支持 §0-§f、§k-§o、§r 与 §x 十六进制）")
            buf.append(s[i : i + 2])
            i += 2
            continue
        i += 2
    flush()
    # Deduplicate warnings preserving order.
    return runs, list(dict.fromkeys(warnings))


def strip_mc_formatting(text: str) -> str:
    runs, _ = parse_mc_runs(text or "")
    return "".join(r.text for r in runs)


def mc_shadow_color(hex_color: str) -> str:
    """Vanilla drop-shadow darkening (~25% of each channel)."""
    h = (hex_color or "#ffffff").lstrip("#")
    if len(h) != 6:
        h = "ffffff"
    try:
        r, g, b = int(h[0:2], 16), int(h[2:4], 16), int(h[4:6], 16)
    except ValueError:
        r, g, b = 255, 255, 255
    return f"#{r // 4:02x}{g // 4:02x}{b // 4:02x}"


def _obfuscate_char(ch: str, seed: int) -> str:
    if ch.isspace():
        return ch
    if ord(ch) > 0x2E80:
        return _OBF_CJK[seed % len(_OBF_CJK)]
    if ch.isdigit():
        return str((seed * 3 + 7) % 10)
    return _OBF_ASCII[(seed * 5 + 3) % len(_OBF_ASCII)]


def layout_mc_lines(
    text: str,
    max_w: float,
    max_lines: int,
    measure_fn: Callable[[str, McStyle], float],
    default_color: str = "#ffffff",
) -> list[list[McRun]]:
    """Wrap formatted text into lines of McRun, honoring hard newlines, styles and § resets.

    measure_fn(text, style) returns pixel width. Empty inner lists represent blank lines.
    """
    runs, _ = parse_mc_runs(text or "", default_color)
    hard: list[list[tuple[str, McStyle]]] = [[]]
    obf_seed = 0
    for r in runs:
        for ch in r.text:
            if ch == "\n":
                hard.append([])
            else:
                if r.style.obfuscated:
                    ch = _obfuscate_char(ch, obf_seed)
                    obf_seed += 1
                hard[-1].append((ch, r.style))
    if len(hard) == 1 and not hard[0]:
        return [[McRun("", McStyle(color=default_color))]] if (text or "") == "" else [[]]

    ell = "…"

    def slice_to_runs(chars: list[tuple[str, McStyle]], a: int, b: int, add_ellipsis: bool = False) -> list[McRun]:
        out: list[McRun] = []
        for ch, st in chars[a:b]:
            if out and out[-1].style == st:
                out[-1].text += ch
            else:
                out.append(McRun(ch, st))
        if add_ellipsis:
            st = chars[b - 1][1] if b > a else McStyle(color=default_color)
            if out and out[-1].style == st:
                out[-1].text += ell
            else:
                out.append(McRun(ell, st))
        return out

    def chars_width(chars: list[tuple[str, McStyle]], a: int, b: int) -> float:
        return sum(measure_fn(ch, st) for ch, st in chars[a:b])

    out_lines: list[list[McRun]] = []
    stopped = False
    for line_idx, chars in enumerate(hard):
        if len(out_lines) >= max_lines:
            stopped = True
            break
        n = len(chars)
        if n == 0:
            out_lines.append([])
            continue
        pos = 0
        first_seg_on_hard = True
        while pos < n:
            if len(out_lines) >= max_lines:
                stopped = True
                break
            if not first_seg_on_hard:
                while pos < n and chars[pos][0] == " ":
                    pos += 1
            first_seg_on_hard = False
            if pos >= n:
                break
            lo, hi = pos + 1, n
            best = pos + 1
            while lo <= hi:
                mid = (lo + hi) // 2
                if chars_width(chars, pos, mid) <= max_w:
                    best = mid
                    lo = mid + 1
                else:
                    hi = mid - 1
            last_allowed = len(out_lines) == max_lines - 1
            rem_nonspace = any(ch.strip() for ch, _ in chars[best:])
            more_hard_lines = any(len(hc) > 0 for hc in hard[line_idx + 1 :])
            needs_more = rem_nonspace or more_hard_lines

            if not needs_more:
                out_lines.append(slice_to_runs(chars, pos, best))
                pos = n
            elif last_allowed:
                end = best
                st_ref = chars[pos][1]
                while end > pos + 1 and chars_width(chars, pos, end) + measure_fn(ell, st_ref) > max_w:
                    end -= 1
                out_lines.append(slice_to_runs(chars, pos, end, add_ellipsis=True))
                pos = n
                stopped = True
            else:
                sp = -1
                for k in range(best - 1, pos, -1):
                    if chars[k][0] == " " and k > pos + max(0, (best - pos) // 3):
                        sp = k
                        break
                if sp != -1:
                    out_lines.append(slice_to_runs(chars, pos, sp))
                    pos = sp + 1
                else:
                    out_lines.append(slice_to_runs(chars, pos, best))
                    pos = best
        if stopped:
            break
    return out_lines[:max_lines]


class HistoryStacks:
    """Snapshot-based undo/redo for one language buffer, with typing-burst coalescing."""

    def __init__(self, max_entries: int = 150, coalesce_seconds: float = 0.9) -> None:
        self.max_entries = max_entries
        self.coalesce_seconds = coalesce_seconds
        self.undo_stack: list[dict[str, Any]] = []
        self.redo_stack: list[dict[str, Any]] = []
        self.coalesce_key: str | None = None
        self.coalesce_ts: float = 0.0

    def break_coalesce(self) -> None:
        self.coalesce_key = None

    def _trim_undo(self) -> None:
        if len(self.undo_stack) > self.max_entries:
            del self.undo_stack[: len(self.undo_stack) - self.max_entries]

    def record(
        self,
        before: dict[str, Any],
        after: dict[str, Any],
        coalesce_key: str | None = None,
        now: float | None = None,
    ) -> bool:
        """Record a change before -> after. Returns True if a new undo entry was pushed."""
        if before == after:
            if coalesce_key is None:
                self.break_coalesce()
            return False
        t = time.monotonic() if now is None else now
        if (
            coalesce_key is not None
            and self.coalesce_key == coalesce_key
            and (t - self.coalesce_ts) <= self.coalesce_seconds
            and self.undo_stack
        ):
            self.coalesce_ts = t
            self.redo_stack.clear()
            return False
        self.undo_stack.append(dict(before))
        self._trim_undo()
        self.redo_stack.clear()
        self.coalesce_key = coalesce_key
        self.coalesce_ts = t
        return True

    def push_external_before(self, before: dict[str, Any], after: dict[str, Any]) -> bool:
        """Record a discrete external buffer replacement (never coalesced)."""
        if before == after:
            self.break_coalesce()
            return False
        self.undo_stack.append(dict(before))
        self._trim_undo()
        self.redo_stack.clear()
        self.break_coalesce()
        return True

    def undo(self, current: dict[str, Any]) -> dict[str, Any] | None:
        if not self.undo_stack:
            self.break_coalesce()
            return None
        prev = self.undo_stack.pop()
        self.redo_stack.append(dict(current))
        self.break_coalesce()
        return dict(prev)

    def redo(self, current: dict[str, Any]) -> dict[str, Any] | None:
        if not self.redo_stack:
            self.break_coalesce()
            return None
        nxt = self.redo_stack.pop()
        self.undo_stack.append(dict(current))
        self.break_coalesce()
        return dict(nxt)

    def clear(self) -> None:
        self.undo_stack.clear()
        self.redo_stack.clear()
        self.break_coalesce()

    @property
    def can_undo(self) -> bool:
        return bool(self.undo_stack)

    @property
    def can_redo(self) -> bool:
        return bool(self.redo_stack)


# ---------------------------------------------------------------------------
# Tkinter UI helpers
# ---------------------------------------------------------------------------


class ScrollFrame(ttk.Frame):
    def __init__(self, master: tk.Misc, min_content_width: int = 0, **kwargs: Any) -> None:
        super().__init__(master, **kwargs)
        self.min_content_width = min_content_width
        self.canvas = tk.Canvas(
            self,
            bg=PALETTE["bg"],
            highlightthickness=0,
            bd=0,
            width=min_content_width if min_content_width > 0 else 400,
        )
        self.vbar = ttk.Scrollbar(self, orient="vertical", command=self.canvas.yview)
        self.canvas.configure(yscrollcommand=self.vbar.set)
        self.vbar.pack(side="right", fill="y")
        self.canvas.pack(side="left", fill="both", expand=True)
        self.content = tk.Frame(self.canvas, bg=PALETTE["bg"])
        self.win_id = self.canvas.create_window((0, 0), window=self.content, anchor="nw")
        self.content.bind("<Configure>", self._on_content_configure)
        self.canvas.bind("<Configure>", self._on_canvas_configure)
        self.canvas.bind("<Enter>", self._bind_wheel)
        self.canvas.bind("<Leave>", self._unbind_wheel)

    def _on_content_configure(self, _event: tk.Event) -> None:
        self.canvas.configure(scrollregion=self.canvas.bbox("all"))

    def _on_canvas_configure(self, event: tk.Event) -> None:
        self.canvas.itemconfigure(self.win_id, width=max(event.width, self.min_content_width))

    def _bind_wheel(self, _event: tk.Event) -> None:
        self.canvas.bind_all("<MouseWheel>", self._on_wheel)

    def _unbind_wheel(self, _event: tk.Event) -> None:
        self.canvas.unbind_all("<MouseWheel>")

    def _on_wheel(self, event: tk.Event) -> None:
        delta = int(-event.delta / 120) if event.delta else 0
        if delta:
            self.canvas.yview_scroll(delta, "units")


def make_entry(master: tk.Misc, textvariable: tk.StringVar, **kw: Any) -> tk.Entry:
    defaults = dict(
        bg=PALETTE["entry_bg"],
        fg=PALETTE["fg"],
        insertbackground=PALETTE["fg"],
        selectbackground=PALETTE["accent"],
        selectforeground="#ffffff",
        relief="flat",
        highlightthickness=1,
        highlightbackground=PALETTE["border"],
        highlightcolor=PALETTE["accent"],
        font=("Microsoft YaHei UI", 10),
    )
    defaults.update(kw)
    return tk.Entry(master, textvariable=textvariable, **defaults)


def setup_style(root: tk.Tk) -> None:
    for name in ("TkDefaultFont", "TkTextFont", "TkHeadingFont", "TkMenuFont"):
        try:
            tkfont.nametofont(name).configure(family="Microsoft YaHei UI", size=10)
        except tk.TclError:
            pass
    root.configure(bg=PALETTE["bg"])
    style = ttk.Style(root)
    try:
        style.theme_use("clam")
    except tk.TclError:
        pass

    style.configure(".", background=PALETTE["bg"], foreground=PALETTE["fg"], font=("Microsoft YaHei UI", 10))
    style.configure("TFrame", background=PALETTE["bg"])
    style.configure("Panel.TFrame", background=PALETTE["panel"])
    style.configure("TLabel", background=PALETTE["bg"], foreground=PALETTE["fg"])
    style.configure("Panel.TLabel", background=PALETTE["panel"], foreground=PALETTE["fg"])
    style.configure("BgMuted.TLabel", background=PALETTE["bg"], foreground=PALETTE["muted"], font=("Microsoft YaHei UI", 9))
    style.configure("Title.TLabel", background=PALETTE["bg"], foreground=PALETTE["fg"], font=("Microsoft YaHei UI", 13, "bold"))
    style.configure("Section.TLabel", background=PALETTE["bg"], foreground=PALETTE["fg"], font=("Microsoft YaHei UI", 11, "bold"))

    style.configure(
        "TButton",
        background=PALETTE["mc_btn"],
        foreground=PALETTE["fg"],
        bordercolor=PALETTE["border"],
        focuscolor=PALETTE["accent"],
        padding=(10, 5),
        relief="flat",
    )
    style.map("TButton", background=[("active", "#4b4f5a"), ("disabled", "#2b2d32")], foreground=[("disabled", "#777")])
    style.configure("Accent.TButton", background=PALETTE["accent"], foreground="#ffffff", bordercolor=PALETTE["accent"])
    style.map("Accent.TButton", background=[("active", PALETTE["accent_hover"]), ("disabled", "#314566")])
    style.configure("Small.TButton", padding=(6, 2), font=("Microsoft YaHei UI", 9))

    style.configure("TCheckbutton", background=PALETTE["bg"], foreground=PALETTE["fg"])
    style.map("TCheckbutton", background=[("active", PALETTE["bg"])], indicatorcolor=[("selected", PALETTE["accent"])])

    style.configure(
        "TCombobox",
        fieldbackground=PALETTE["entry_bg"],
        background=PALETTE["mc_btn"],
        foreground=PALETTE["fg"],
        arrowcolor=PALETTE["fg"],
        bordercolor=PALETTE["border"],
        padding=(6, 4),
    )
    style.map("TCombobox", fieldbackground=[("readonly", PALETTE["entry_bg"])], foreground=[("readonly", PALETTE["fg"])])

    style.configure("TNotebook", background=PALETTE["bg"], borderwidth=0)
    style.configure("TNotebook.Tab", background=PALETTE["panel"], foreground=PALETTE["muted"], padding=(18, 9), font=("Microsoft YaHei UI", 10, "bold"))
    style.map("TNotebook.Tab", background=[("selected", PALETTE["bg"])], foreground=[("selected", PALETTE["fg"])])

    style.configure(
        "Treeview",
        background=PALETTE["panel"],
        fieldbackground=PALETTE["panel"],
        foreground=PALETTE["fg"],
        bordercolor=PALETTE["border"],
        rowheight=25,
        font=("Microsoft YaHei UI", 10),
    )
    style.map("Treeview", background=[("selected", "#2d4a73")], foreground=[("selected", "#ffffff")])
    style.configure("Treeview.Heading", background=PALETTE["mc_btn"], foreground=PALETTE["fg"], relief="flat", padding=(6, 5))
    style.map("Treeview.Heading", background=[("active", "#4b4f5a")])

    style.configure("TPanedwindow", background=PALETTE["bg"])


# ---------------------------------------------------------------------------
# Main application
# ---------------------------------------------------------------------------


class LangEditorApp:
    PREVIEW_CAP = 2000

    def __init__(
        self,
        root: tk.Tk,
        lang_dir: Path | None = None,
        project_root: Path | None = None,
        initial_lang: str | None = None,
        initial_ref: str | None = None,
    ) -> None:
        self.root = root
        self.root.title(f"bettercaustica 设置界面语言编辑器（{MOD_ID}）")
        self.root.geometry("1480x940")
        self.root.minsize(1180, 780)
        self.root.protocol("WM_DELETE_WINDOW", self.on_close)

        self.lang_dir = (lang_dir or find_default_lang_dir()).resolve()
        self.project_root = project_root or detect_project_root(self.lang_dir) or detect_project_root(Path(__file__).parent)

        self.lang_data: dict[str, dict[str, Any]] = {}
        self.lang_formats: dict[str, FileFormat] = {}
        self.lang_sizes: dict[str, int] = {}
        self.working: dict[str, dict[str, Any]] = {}
        self.catalog: SettingsCatalog | None = None
        self.settings_keys: set[str] = set()
        self.known_keys: list[str] = []
        self.known_key_set: set[str] = set()
        self.nodes: dict[str, NavNode] = {}
        self.node_order: list[str] = []
        self.key_to_node: dict[str, str] = {}
        self.extra_keys: list[str] = []
        self._open_option_details: set[str] = set()

        self.edit_lang = ""
        self.ref_lang = ""
        self.current_node_id = "hub"
        self._view_is_filter = False
        self._tree_guard_after: str | None = None
        self._current_view_keys: list[str] = []
        self._cleanup: list[Callable[[], None]] = []
        self._tree_guard = False
        self._lang_combo_guard = False
        self._ref_combo_guard = False
        self._tree_debounce: str | None = None
        self._search_debounce: str | None = None
        self._import_debounce: str | None = None
        self._export_guard = False
        self._import_target_guard = False

        self.last_export_dir = self.lang_dir
        self.last_import_dir = self.lang_dir
        self.last_export_path: Path | None = None
        self.last_backup_dir: Path | None = None

        self.current_parsed_import: ParsedImport | None = None
        self.current_import_path: Path | None = None
        self.import_target_codes: list[str] = []
        self.export_list_codes: list[str] = []
        self.export_target_data: dict[str, dict[str, Any]] = {}
        self._largest_banners: list[Callable[[], None]] = []
        self._last_text_widget: tk.Misc | None = None
        self._styled_font_cache: dict = {}
        self._histories: dict[str, HistoryStacks] = {}
        self._undo_depth = 0
        self._history_mute = False
        self._programmatic_edit = False
        self._side_refreshers: list[Callable[[], None]] = []
        self._text_committers: dict[str, Callable[[], None]] = {}
        self.tip_pv_canvas: tk.Canvas | None = None

        setup_style(self.root)
        self._build_shell()
        self.reload_everything(initial_lang=initial_lang, initial_ref=initial_ref)

    # ---- model loading and state helpers -----------------------------------------------------

    def _load_disk_languages(self) -> list[str]:
        errors: list[str] = []
        data_map: dict[str, dict[str, Any]] = {}
        fmt_map: dict[str, FileFormat] = {}
        size_map: dict[str, int] = {}
        if self.lang_dir.is_dir():
            for p in sorted(self.lang_dir.glob("*.json"), key=lambda x: natural_key(x.stem)):
                if p.name.startswith("."):
                    continue
                try:
                    d, fmt = read_lang_file(p)
                except Exception as exc:  # noqa: BLE001
                    errors.append(f"{p.name}: {exc}")
                    continue
                data_map[p.stem.lower()] = d
                fmt_map[p.stem.lower()] = fmt
                size_map[p.stem.lower()] = p.stat().st_size
        self.lang_data = data_map
        self.lang_formats = fmt_map
        self.lang_sizes = size_map
        return errors

    def _reference_order(self, ref_code: str | None = None) -> list[str]:
        code = ref_code or self.ref_lang
        if code and code in self.lang_data:
            return [k for k in self.lang_data[code] if isinstance(k, str)]
        if "en_us" in self.lang_data:
            return list(self.lang_data["en_us"].keys())
        largest = find_largest_lang_file(self.lang_dir)
        if largest and largest.stem.lower() in self.lang_data:
            return list(self.lang_data[largest.stem.lower()].keys())
        return []

    def _rebuild_model(self) -> None:
        self.catalog = parse_settings_catalog(self.project_root)
        all_known: list[str] = []
        seen: set[str] = set()
        ref_order = self._reference_order()
        for k in ref_order + [k for d in self.lang_data.values() for k in d] + self.extra_keys:
            if isinstance(k, str) and k not in seen:
                seen.add(k)
                all_known.append(k)
        self.known_keys = all_known
        self.known_key_set = set(all_known)
        if self.catalog:
            self.settings_keys = self.catalog.settings_key_universe(self.known_key_set)
        else:
            self.settings_keys = set(all_known)
        self.nodes, self.node_order, self.key_to_node, _ = build_navigation(self.catalog, all_known)

    def reload_everything(self, initial_lang: str | None = None, initial_ref: str | None = None) -> None:
        self._histories.clear()
        self._undo_depth = 0
        self._history_mute = False
        self._programmatic_edit = False
        self._text_committers.clear()
        errors = self._load_disk_languages()
        codes = list(self.lang_data.keys())
        self.working = {c: copy.deepcopy(d) for c, d in self.lang_data.items()}
        self.extra_keys = []
        self._open_option_details.clear()

        self.edit_lang = (
            initial_lang
            if initial_lang and (initial_lang in self.lang_data or is_valid_lang_code(initial_lang))
            else ("zh_cn" if "zh_cn" in self.lang_data else (codes[0] if codes else "en_us"))
        )
        self.working_for(self.edit_lang)
        self.ref_lang = (
            initial_ref
            if initial_ref and initial_ref in self.lang_data
            else ("en_us" if "en_us" in self.lang_data else (codes[0] if codes else self.edit_lang))
        )
        self.current_node_id = "hub"

        self._rebuild_model()
        self.lang_dir_var.set(str(self.lang_dir))
        self._populate_lang_combos()
        self._rebuild_nav_tree()
        self.show_node("hub")
        self.refresh_export_ref_defaults()
        self.refresh_export_target_list(select_all_initial=True)
        self.reset_import_targets(initial=True)
        self.update_dirty_label()

        largest = find_largest_lang_file(self.lang_dir)
        largest_txt = f"{largest.name} ({human_size(largest.stat().st_size)})" if largest else "无"
        self.set_status(
            f"已加载 {len(self.lang_data)} 个语言文件 · 解析到设置选项 "
            f"{len(self.catalog.options) if self.catalog else 0} 个 · 体积最大语言文件：{largest_txt}"
        )
        if errors:
            messagebox.showwarning("部分语言文件读取失败", "\n".join(errors), parent=self.root)
        if self.catalog is None:
            messagebox.showwarning(
                "未找到设置目录源码",
                f"未能在 {self.project_root} 找到 CausticaSettings.java。\n"
                "仍可按语言键列表编辑；如需完整还原设置界面按钮，请点击上方“项目…”选择仓库根目录。",
                parent=self.root,
            )

    def reference_dict(self) -> dict[str, Any]:
        return self.lang_data.get(self.ref_lang, {})

    def working_for(self, lang: str) -> dict[str, Any]:
        return self.working.setdefault(lang, {})

    def is_lang_dirty(self, code: str) -> bool:
        return self.working.get(code, {}) != self.lang_data.get(code, {})

    def dirty_codes(self) -> list[str]:
        return [c for c in self.working if self.is_lang_dirty(c)]

    # ---- shell ------------------------------------------------------------------------------

    def _build_shell(self) -> None:
        top = ttk.Frame(self.root, padding=(12, 8))
        top.pack(fill="x")
        ttk.Label(top, text="语言目录：").pack(side="left")
        self.lang_dir_var = tk.StringVar(value=str(self.lang_dir))
        dir_entry = make_entry(top, self.lang_dir_var, width=50)
        dir_entry.pack(side="left", padx=(0, 6), ipady=3)
        ttk.Button(top, text="浏览…", command=self.browse_lang_dir).pack(side="left", padx=2)
        ttk.Button(top, text="项目…", command=self.browse_project_root).pack(side="left", padx=2)
        ttk.Button(top, text="重新加载", command=self.manual_reload).pack(side="left", padx=2)
        ttk.Button(top, text="打开语言目录", command=self.open_lang_dir_in_os).pack(side="left", padx=2)

        self.notebook = ttk.Notebook(self.root)
        self.notebook.pack(fill="both", expand=True, padx=10, pady=(0, 4))

        self.tab_edit = ttk.Frame(self.notebook)
        self.tab_io = ttk.Frame(self.notebook)
        self.notebook.add(self.tab_edit, text="  设置界面按钮语言编辑  ")
        self.notebook.add(self.tab_io, text="  缺失键导出 / 导入（合并单文件）  ")

        self._build_edit_tab(self.tab_edit)
        self._build_io_tab(self.tab_io)

        status_bar = ttk.Frame(self.root, padding=(12, 4))
        status_bar.pack(fill="x", side="bottom")
        self.status_var = tk.StringVar(value="就绪")
        ttk.Label(status_bar, textvariable=self.status_var, style="BgMuted.TLabel").pack(side="left", fill="x", expand=True)
        self.open_backup_btn = ttk.Button(status_bar, text="打开备份目录", style="Small.TButton", command=self.open_backup_dir)
        self.open_backup_btn.pack(side="right")
        self.open_backup_btn.state(["disabled"])

        self.root.bind("<Control-s>", self.on_ctrl_s)
        self.root.bind("<Control-f>", self.on_ctrl_f)
        self.root.bind("<Control-z>", self.undo_edit)
        self.root.bind("<Control-y>", self.redo_edit)
        self.root.bind("<Control-Z>", self.redo_edit)
        self.root.bind("<Control-Shift-z>", self.redo_edit)

    def set_status(self, text: str) -> None:
        self.status_var.set(text)

    # ---- Tab 1 build & navigation ------------------------------------------------------------

    def _build_edit_tab(self, parent: ttk.Frame) -> None:
        bar1 = ttk.Frame(parent, padding=(8, 8, 8, 4))
        bar1.pack(fill="x")
        ttk.Label(bar1, text="编辑语言：").pack(side="left")
        self.edit_lang_var = tk.StringVar()
        self.edit_lang_combo = ttk.Combobox(bar1, textvariable=self.edit_lang_var, width=11, values=[], state="normal")
        self.edit_lang_combo.pack(side="left", padx=(2, 4))
        self.edit_lang_combo.bind("<<ComboboxSelected>>", self.on_edit_lang_selected)
        self.edit_lang_combo.bind("<Return>", self.on_edit_lang_selected)
        self.edit_lang_info_var = tk.StringVar()
        ttk.Label(bar1, textvariable=self.edit_lang_info_var, style="BgMuted.TLabel").pack(side="left", padx=(0, 12))

        ttk.Label(bar1, text="参考对照语言：").pack(side="left")
        self.ref_lang_var = tk.StringVar()
        self.ref_lang_combo = ttk.Combobox(bar1, textvariable=self.ref_lang_var, width=9, state="readonly")
        self.ref_lang_combo.pack(side="left", padx=(2, 12))
        self.ref_lang_combo.bind("<<ComboboxSelected>>", self.on_ref_lang_selected)

        ttk.Label(bar1, text="搜索：").pack(side="left")
        self.search_var = tk.StringVar()
        self.search_entry = make_entry(bar1, self.search_var, width=22)
        self.search_entry.pack(side="left", padx=(2, 2))
        self.search_var.trace_add("write", self._on_search_changed)
        ttk.Button(bar1, text="清空", style="Small.TButton", command=self.clear_filters).pack(side="left", padx=(0, 8))

        self.only_missing_var = tk.BooleanVar(value=False)
        ttk.Checkbutton(bar1, text="仅看缺失键", variable=self.only_missing_var, command=self._apply_filter_mode).pack(side="left", padx=4)
        self.mark_missing_var = tk.BooleanVar(value=True)
        ttk.Checkbutton(bar1, text="预览标出缺失键(缺)", variable=self.mark_missing_var, command=lambda: self.render_preview(True)).pack(side="left", padx=4)

        bar2 = ttk.Frame(parent, padding=(8, 0, 8, 6))
        bar2.pack(fill="x")
        self.undo_btn = ttk.Button(bar2, text="撤销 (Ctrl+Z)", style="Small.TButton", command=self.undo_edit)
        self.undo_btn.pack(side="left", padx=(0, 3))
        self.redo_btn = ttk.Button(bar2, text="重做 (Ctrl+Y)", style="Small.TButton", command=self.redo_edit)
        self.redo_btn.pack(side="left", padx=(0, 8))
        ttk.Button(bar2, text="保存当前语言 (Ctrl+S)", style="Accent.TButton", command=self.save_current_language).pack(side="left", padx=(0, 6))
        self.save_all_btn = ttk.Button(bar2, text="保存全部已修改", command=self.save_all_languages)
        self.save_all_btn.pack(side="left", padx=3)
        ttk.Button(bar2, text="用参考文补齐当前语言缺失", command=self.fill_all_missing_with_ref).pack(side="left", padx=3)
        ttk.Button(bar2, text="放弃当前未保存修改", command=self.discard_current_language).pack(side="left", padx=3)
        ttk.Button(bar2, text="新增键…", command=self.open_add_key_dialog).pack(side="left", padx=3)
        self.backup_var = tk.BooleanVar(value=True)
        ttk.Checkbutton(bar2, text="写入前备份", variable=self.backup_var).pack(side="left", padx=8)

        self.dirty_var = tk.StringVar(value="")
        self.dirty_label = ttk.Label(bar2, textvariable=self.dirty_var, style="BgMuted.TLabel")
        self.dirty_label.pack(side="right")

        # Three panes: left navigation, center in-game preview, right editing sidebar.
        paned = tk.PanedWindow(
            parent, orient="horizontal", bg=PALETTE["bg"], bd=0, sashwidth=5,
            sashrelief="flat", showhandle=False, opaqueresize=True,
        )
        paned.pack(fill="both", expand=True, padx=8, pady=(0, 4))

        left = ttk.Frame(paned)
        center = ttk.Frame(paned)
        right = ttk.Frame(paned)
        paned.add(left, width=226, minsize=180, stretch="never")
        paned.add(center, minsize=480, stretch="always")
        paned.add(right, width=410, minsize=340, stretch="never")

        # Left navigation tree.
        left_inner = tk.Frame(left, bg=PALETTE["panel"])
        left_inner.pack(fill="both", expand=True, padx=(0, 2))
        tk.Label(left_inner, text="设置界面结构", bg=PALETTE["panel"], fg=PALETTE["fg"], font=("Microsoft YaHei UI", 9, "bold"), anchor="w", padx=8, pady=6).pack(fill="x")
        tree_frame = tk.Frame(left_inner, bg=PALETTE["panel"])
        tree_frame.pack(fill="both", expand=True)
        self.nav_tree = ttk.Treeview(tree_frame, show="tree", selectmode="browse")
        tree_sb = ttk.Scrollbar(tree_frame, orient="vertical", command=self.nav_tree.yview)
        self.nav_tree.configure(yscrollcommand=tree_sb.set)
        self.nav_tree.pack(side="left", fill="both", expand=True)
        tree_sb.pack(side="right", fill="y")
        self.nav_tree.bind("<<TreeviewSelect>>", self.on_tree_select)
        self.nav_tree.tag_configure("section", foreground=PALETTE["warn"], font=("Microsoft YaHei UI", 9, "bold"))
        self.nav_tree.tag_configure("hub", foreground=PALETTE["accent_hover"])
        self.tree_item_node = {}
        self.node_tree_item = {}

        # Center in-game preview.
        pv_top = tk.Frame(center, bg=PALETTE["panel"], highlightbackground=PALETTE["border"], highlightthickness=1)
        pv_top.pack(fill="x", padx=(2, 2), pady=(0, 3))
        ttk.Button(pv_top, text="← 主界面", style="Small.TButton", command=lambda: self.goto_node("hub")).pack(side="left", padx=(4, 6), pady=4)
        self.preview_breadcrumb_var = tk.StringVar(value="主界面")
        tk.Label(pv_top, textvariable=self.preview_breadcrumb_var, bg=PALETTE["panel"], fg=PALETTE["fg"], font=("Microsoft YaHei UI", 10, "bold"), anchor="w").pack(side="left")
        tk.Label(pv_top, text="单击按钮在右侧编辑 · 双击分页按钮进入 · 悬停看 tooltip", bg=PALETTE["panel"], fg=PALETTE["muted"], font=("Microsoft YaHei UI", 8)).pack(side="right", padx=8)

        pv_frame = tk.Frame(center, bg="#181818", highlightbackground="#3a3a3a", highlightthickness=1)
        pv_frame.pack(fill="both", expand=True, padx=2)
        self.preview_canvas = tk.Canvas(pv_frame, bg="#202020", highlightthickness=0, bd=0)
        pv_vbar = ttk.Scrollbar(pv_frame, orient="vertical", command=self.preview_canvas.yview)
        self.preview_canvas.configure(yscrollcommand=pv_vbar.set)
        self.preview_canvas.pack(side="left", fill="both", expand=True)
        pv_vbar.pack(side="right", fill="y")
        self.preview_canvas.bind("<Button-1>", self._on_preview_click)
        self.preview_canvas.bind("<Double-Button-1>", self._on_preview_double)
        self.preview_canvas.bind("<Motion>", self._on_preview_motion)
        self.preview_canvas.bind("<Leave>", self._on_preview_leave)
        self.preview_canvas.bind("<Enter>", self._on_preview_enter)
        self.preview_canvas.bind("<Configure>", lambda _e: self.render_preview(True))

        self.preview_status_var = tk.StringVar(value="")
        tk.Label(center, textvariable=self.preview_status_var, bg=PALETTE["bg"], fg=PALETTE["muted"], font=("Microsoft YaHei UI", 8), anchor="w", padx=6).pack(fill="x", pady=(2, 0))

        # Right editing sidebar.
        side_outer = tk.Frame(right, bg=PALETTE["panel"], highlightbackground=PALETTE["border"], highlightthickness=1)
        side_outer.pack(fill="both", expand=True, padx=(2, 0))

        side_head = tk.Frame(side_outer, bg=PALETTE["panel"])
        side_head.pack(fill="x", padx=10, pady=(8, 2))
        tk.Label(side_head, text="侧边栏编辑", bg=PALETTE["panel"], fg=PALETTE["accent_hover"], font=("Microsoft YaHei UI", 11, "bold")).pack(side="left")
        ttk.Button(side_head, text="下一个 →", style="Small.TButton", command=lambda: self._step_selection(1)).pack(side="right", padx=(4, 0))
        ttk.Button(side_head, text="← 上一个", style="Small.TButton", command=lambda: self._step_selection(-1)).pack(side="right")

        self.side_context_var = tk.StringVar(value="点击中间预览里的任意按钮即可编辑")
        tk.Label(side_outer, textvariable=self.side_context_var, bg=PALETTE["panel"], fg=PALETTE["muted"], font=("Microsoft YaHei UI", 9), anchor="w", justify="left", wraplength=370).pack(fill="x", padx=10)

        self.mini_canvas = tk.Canvas(side_outer, bg=PALETTE["panel"], height=58, highlightthickness=0, bd=0)
        self.mini_canvas.pack(fill="x", padx=10, pady=(6, 4))

        self._build_format_palette(side_outer)

        self.side_scroll = ScrollFrame(side_outer)
        self.side_scroll.content.configure(bg=PALETTE["panel"])
        self.side_scroll.canvas.configure(bg=PALETTE["panel"])
        self.side_scroll.pack(fill="both", expand=True)
        self.side_fields = self.side_scroll.content

        side_bottom = tk.Frame(side_outer, bg=PALETTE["panel"])
        side_bottom.pack(fill="x", padx=10, pady=8)
        ttk.Button(side_bottom, text="保存当前语言", style="Accent.TButton", command=self.save_current_language).pack(fill="x")

        self.selected_item = None
        self.selected_id = None
        self._view_items: list = []
        self._preview_hits: list = []
        self._hover_idx = None
        self._side_cleanup: list = []
        self.field_setters: dict = {}
        self._preview_redraw_job: str | None = None
        self._mc_font_cache: dict = {}

    def _populate_lang_combos(self) -> None:
        self._lang_combo_guard = True
        self._ref_combo_guard = True
        try:
            codes = sorted(set(self.lang_data.keys()) | set(self.working.keys()), key=natural_key)
            self.edit_lang_combo.configure(values=codes)
            self.ref_lang_combo.configure(values=[c for c in codes if c in self.lang_data] or codes)
            self.edit_lang_var.set(self.edit_lang)
            self.ref_lang_var.set(self.ref_lang)
            self._update_edit_lang_info()
        finally:
            self._lang_combo_guard = False
            self._ref_combo_guard = False

    def _update_edit_lang_info(self) -> None:
        if not hasattr(self, "edit_lang_info_var"):
            return
        d = self.working_for(self.edit_lang)
        ref = self.reference_dict()
        missing = sum(1 for k in ref if isinstance(ref[k], str) and k not in d)
        size = self.lang_sizes.get(self.edit_lang)
        size_txt = f" · {human_size(size)}" if size is not None else " · 未写入磁盘"
        self.edit_lang_info_var.set(f"共 {len(d)} 键 · 较参考缺 {missing} 键{size_txt}")

    def on_edit_lang_selected(self, _event: tk.Event | None = None) -> None:
        if self._lang_combo_guard:
            return
        code = normalize_lang_code(self.edit_lang_var.get())
        if not code:
            self.edit_lang_var.set(self.edit_lang)
            return
        if not is_valid_lang_code(code):
            messagebox.showwarning("语言代码格式不正确", f"{code!r} 不是有效的语言代码（应形如 zh_cn、en_us）。", parent=self.root)
            self.edit_lang_var.set(self.edit_lang)
            return
        changed = code != self.edit_lang
        self.edit_lang = code
        self.working_for(code)
        self._populate_lang_combos()
        self._rebuild_nav_tree()
        self._apply_filter_mode()
        if changed:
            self.set_status(f"正在编辑语言：{code}（切换语言不会丢失内存中尚未保存的修改）")

    def on_ref_lang_selected(self, _event: tk.Event | None = None) -> None:
        if self._ref_combo_guard:
            return
        self.ref_lang = self.ref_lang_var.get().strip().lower()
        self._rebuild_model()
        self._rebuild_nav_tree()
        self._apply_filter_mode()
        self._update_edit_lang_info()

    def _node_display_title(self, node: NavNode) -> str:
        w = self.working_for(self.edit_lang)
        ref = self.reference_dict()
        if node.title_key:
            val = w.get(node.title_key) or ref.get(node.title_key)
            if isinstance(val, str) and val:
                return val
        return node.fallback_title

    def _stat_keys_for_node(self, node: NavNode) -> list[str]:
        keys: list[str] = []
        seen: set[str] = set()
        w = self.working_for(self.edit_lang)
        for b in node.blocks:
            if b[0] == "key":
                cand = [b[1]]
            elif b[0] == "option":
                _, opt, vkeys = b
                cand = [opt.name_key, opt.tooltip_key] + list(vkeys)
            elif b[0] == "page_button":
                cand = [b[1].title_key]
            elif b[0] == "group" and b[1]:
                cand = [b[1]]
            else:
                cand = []
            for k in cand:
                if (k in self.known_key_set or k in w) and k not in seen:
                    seen.add(k)
                    keys.append(k)
        return keys

    def _rebuild_nav_tree(self) -> None:
        self.nav_tree.delete(*self.nav_tree.get_children())
        self.tree_item_node.clear()
        self.node_tree_item.clear()

        def add_item(parent: str, text: str, node_id: str | None, tag: str = "") -> str:
            item = self.nav_tree.insert(parent, "end", text=text, open=True, tags=(tag,) if tag else ())
            if node_id:
                self.tree_item_node[item] = node_id
                self.node_tree_item[node_id] = item
            return item

        hub_node = self.nodes.get("hub")
        if hub_node:
            add_item("", "⌂ " + self._node_display_title(hub_node), "hub", "hub")

        if self.catalog:
            for sec in self.catalog.sections:
                sec_label = self.working_for(self.edit_lang).get(sec.title_key) or self.reference_dict().get(sec.title_key) or sec.key
                sec_item = add_item("", f"{sec_label}（{sec.key}）", None, "section")
                for node_id in self.node_order:
                    node = self.nodes[node_id]
                    if node.section_enum == sec.enum_name:
                        ref = self.reference_dict()
                        w = self.working_for(self.edit_lang)
                        miss = sum(1 for k in self._stat_keys_for_node(node) if k not in w and k in ref)
                        suffix = f"  [缺{miss}]" if miss else ""
                        add_item(sec_item, self._node_display_title(node) + suffix, node_id)

        page_like = [
            nid
            for nid in self.node_order
            if nid != "hub" and not nid.startswith("misc:") and self.nodes[nid].section_enum is None
        ]
        if page_like:
            grp = add_item("", "设置分页", None, "section")
            for nid in page_like:
                add_item(grp, self._node_display_title(self.nodes[nid]), nid)

        for nid in [nid for nid in self.node_order if nid.startswith("misc:")]:
            node = self.nodes[nid]
            stat_keys = self._stat_keys_for_node(node)
            ref = self.reference_dict()
            w = self.working_for(self.edit_lang)
            miss = sum(1 for k in stat_keys if k not in w and k in ref)
            label = node.fallback_title + (f" [缺{miss}]" if miss else "")
            add_item("", label, nid)

        self._sync_tree_selection_to_current(see=True)

    def schedule_tree_labels_refresh(self) -> None:
        if self._tree_debounce:
            try:
                self.root.after_cancel(self._tree_debounce)
            except Exception:
                pass
        self._tree_debounce = self.root.after(450, self._refresh_tree_labels_only)

    def _refresh_tree_labels_only(self) -> None:
        self._tree_debounce = None
        for item, node_id in list(self.tree_item_node.items()):
            if not self.nav_tree.exists(item):
                continue
            node = self.nodes.get(node_id)
            if not node:
                continue
            stat_keys = self._stat_keys_for_node(node)
            ref = self.reference_dict()
            w = self.working_for(self.edit_lang)
            miss = sum(1 for k in stat_keys if k not in w and k in ref)
            if node_id == "hub":
                text = "⌂ " + self._node_display_title(node)
            elif node.section_enum is not None or node.page is not None:
                text = self._node_display_title(node) + (f"  [缺{miss}]" if miss else "")
            else:
                text = node.fallback_title + (f" [缺{miss}]" if miss else "")
            self.nav_tree.item(item, text=text)

    def _release_tree_guard_idle(self) -> None:
        self._tree_guard_after = None
        self._tree_guard = False

    def _sync_tree_selection_to_current(self, see: bool = True) -> None:
        if self._tree_guard_after is not None:
            try:
                self.root.after_cancel(self._tree_guard_after)
            except Exception:
                pass
            self._tree_guard_after = None
        self._tree_guard = True
        item = self.node_tree_item.get(self.current_node_id)
        if item and self.nav_tree.exists(item):
            parent = self.nav_tree.parent(item)
            while parent:
                self.nav_tree.item(parent, open=True)
                parent = self.nav_tree.parent(parent)
            self.nav_tree.selection_set(item)
            self.nav_tree.focus(item)
            if see:
                self.nav_tree.see(item)
        # Hold the guard until queued Treeview virtual events have drained, then release at idle.
        self._tree_guard_after = self.root.after_idle(self._release_tree_guard_idle)

    def on_tree_select(self, _event: tk.Event) -> None:
        if self._tree_guard:
            return
        sel = self.nav_tree.selection()
        if not sel:
            return
        node_id = self.tree_item_node.get(sel[0])
        if not node_id:
            return
        if node_id == self.current_node_id and not self._view_is_filter:
            return
        if self._filter_active():
            self.search_var.set("")
            self.only_missing_var.set(False)
        self.show_node(node_id)

    def goto_node(self, node_id: str) -> None:
        if node_id not in self.nodes:
            return
        if self._filter_active():
            self.search_var.set("")
            self.only_missing_var.set(False)
        self.show_node(node_id)
        self._sync_tree_selection_to_current(see=True)

    def _filter_active(self) -> bool:
        return bool(self.search_var.get().strip()) or self.only_missing_var.get()

    def _on_search_changed(self, *_args: Any) -> None:
        if self._search_debounce:
            try:
                self.root.after_cancel(self._search_debounce)
            except Exception:
                pass
        self._search_debounce = self.root.after(220, self._debounced_filter)

    def _debounced_filter(self) -> None:
        self._search_debounce = None
        self._apply_filter_mode()

    def clear_filters(self) -> None:
        if self._search_debounce:
            try:
                self.root.after_cancel(self._search_debounce)
            except Exception:
                pass
            self._search_debounce = None
        self.search_var.set("")
        self.only_missing_var.set(False)
        self.show_node(self.current_node_id)

    def _clear_sidebar(self) -> None:
        for fn in self._side_cleanup:
            try:
                fn()
            except Exception:
                pass
        self._side_cleanup.clear()
        self.field_setters.clear()
        for child in self.side_fields.winfo_children():
            child.destroy()

    def _schedule_preview_redraw(self) -> None:
        if self._preview_redraw_job is not None:
            try:
                self.root.after_cancel(self._preview_redraw_job)
            except Exception:
                pass
        self._preview_redraw_job = self.root.after(20, self._run_scheduled_preview_redraw)

    def _run_scheduled_preview_redraw(self) -> None:
        self._preview_redraw_job = None
        self.render_preview(True)
        self._draw_mini_preview()
    # ---- entry binding with deletion-safe silent updates

    # ---- entry binding with deletion-safe silent updates -------------------------------------

    def _make_key_var(
        self,
        lang: str,
        key: str,
        on_update: Callable[[], None] | None = None,
        get_entry: Callable[[], tk.Entry | None] | None = None,
        get_badge: Callable[[], tk.Label | None] | None = None,
    ) -> tuple[tk.StringVar, Callable[[str], None], Callable[[], None]]:
        original = self.lang_data.get(lang, {})
        working = self.working_for(lang)
        val = working.get(key, "")
        var = tk.StringVar(value=val if isinstance(val, str) else "")
        silent = {"flag": False}

        def refresh_style() -> None:
            ew = None
            if get_entry is not None:
                try:
                    ew = get_entry()
                except Exception:
                    ew = None
            if ew is not None:
                try:
                    self._apply_entry_bg(ew, key, lang)
                except Exception:
                    pass
            if get_badge is not None:
                try:
                    bl = get_badge()
                except Exception:
                    bl = None
                if bl is not None:
                    try:
                        if key not in working:
                            if key in original:
                                bl.configure(text="保存时移除", fg=PALETTE["red"])
                            elif key in self.reference_dict():
                                bl.configure(text="缺失·留空不写入", fg=PALETTE["warn"])
                            else:
                                bl.configure(text="未添加（参考语言也无此键）", fg=PALETTE["muted"])
                        elif working.get(key) != original.get(key):
                            bl.configure(text="已修改（未保存）", fg=PALETTE["green"])
                        else:
                            bl.configure(text="")
                    except tk.TclError:
                        pass

        def commit_to_working(v: str) -> None:
            if v == "" and key not in original:
                working.pop(key, None)
            else:
                working[key] = v

        def on_write(*_a: Any) -> None:
            if silent["flag"] or self._history_mute:
                return
            ck = None if self._programmatic_edit else f"entry:{key}"
            with self._undo_scope(lang, coalesce_key=ck):
                commit_to_working(var.get())
            refresh_style()
            self.update_dirty_label()
            self._update_edit_lang_info()
            self.schedule_tree_labels_refresh()
            if on_update is not None:
                try:
                    on_update()
                except Exception:
                    pass

        def set_silent(v: str) -> None:
            silent["flag"] = True
            try:
                var.set(v)
            finally:
                silent["flag"] = False
            refresh_style()
            self.update_dirty_label()
            self._update_edit_lang_info()
            self.schedule_tree_labels_refresh()
            if on_update is not None:
                try:
                    on_update()
                except Exception:
                    pass

        tid = var.trace_add("write", on_write)
        self._cleanup.append(lambda v=var, t=tid: v.trace_remove("write", t))
        return var, set_silent, refresh_style

    def _apply_entry_bg(self, entry: tk.Entry, key: str, lang: str) -> None:
        try:
            if not entry.winfo_exists():
                return
            working = self.working_for(lang)
            original = self.lang_data.get(lang, {})
            if key not in working:
                entry.configure(bg=PALETTE["missing_bg"] if key in self.reference_dict() else PALETTE["entry_bg"])
            elif working.get(key) != original.get(key):
                entry.configure(bg=PALETTE["dirty_bg"])
            else:
                entry.configure(bg=PALETTE["entry_bg"])
        except tk.TclError:
            pass

    def update_dirty_label(self) -> None:
        dirty = self.dirty_codes()
        if not dirty:
            self.dirty_var.set("所有语言均已保存")
            self.dirty_label.configure(foreground=PALETTE["green"])
        else:
            cur_dirty = self.edit_lang in dirty
            parts = []
            for c in dirty[:4]:
                orig = self.lang_data.get(c, {})
                w = self.working.get(c, {})
                changed = sum(1 for k in set(orig) | set(w) if orig.get(k) != w.get(k) or (k in orig) != (k in w))
                parts.append(f"{c}:{changed}")
            extra = f" 等{len(dirty)}种" if len(dirty) > 4 else ""
            prefix = "当前语言未保存" if cur_dirty else "其他语言有未保存修改"
            self.dirty_var.set(f"{prefix}（{', '.join(parts)}{extra}）")
            self.dirty_label.configure(foreground=PALETTE["warn"])
        self.save_all_btn.configure(text=f"保存全部已修改 ({len(dirty)})" if dirty else "保存全部已修改")
        self.save_all_btn.state(["!disabled"] if dirty else ["disabled"])
        self._sync_undo_buttons()

    # ---- Undo / redo (per-language editing-buffer history) ----------------------------------

    def _history_for(self, lang: str) -> HistoryStacks:
        h = self._histories.get(lang)
        if h is None:
            h = HistoryStacks()
            self._histories[lang] = h
        return h

    def _sync_undo_buttons(self) -> None:
        if not hasattr(self, "undo_btn"):
            return
        try:
            h = self._history_for(self.edit_lang)
            self.undo_btn.state(["!disabled"] if h.can_undo else ["disabled"])
            self.redo_btn.state(["!disabled"] if h.can_redo else ["disabled"])
        except Exception:
            pass

    @contextmanager
    def _undo_scope(self, lang: str, coalesce_key: str | None = None):
        if self._history_mute:
            yield
            return
        outer = self._undo_depth == 0
        self._undo_depth += 1
        before = dict(self.working_for(lang)) if outer else None
        try:
            yield
        finally:
            self._undo_depth -= 1
        if outer and before is not None:
            after = self.working_for(lang)
            self._history_for(lang).record(before, after, coalesce_key=coalesce_key)
            self._sync_undo_buttons()

    def _bind_undo_shortcuts(self, widget: tk.Misc) -> None:
        # Returning "break" prevents Tk's built-in Entry/Text <<Undo>> from also running on Ctrl+Z.
        widget.bind("<Control-z>", self.undo_edit)
        widget.bind("<Control-y>", self.redo_edit)
        widget.bind("<Control-Z>", self.redo_edit)
        widget.bind("<Control-Shift-z>", self.redo_edit)
        widget.bind("<<Undo>>", lambda _e: "break")
        widget.bind("<<Redo>>", lambda _e: "break")

    def _restore_sidebar_from_working(self, lang: str) -> None:
        w = self.working_for(lang)
        self._history_mute = True
        try:
            for k, setter in list(self.field_setters.items()):
                val = w.get(k, "")
                setter(str(val) if isinstance(val, str) else "")
            for fn in list(self._side_refreshers):
                try:
                    fn()
                except Exception:
                    pass
        finally:
            self._history_mute = False

    def _apply_history_target(self, lang: str, target: dict, label: str) -> None:
        focused = self.root.focus_get()
        cursor_entry: int | None = None
        cursor_text: str | None = None
        if isinstance(focused, tk.Entry):
            try:
                cursor_entry = min(int(focused.index("insert")), len(focused.get()))
            except tk.TclError:
                focused = None
        elif isinstance(focused, tk.Text):
            try:
                cursor_text = str(focused.index("insert"))
            except tk.TclError:
                focused = None

        w = self.working_for(lang)
        w.clear()
        w.update(copy.deepcopy(target))
        self._restore_sidebar_from_working(lang)
        self.render_preview(True)
        self._draw_mini_preview()
        self._refresh_tree_labels_only()
        self.update_dirty_label()
        self._update_edit_lang_info()
        self._update_fmt_status()

        if focused is not None:
            try:
                if focused.winfo_exists():
                    focused.focus_set()
                    if isinstance(focused, tk.Entry) and cursor_entry is not None:
                        focused.icursor(min(cursor_entry, len(focused.get())))
                    elif isinstance(focused, tk.Text) and cursor_text is not None:
                        focused.mark_set("insert", cursor_text)
            except tk.TclError:
                pass
        self._sync_undo_buttons()

    def undo_edit(self, _event: tk.Event | None = None) -> str:
        lang = self.edit_lang
        h = self._history_for(lang)
        cur = dict(self.working_for(lang))
        target = h.undo(cur)
        if target is None:
            self.set_status(f"{lang} 没有可撤销的编辑（撤销针对第 1 标签页的未保存编辑缓冲区）")
            self._sync_undo_buttons()
            return "break"
        self._apply_history_target(lang, target, "undo")
        self.set_status(f"已撤销上一步（{lang}：还可撤销 {len(h.undo_stack)} 步，可重做 {len(h.redo_stack)} 步）")
        return "break"

    def redo_edit(self, _event: tk.Event | None = None) -> str:
        lang = self.edit_lang
        h = self._history_for(lang)
        cur = dict(self.working_for(lang))
        target = h.redo(cur)
        if target is None:
            self.set_status(f"{lang} 没有可重做的操作")
            self._sync_undo_buttons()
            return "break"
        self._apply_history_target(lang, target, "redo")
        self.set_status(f"已重做（{lang}：还可撤销 {len(h.undo_stack)} 步，可重做 {len(h.redo_stack)} 步）")
        return "break"

    # ---- Tab 1 cards -------------------------------------------------------------------------

    # ---- Minecraft-style preview rendering ---------------------------------------------------

    def _mc_font(self, size: int, weight: str = "normal") -> tkfont.Font:
        key = (size, weight)
        f = self._mc_font_cache.get(key)
        if f is None:
            f = tkfont.Font(root=self.root, family="Microsoft YaHei UI", size=size, weight=weight)
            self._mc_font_cache[key] = f
        return f

    def _auto_wrap(self, label: tk.Label) -> None:
        label.bind("<Configure>", lambda e, lbl=label: lbl.configure(wraplength=max(160, e.width)) if lbl.winfo_exists() else None)

    def _wrap_mc_lines(self, text: str, font: tkfont.Font, max_w: float, max_lines: int = 2) -> list[str]:
        text = (text or "").replace("\n", " ")
        if not text:
            return [""]
        if font.measure(text) <= max_w:
            return [text]
        lines: list[str] = []
        pos = 0
        n = len(text)
        while pos < n and len(lines) < max_lines:
            while pos < n and text[pos] == " " and lines:
                pos += 1
            if pos >= n:
                break
            lo, hi = pos + 1, n
            best = pos + 1
            while lo <= hi:
                mid = (lo + hi) // 2
                if font.measure(text[pos:mid]) <= max_w:
                    best = mid
                    lo = mid + 1
                else:
                    hi = mid - 1
            if best >= n or len(lines) == max_lines - 1:
                chunk = text[pos:best]
                if text[best:].strip():
                    while chunk and font.measure(chunk + "…") > max_w:
                        chunk = chunk[:-1]
                    lines.append(chunk.rstrip() + "…")
                else:
                    lines.append(chunk)
                pos = n
            else:
                sp = text.rfind(" ", pos, best + 1)
                if sp > pos + max(1, (best - pos) // 3):
                    lines.append(text[pos:sp].rstrip())
                    pos = sp + 1
                else:
                    lines.append(text[pos:best])
                    pos = best
        return lines or [""]

    def _font_for_style(self, style: McStyle, size: int) -> tkfont.Font:
        key = (size, style.bold, style.italic)
        f = self._styled_font_cache.get(key)
        if f is None:
            f = tkfont.Font(
                root=self.root, family="Microsoft YaHei UI", size=size,
                weight="bold" if style.bold else "normal",
                slant="italic" if style.italic else "roman",
            )
            self._styled_font_cache[key] = f
        return f

    def _measure_styled(self, s: str, style: McStyle, size: int = 10) -> float:
        return self._font_for_style(style, size).measure(s)

    def _layout_styled(self, text: str, max_w: float, max_lines: int, font_size: int = 10, default_color: str = "#ffffff") -> list[list[McRun]]:
        return layout_mc_lines(
            text, max_w, max_lines,
            lambda s, st: self._font_for_style(st, font_size).measure(s),
            default_color=default_color,
        )

    def _line_height(self, font_size: int) -> float:
        return self._mc_font(font_size).metrics("linespace") + 2

    def _runs_width(self, runs: list[McRun], font_size: int) -> float:
        total = 0.0
        for r in runs:
            if r.text:
                total += self._font_for_style(r.style, font_size).measure(r.text)
        return total

    def _draw_styled_lines(
        self,
        canvas: tk.Canvas,
        x_ref: float,
        y_top: float,
        lines_runs: list[list[McRun]],
        font_size: int,
        *,
        align: str = "center",
        default_color: str = "#ffffff",
        draw_shadow: bool = True,
        tags: tuple = (),
    ) -> float:
        lh = self._line_height(font_size)
        for li, runs in enumerate(lines_runs):
            if not runs:
                continue
            ty = y_top + li * lh
            line_w = self._runs_width(runs, font_size)
            x = (x_ref - line_w / 2) if align == "center" else x_ref
            for r in runs:
                if not r.text:
                    continue
                f = self._font_for_style(r.style, font_size)
                rw = f.measure(r.text)
                col = r.style.color or default_color
                if draw_shadow:
                    canvas.create_text(x + 1, ty + 1, text=r.text, fill=mc_shadow_color(col), font=f, anchor="nw", tags=tags)
                canvas.create_text(x, ty, text=r.text, fill=col, font=f, anchor="nw", tags=tags)
                asc = f.metrics("ascent")
                if r.style.underline:
                    uy = ty + asc + 1
                    canvas.create_line(x, uy, x + rw, uy, fill=col, width=1, tags=tags)
                if r.style.strikethrough:
                    sy = ty + asc * 0.55
                    canvas.create_line(x, sy, x + rw, sy, fill=col, width=1, tags=tags)
                x += rw
        return max(1, len(lines_runs)) * lh

    def _button_height(self, text: str, width: float, font_size: int = 10) -> float:
        lines_runs = self._layout_styled(text, max(20, width - 24), 2, font_size, "#ffffff")
        return max(34.0, len(lines_runs) * self._line_height(font_size) + 12.0)

    def _draw_mc_button(
        self,
        canvas: tk.Canvas,
        x0: float,
        y0: float,
        x1: float,
        y1: float,
        text: str,
        *,
        hover: bool = False,
        selected: bool = False,
        font_size: int = 10,
        missing_badge: bool = False,
        tags: tuple = (),
    ) -> None:
        cx0, cy0, cx1, cy1 = x0, y0, x1, y1
        if selected:
            canvas.create_rectangle(cx0 - 3, cy0 - 3, cx1 + 3, cy1 + 3, fill=PALETTE["accent"], outline="", tags=tags)
        border_col = "#ffffff" if hover else "#141414"
        canvas.create_rectangle(x0, y0, x1, y1, fill=border_col, outline="", tags=tags)
        face = "#8a8a8a" if hover else "#737373"
        canvas.create_rectangle(x0 + 2, y0 + 2, x1 - 2, y1 - 2, fill=face, outline="", tags=tags)
        canvas.create_line(x0 + 2, y0 + 2, x1 - 2, y0 + 2, fill="#b2b2b2" if hover else "#9a9a9a", width=1, tags=tags)
        canvas.create_line(x0 + 2, y1 - 3, x1 - 2, y1 - 3, fill="#4c4c4c", width=1, tags=tags)

        lines_runs = self._layout_styled(text, max(20, (x1 - x0) - 24), 2, font_size, "#ffffff")
        lh = self._line_height(font_size)
        total_h = max(1, len(lines_runs)) * lh
        top = (y0 + y1 - total_h) / 2
        self._draw_styled_lines(canvas, (x0 + x1) / 2, top, lines_runs, font_size, align="center", tags=tags)

        if missing_badge and self.mark_missing_var.get():
            bx1, by0, bx0, by1 = x1 - 3, y0 + 3, x1 - 25, y0 + 18
            canvas.create_rectangle(bx0, by0, bx1, by1, fill="#e6b15c", outline="#3a2a08", tags=tags)
            canvas.create_text((bx0 + bx1) / 2, (by0 + by1) / 2, text="缺", fill="#201800", font=self._mc_font(7, "bold"), tags=tags)

    def _fallback_text(self, key: str) -> str:
        w = self.working_for(self.edit_lang)
        if key in w and isinstance(w[key], str):
            return w[key]
        rv = self.reference_dict().get(key)
        if isinstance(rv, str):
            return rv
        return key

    def _format_sample_value(self, raw: str) -> str:
        s = raw
        if "%" in s:
            s = re.sub(r"%\d\$[sd]|%[sd]", "800" if "nits" in s.lower() else "1", s)
        return s

    def _option_button_text(self, opt: OptionSpec, value_keys: list[str]) -> str:
        label = self._fallback_text(opt.name_key)
        ref = self.reference_dict()
        w = self.working_for(self.edit_lang)
        value_txt = ""
        if opt.kind_label == "开关":
            zh = self.edit_lang.startswith("zh")
            value_txt = ("开" if zh else "ON")
            if opt.restart:
                notice = self._fallback_text("caustica.options.rt.restartNeeded")
                if notice and notice != "caustica.options.rt.restartNeeded":
                    value_txt = value_txt + " " + notice
        elif value_keys:
            vk = value_keys[0]
            vv = w.get(vk, ref.get(vk, ""))
            value_txt = self._format_sample_value(str(vv)) if isinstance(vv, str) else ""
            if opt.kind_label == "预设/回显" and opt.name_key == "caustica.options.rt.volumeQuality":
                # Show a tier rather than Off to illustrate preset readout.
                custom = w.get(opt.name_key + ".1", ref.get(opt.name_key + ".1"))
                if isinstance(custom, str) and custom:
                    value_txt = custom
        elif opt.kind_label == "百分比":
            value_txt = "50%"
        elif opt.kind_label == "数值滑条":
            value_txt = "0.50"
        elif opt.kind_label == "整数滑条":
            value_txt = "8"
        if value_txt:
            return f"{label}: {value_txt}"
        return label

    def _option_value_keys_map(self, node: NavNode) -> dict[str, list[str]]:
        m: dict[str, list[str]] = {}
        for b in node.blocks:
            if b[0] == "option":
                _, opt, vkeys = b
                m[opt.name_key] = vkeys
        return m

    def _clear_preview_tooltip(self) -> None:
        self.preview_canvas.delete("__mctooltip")

    def _tooltip_to_lines(
        self,
        body_text: str,
        default_color: str = "#ffffff",
        max_w: float = 420,
        font_size: int = 9,
        max_lines: int = 20,
    ) -> list[list[McRun]]:
        """Lay out tooltip text into styled lines, preserving real newlines and § colors across them."""
        return self._layout_styled(body_text or "", max_w, max_lines, font_size, default_color)

    def _draw_tooltip_box(
        self,
        canvas: tk.Canvas,
        body_text: str,
        key_footer: str | None,
        box_w: float,
        origin_x: float,
        origin_y: float,
        tags: tuple = (),
    ) -> float:
        pad = 8
        font_size = 9
        lh = self._line_height(font_size)
        body_lines = self._tooltip_to_lines(body_text or "（空文本）", "#ffffff", box_w - pad * 2, font_size, max_lines=18)
        footer_lines: list[list[McRun]] = []
        if key_footer:
            footer_lines = self._layout_styled(key_footer, box_w - pad * 2, 3, 8, "#a898ff")
        sep_h = 6 if footer_lines else 0
        box_h = len(body_lines) * lh + len(footer_lines) * (self._line_height(8)) + sep_h + pad * 2
        x0, y0 = origin_x, origin_y
        x1, y1 = x0 + box_w, y0 + box_h

        # Vanilla MC tooltip box: near-black purple interior, purple border, drop shadow.
        canvas.create_rectangle(x0 + 3, y0 + 3, x1 + 3, y1 + 3, fill="#000000", outline="", stipple="gray50", tags=tags)
        canvas.create_rectangle(x0, y0, x1, y1, fill="#100010", outline="#2a1245", width=2, tags=tags)
        canvas.create_rectangle(x0 + 2, y0 + 2, x1 - 2, y1 - 2, outline="#5000b8", width=1, tags=tags)

        self._draw_styled_lines(canvas, x0 + pad, y0 + pad, body_lines, font_size, align="left", draw_shadow=True, tags=tags)
        if footer_lines:
            fy = y0 + pad + len(body_lines) * lh
            canvas.create_line(x0 + pad - 2, fy + 2, x1 - pad + 2, fy + 2, fill="#4b2a85", width=1, tags=tags)
            self._draw_styled_lines(canvas, x0 + pad, fy + sep_h, footer_lines, 8, align="left", default_color="#a898ff", draw_shadow=False, tags=tags)
        return box_h

    def _show_preview_tooltip(self, lines: list[tuple[str, str]], anchor_cx: float, anchor_cy: float) -> None:
        self._clear_preview_tooltip()
        c = self.preview_canvas
        body_parts = [t for t, kind in lines if kind != "key"]
        key_parts = [t for t, kind in lines if kind == "key"]
        body_text = "\n".join(body_parts) if body_parts else ""
        key_footer = "\n".join(key_parts) if key_parts else None
        box_w = min(460, max(320, self.preview_canvas.winfo_width() - 40))
        # Pre-measure height by laying out in an offscreen box to place within viewport.
        body_lines = self._tooltip_to_lines(body_text or "（空文本）", "#ffffff", box_w - 16, 9, max_lines=18)
        footer_lines = self._layout_styled(key_footer, box_w - 16, 3, 8, "#a898ff") if key_footer else []
        est_h = len(body_lines) * self._line_height(9) + len(footer_lines) * self._line_height(8) + (6 if footer_lines else 0) + 16

        view_top = c.canvasy(0)
        view_left = c.canvasx(0)
        vw = max(400, c.winfo_width())
        vh = max(300, c.winfo_height())
        x0 = anchor_cx + 14
        y0 = anchor_cy - est_h - 10
        if x0 + box_w > view_left + vw - 8:
            x0 = max(view_left + 8, anchor_cx - box_w - 14)
        if y0 < view_top + 8:
            y0 = min(max(view_top + 8, view_top + vh - est_h - 8), anchor_cy + 18)
        self._draw_tooltip_box(c, body_text, key_footer, box_w, x0, y0, tags=("__mctooltip",))
        c.tag_raise("__mctooltip")

    def render_preview(self, preserve_scroll: bool = True) -> None:
        c = self.preview_canvas
        old_view = c.yview() if preserve_scroll else (0.0, 1.0)
        c.delete("all")
        self._preview_hits.clear()
        self._view_items.clear()

        cw = max(520, c.winfo_width())
        # Dark backdrop with a subtle central options column tint, like a vanilla screen.
        c.create_rectangle(-1000, -1000, cw + 2000, 100000, fill="#1d1d1f", outline="")
        grid_w = min(760, max(420, cw - 56))
        left_x = (cw - grid_w) / 2
        small_w = (grid_w - 14) / 2
        big_w = min(420, grid_w)
        big_x = (cw - big_w) / 2

        # Resolve filter vs normal node mode.
        w = self.working_for(self.edit_lang)
        ref = self.reference_dict()
        blocks: list[tuple] = []
        node = self.nodes.get(self.current_node_id)

        is_filter = self._filter_active()
        page_title_key_link: str | None = None
        sub_note = "点击按钮在右侧编辑 · 悬停查看 tooltip"
        if is_filter:
            query = self.search_var.get().strip().lower()
            only_missing = self.only_missing_var.get()
            candidates = list(dict.fromkeys([k for k in w] + [k for k in ref if isinstance(k, str)] + self.extra_keys))
            order_index = {k: i for i, k in enumerate(self.known_keys)}
            candidates.sort(key=lambda k: (0 if k in order_index else 1, order_index.get(k, 0), natural_key(k)))
            opt_by_name = {
                b[1].name_key: (b[1], b[2])
                for n in self.nodes.values()
                for b in n.blocks
                if b[0] == "option"
            }
            opt_by_tip = {opt.tooltip_key: (opt, vks) for opt, vks in opt_by_name.values()}
            all_matched: list[str] = []
            matched_by_node: dict[str, list[str]] = {}
            for k in candidates:
                if only_missing and k in w:
                    continue
                if only_missing and k not in ref and k not in w:
                    continue
                if query:
                    wv = w.get(k)
                    rv = ref.get(k)
                    if not (query in k.lower() or (isinstance(wv, str) and query in strip_mc_formatting(wv).lower()) or (isinstance(rv, str) and query in strip_mc_formatting(rv).lower())):
                        continue
                all_matched.append(k)
                owner = self.key_to_node.get(k, "misc:other")
                matched_by_node.setdefault(owner, []).append(k)
            self._current_view_keys = all_matched
            title_txt = f"筛选预览：{len(all_matched)} 个匹配项"
            self.preview_breadcrumb_var.set("筛选视图 › 跨页面游戏按钮预览")
            sub_note = "单击任意按钮在右侧编辑 · 左侧导航或“清空”可退出筛选"
            for owner_nid, keys in list(matched_by_node.items())[:30]:
                onode = self.nodes.get(owner_nid)
                otitle = self._node_display_title(onode) if onode else owner_nid
                blocks.append(("group", None, otitle))
                seen_local: set[str] = set()
                for k in keys[:50]:
                    if k in opt_by_name:
                        opt, vks = opt_by_name[k]
                        if opt.name_key not in seen_local:
                            seen_local.add(opt.name_key)
                            blocks.append(("option", opt, vks))
                    elif k in opt_by_tip:
                        opt, vks = opt_by_tip[k]
                        if opt.name_key not in seen_local:
                            seen_local.add(opt.name_key)
                            blocks.append(("option", opt, vks))
                    elif ("key", k) not in seen_local:
                        seen_local.add(("key", k))
                        blocks.append(("key", k))
        else:
            if node is None:
                return
            title_txt = self._node_display_title(node)
            sec_name = ""
            if node.section_enum and self.catalog:
                for s in self.catalog.sections:
                    if s.enum_name == node.section_enum:
                        sec_name = self._fallback_text(s.title_key)
            crumb = f"主界面 › {title_txt}" if node.node_id != "hub" else f"{title_txt}（设置主界面）"
            if sec_name and node.node_id != "hub":
                crumb = f"{sec_name} › {title_txt}"
            self.preview_breadcrumb_var.set(crumb)
            if node.page is not None:
                page_title_key_link = node.title_key
                sub_note = "小行双列按钮（addSmall）· 单击右侧编辑 · 悬停看提示"
                blocks.extend(node.blocks)
            elif node.node_id == "hub":
                # Mirror CausticaRtSettingsScreen: section band headers + one big page button each.
                extra_hub_keys: list[str] = []
                for b in node.blocks:
                    if b[0] == "key":
                        extra_hub_keys.append(b[1])
                    elif b[0] == "group" and b[1] is None:
                        continue
                    else:
                        blocks.append(b)
                if extra_hub_keys:
                    blocks.append(("group", None, "其他入口与后缀文本（视频设置 RT 分区标题、入口按钮、重启后缀）"))
                    for k in extra_hub_keys:
                        blocks.append(("key", k))
            else:
                blocks.extend(node.blocks)
                sub_note = "下方文本与按钮样式一致，单击即可在右侧修改对应语言键"

        # Screen title with per-run colored shadow and drop shadow.
        y = 20
        cx_mid = cw / 2
        t_lines = layout_mc_lines(title_txt, cw - 60, 2, lambda s, st:         self._font_for_style(McStyle(color=st.color, bold=True, italic=st.italic), 13).measure(s), "#ffffff")
        # Render with bold base style while preserving explicit § colors.
        bold_t_lines = [
            [McRun(r.text, McStyle(r.style.color, True, r.style.italic, r.style.underline, r.style.strikethrough, r.style.obfuscated)) for r in ln]
            for ln in t_lines
        ]
        self._draw_styled_lines(c, cx_mid, y, bold_t_lines, 13, align="center")
        y += 22 + max(1, len(t_lines)) * self._line_height(13) + 6

        note_font = self._mc_font(8)
        if page_title_key_link is not None:
            link_txt = f"本页标题键: {page_title_key_link}（点击编辑）"
            lw = note_font.measure(link_txt)
            lk_sel = self.selected_id == page_title_key_link
            if lk_sel:
                c.create_rectangle(cx_mid - lw / 2 - 6, y - 3, cx_mid + lw / 2 + 6, y + 17, fill="#2d4a73", outline=PALETTE["accent"])
            c.create_text(cx_mid, y, text=link_txt, fill=PALETTE["key_fg"], font=note_font, anchor="n")
            self._preview_hits.append({
                "rect": (cx_mid - lw / 2 - 6, y - 3, cx_mid + lw / 2 + 6, y + 17),
                "idx": -1,
                "sel": ("key", page_title_key_link, "当前分页标题键", None),
                "tip": [(page_title_key_link, "key")],
                "double_node": None,
            })
            y += 28
        else:
            c.create_text(cx_mid, y, text=sub_note, fill="#a8a8a8", font=note_font, anchor="n")
            y += 24

        def add_hit(x0: float, y0: float, x1: float, y1: float, sel: tuple, hover_tip: list | None, double_node: str | None = None) -> int:
            cur_idx = len(self._view_items)
            self._view_items.append(sel)
            self._preview_hits.append({
                "rect": (x0, y0, x1, y1),
                "idx": cur_idx,
                "sel": sel,
                "tip": hover_tip,
                "double_node": double_node,
            })
            return cur_idx

        def render_small_pair(pair_items: list) -> None:
            nonlocal y
            texts = [(b[1], b[2], self._option_button_text(b[1], b[2])) for b in pair_items]
            h = max(self._button_height(txt, small_w) for _, _, txt in texts)
            start_idx = len(self._view_items)
            for col_i, (opt, vks, txt) in enumerate(texts):
                x0 = left_x + col_i * (small_w + 14)
                x1 = x0 + small_w
                hov = self._hover_idx == start_idx + col_i
                sel_on = self.selected_id == opt.name_key
                self._draw_mc_button(c, x0, y, x1, y + h, txt, hover=hov, selected=sel_on, missing_badge=(opt.name_key not in w))
                tip_val = w.get(opt.tooltip_key, ref.get(opt.tooltip_key, None))
                tip_head = str(tip_val) if isinstance(tip_val, str) and tip_val else "（无 tooltip）"
                hover_tip = [(tip_head, "body"), (f"{opt.name_key}  ·  {opt.path}", "key")]
                add_hit(x0, y, x1, y + h, ("option", opt), hover_tip)
            y += h + 6

        def draw_group_label(gkey: str | None, hint: str) -> None:
            nonlocal y
            y += 10 if y > 80 else 0
            f = self._mc_font(10, "bold")
            if gkey:
                txt = self._fallback_text(gkey)
                missing_g = gkey not in w
                tw = f.measure(strip_mc_formatting(txt))
                gx0 = cx_mid - tw / 2 - 6
                gy0 = y
                is_sel = self.selected_id == gkey
                if is_sel:
                    c.create_rectangle(gx0 - 6, gy0 - 3, gx0 + tw + 6, gy0 + 24, fill="#2d4a73", outline=PALETTE["accent"])
                g_lines = self._layout_styled(txt, grid_w, 2, 10, "#e6b15c" if missing_g else "#f0f0f0")
                gh_used = self._draw_styled_lines(c, cx_mid, gy0 + 2, g_lines, 10, align="center")
                add_hit(gx0 - 6, gy0 - 3, gx0 + tw + 6, max(gy0 + 24, gy0 + 2 + gh_used), ("key", gkey, f"标题键：{gkey}", None), [(txt, "body"), (f"{gkey}（点击在右侧编辑此标题）", "key")])
                y += max(28, gh_used + 10)
            else:
                txt = shorten(hint, 70)
                c.create_text(left_x, y, text=txt, fill="#9ec1ff", font=self._mc_font(9, "bold"), anchor="nw")
                y += 24

        cur_small: list = []
        for b in blocks:
            kind = b[0]
            if kind == "group":
                if cur_small:
                    for j in range(0, len(cur_small), 2):
                        render_small_pair(cur_small[j : j + 2])
                    cur_small = []
                draw_group_label(b[1], b[2])
            elif kind == "option":
                cur_small.append(b)
                if len(cur_small) == 2:
                    render_small_pair(cur_small)
                    cur_small = []
            elif kind == "page_button":
                if cur_small:
                    for j in range(0, len(cur_small), 2):
                        render_small_pair(cur_small[j : j + 2])
                    cur_small = []
                p = b[1]
                txt = self._fallback_text(p.title_key)
                ph = self._button_height(txt, big_w, 11)
                is_hov = self._hover_idx == len(self._view_items)
                is_sel = self.selected_id == p.title_key
                self._draw_mc_button(c, big_x, y, big_x + big_w, y + ph, txt, hover=is_hov, selected=is_sel, font_size=11, missing_badge=(p.title_key not in w))
                add_hit(
                    big_x, y, big_x + big_w, y + ph,
                    ("key", p.title_key, "主界面分页大按钮", "page:" + p.enum_name),
                    [(txt, "body"), (f"{p.title_key}（单击编辑按钮文字，双击进入分页）", "key")],
                    double_node="page:" + p.enum_name,
                )
                y += ph + 6
            elif kind == "key":
                if cur_small:
                    for j in range(0, len(cur_small), 2):
                        render_small_pair(cur_small[j : j + 2])
                    cur_small = []
                k = b[1]
                txt = self._fallback_text(k)
                key_w = min(620, grid_w)
                kh = self._button_height(txt, key_w)
                key_x = (cw - key_w) / 2
                is_hov = self._hover_idx == len(self._view_items)
                is_sel = self.selected_id == k
                self._draw_mc_button(c, key_x, y, key_x + key_w, y + kh, txt, hover=is_hov, selected=is_sel, missing_badge=(k not in w))
                add_hit(key_x, y, key_x + key_w, y + kh, ("key", k, f"语言键：{k}", None), [(str(txt) or k, "body"), (k, "key")])
                y += kh + 8

        if cur_small:
            for j in range(0, len(cur_small), 2):
                render_small_pair(cur_small[j : j + 2])

        # Vanilla footer Done button (non-editable vanilla key) on real game screens only.
        if not is_filter and node is not None and (node.node_id == "hub" or node.page is not None):
            y += 18
            done_w = min(240, grid_w)
            done_x = (cw - done_w) / 2
            c.create_rectangle(done_x, y, done_x + done_w, y + 34, fill="#3c3c3c", outline="#181818", width=2)
            c.create_text(cw / 2 + 1, y + 9, text="完成", fill="#777777", font=self._mc_font(10), anchor="n")
            c.create_text(cw / 2, y + 8, text="完成", fill="#bdbdbd", font=self._mc_font(10), anchor="n")
            c.create_text(cw / 2, y + 40, text="（原版“完成”按钮 gui.done 由 Minecraft 自带，不在 mod 语言文件中）", fill="#7f7f7f", font=self._mc_font(8), anchor="n")
            y += 72

        c.configure(scrollregion=(0, 0, cw, y))
        if preserve_scroll:
            c.yview_moveto(min(max(0.0, old_view[0]), 1.0))
        else:
            c.yview_moveto(0.0)
        self._update_preview_status()

    def _update_preview_status(self) -> None:
        miss_on_screen = sum(
            1 for sel in self._view_items
            if (self._view_item_key(sel) in (self.reference_dict() or {})) and (self._view_item_key(sel) not in self.working_for(self.edit_lang))
        )
        self.preview_status_var.set(
            f"预览内可点选项目 {len(self._view_items)} 个 · 其中相对 {self.ref_lang} 缺失 {miss_on_screen} 个（琥珀角标“缺”） · 左侧预览模拟游戏回退显示参考文"
        )

    @staticmethod
    def _view_item_key(sel: tuple) -> str:
        return sel[1].name_key if sel[0] == "option" else sel[1]

    def _find_hit(self, cx: float, cy: float) -> dict | None:
        for h in self._preview_hits:
            x0, y0, x1, y1 = h["rect"]
            if x0 <= cx <= x1 and y0 <= cy <= y1:
                return h
        return None

    def _on_preview_enter(self, _event: tk.Event) -> None:
        self.preview_canvas.bind_all("<MouseWheel>", self._on_preview_wheel)

    def _on_preview_leave(self, _event: tk.Event) -> None:
        self.preview_canvas.unbind_all("<MouseWheel>")
        if self._hover_idx is not None:
            self._hover_idx = None
            self.render_preview(True)
        else:
            self._clear_preview_tooltip()

    def _on_preview_wheel(self, event: tk.Event) -> None:
        delta = int(-event.delta / 120) if event.delta else 0
        if delta:
            self.preview_canvas.yview_scroll(delta * 2, "units")

    def _on_preview_motion(self, event: tk.Event) -> None:
        c = self.preview_canvas
        h = self._find_hit(c.canvasx(event.x), c.canvasy(event.y))
        new_idx = h["idx"] if h is not None else None
        changed = new_idx != self._hover_idx
        if changed:
            self._hover_idx = new_idx
            self.render_preview(True)
        if h is not None:
            c.configure(cursor="hand2")
            if h.get("tip"):
                self._show_preview_tooltip(h["tip"], c.canvasx(event.x), c.canvasy(event.y))
            self.set_status(
                "双击可进入分页" if h.get("double_node") else "单击在右侧编辑此按钮"
            )
        else:
            c.configure(cursor="")
            self._clear_preview_tooltip()

    def _on_preview_click(self, event: tk.Event) -> None:
        c = self.preview_canvas
        h = self._find_hit(c.canvasx(event.x), c.canvasy(event.y))
        if h is not None:
            self.select_item(h["sel"], rebuild_sidebar=True)

    def _on_preview_double(self, event: tk.Event) -> None:
        c = self.preview_canvas
        h = self._find_hit(c.canvasx(event.x), c.canvasy(event.y))
        if h is not None and h.get("double_node"):
            self.goto_node(h["double_node"])

    # ---- selection and right sidebar ---------------------------------------------------------

    def _context_for_key(self, key: str) -> str:
        nid = self.key_to_node.get(key, "")
        node = self.nodes.get(nid)
        return f"所属：{self._node_display_title(node) if node else '语言文件'}" if node else "语言键"

    def select_item(self, sel: tuple | None, rebuild_sidebar: bool = True) -> None:
        self.selected_item = sel
        self.selected_id = self._view_item_key(sel) if sel is not None else None
        self.render_preview(True)
        if rebuild_sidebar:
            self._build_sidebar_for_selection()
            self.side_scroll.canvas.yview_moveto(0)

    def _ensure_selection(self) -> None:
        if not self._view_items:
            self.selected_item = None
            self.selected_id = None
            self._clear_sidebar()
            self.side_context_var.set("当前视图没有可编辑项")
            self._draw_mini_preview()
            return
        if self.selected_id is not None:
            for sel in self._view_items:
                if self._view_item_key(sel) == self.selected_id:
                    self.selected_item = sel
                    self._build_sidebar_for_selection()
                    return
        self.select_item(self._view_items[0], rebuild_sidebar=True)

    def _step_selection(self, delta: int) -> None:
        if not self._view_items:
            return
        ids = [self._view_item_key(s) for s in self._view_items]
        if self.selected_id in ids:
            nxt = (ids.index(self.selected_id) + delta) % len(ids)
        else:
            nxt = 0
        self.select_item(self._view_items[nxt], rebuild_sidebar=True)

    def _draw_mini_preview(self) -> None:
        mc = self.mini_canvas
        if not hasattr(self, "mini_canvas"):
            return
        mc.delete("all")
        if self.selected_item is None:
            return
        w = self.mini_canvas.winfo_width()
        mw = max(280, w if w > 20 else 380)
        if self.selected_item[0] == "option":
            opt = self.selected_item[1]
            # Look up current value keys from catalog page node.
            vks: list[str] = []
            pnode = self.nodes.get("page:" + opt.page_enum)
            if pnode:
                vks = self._option_value_keys_map(pnode).get(opt.name_key, [])
            txt = self._option_button_text(opt, vks)
            miss = opt.name_key not in self.working_for(self.edit_lang)
        else:
            k = self.selected_item[1]
            txt = self._fallback_text(k)
            miss = k not in self.working_for(self.edit_lang)
        self._draw_mc_button(mc, 4, 8, mw - 6, 46, txt, selected=False, font_size=10, missing_badge=miss)

    def _side_field_header(self, parent: tk.Frame, label: str, key: str) -> None:
        f = tk.Frame(parent, bg=PALETTE["panel"])
        f.pack(fill="x", pady=(10, 2))
        tk.Label(f, text=label, bg=PALETTE["panel"], fg=PALETTE["fg"], font=("Microsoft YaHei UI", 10, "bold"), anchor="w").pack(side="left")
        ttk.Button(f, text="复制键", style="Small.TButton", command=lambda: self.copy_text(key)).pack(side="right")

    def _side_ref_label(self, parent: tk.Frame, key: str) -> None:
        rv = self.reference_dict().get(key)
        if isinstance(rv, str):
            plain = strip_mc_formatting(rv)
            tag = "（已含 § 颜色/格式码）" if "§" in rv else ""
            txt = f"参考 ({self.ref_lang}){tag}: {plain}"
        else:
            txt = f"参考 ({self.ref_lang}) 中也没有此键"
        lbl = tk.Label(parent, text=txt, bg=PALETTE["panel"], fg=PALETTE["muted"], font=("Microsoft YaHei UI", 9), wraplength=360, justify="left", anchor="w")
        lbl.pack(fill="x")
        self._auto_wrap(lbl)

    def _make_side_entry(self, parent: tk.Frame, key: str, on_change: Callable[[], None] | None = None) -> tk.Entry:
        holder: dict[str, tk.Entry] = {}

        def changed() -> None:
            self._draw_mini_preview()
            self._schedule_preview_redraw()
            if on_change is not None:
                on_change()

        var, set_silent, refresh_style = self._make_key_var(
            self.edit_lang, key, on_update=changed, get_entry=lambda: holder.get("e")
        )
        e = make_entry(parent, var)
        holder["e"] = e
        self.field_setters[key] = lambda v, ss=set_silent: ss(str(v))
        e.bind("<FocusIn>", lambda _ev, w=e: self._set_active_text_widget(w))
        e.bind("<KeyRelease>", lambda _ev: self._update_fmt_status())
        self._bind_undo_shortcuts(e)
        refresh_style()
        return e

    def _build_sidebar_for_selection(self) -> None:
        self._clear_sidebar()
        self.tip_pv_canvas = None
        sel = self.selected_item
        if sel is None:
            self.side_context_var.set("点击中间预览里的任意按钮即可编辑")
            self.tip_pv_canvas = None
            self._draw_mini_preview()
            return
        w = self.working_for(self.edit_lang)
        ref = self.reference_dict()
        lang = self.edit_lang

        if sel[0] == "option":
            opt: OptionSpec = sel[1]
            vks: list[str] = []
            pnode = self.nodes.get("page:" + opt.page_enum)
            if pnode:
                vks = self._option_value_keys_map(pnode).get(opt.name_key, [])
            pg_title = opt.page_enum
            if self.catalog:
                for p in self.catalog.pages:
                    if p.enum_name == opt.page_enum:
                        pg_title = self._fallback_text(p.title_key)
            self.side_context_var.set(f"{pg_title} › 分组 {opt.group} · {opt.kind_label}")

            self._side_field_header(self.side_fields, "按钮文字", opt.name_key)
            self._side_ref_label(self.side_fields, opt.name_key)
            ne = self._make_side_entry(self.side_fields, opt.name_key)
            ne.pack(fill="x", ipady=4, pady=(3, 3))

            nb_row = tk.Frame(self.side_fields, bg=PALETTE["panel"])
            nb_row.pack(fill="x", pady=(0, 4))
            ttk.Button(nb_row, text="填参考", style="Small.TButton", command=lambda: self._set_entry_value(ne, str(ref.get(opt.name_key, "")))).pack(side="left", padx=(0, 4))
            ttk.Button(nb_row, text="清空", style="Small.TButton", command=lambda: self._set_entry_value(ne, "")).pack(side="left", padx=(0, 4))
            ttk.Button(nb_row, text="补齐本按钮缺失", style="Small.TButton", command=lambda: self._fill_option_missing(opt, vks)).pack(side="left", padx=(0, 4))

            # Tooltip block with wrapped multi-line Text.
            tip_head = tk.Frame(self.side_fields, bg=PALETTE["panel"])
            tip_head.pack(fill="x", pady=(10, 2))
            tk.Label(tip_head, text="悬浮提示 (tooltip)", bg=PALETTE["panel"], fg=PALETTE["warn"], font=("Microsoft YaHei UI", 10, "bold")).pack(side="left")
            tip_state = tk.Label(tip_head, text="", bg=PALETTE["panel"], font=("Microsoft YaHei UI", 8))
            tip_state.pack(side="right")
            self._side_ref_label(self.side_fields, opt.tooltip_key)

            tip_text = tk.Text(
                self.side_fields, height=4, wrap="word", undo=True,
                bg=PALETTE["entry_bg"], fg=PALETTE["fg"], insertbackground=PALETTE["fg"],
                selectbackground=PALETTE["accent"], relief="flat", highlightthickness=1,
                highlightbackground=PALETTE["border"], highlightcolor=PALETTE["accent"],
                font=("Microsoft YaHei UI", 10), padx=6, pady=4,
            )
            init_tip = w.get(opt.tooltip_key, "")
            tip_text.insert("1.0", init_tip if isinstance(init_tip, str) else "")
            tip_text.pack(fill="x", ipady=2)
            mod_guard = {"flag": False}

            def apply_tip_style() -> None:
                try:
                    if opt.tooltip_key not in w:
                        tip_state.configure(text="缺失·留空不添加", fg=PALETTE["warn"] if opt.tooltip_key in ref else PALETTE["muted"])
                    elif w.get(opt.tooltip_key) != self.lang_data.get(lang, {}).get(opt.tooltip_key):
                        tip_state.configure(text="已修改（未保存）", fg=PALETTE["green"])
                    else:
                        tip_state.configure(text="")
                    self._apply_entry_bg(tip_text, opt.tooltip_key, lang)
                except tk.TclError:
                    pass

            alive = {"ok": True}

            def commit_tip() -> None:
                if not alive["ok"] or self._history_mute:
                    return
                try:
                    if not tip_text.winfo_exists():
                        return
                    v = tip_text.get("1.0", "end-1c")
                except tk.TclError:
                    return
                orig = self.lang_data.get(lang, {})
                ck = None if self._programmatic_edit else f"tip:{opt.tooltip_key}"
                with self._undo_scope(lang, coalesce_key=ck):
                    if v == "" and opt.tooltip_key not in orig:
                        w.pop(opt.tooltip_key, None)
                    else:
                        w[opt.tooltip_key] = v
                apply_tip_style()
                self.update_dirty_label()
                self._update_edit_lang_info()
                self._schedule_preview_redraw()
                self._draw_sidebar_tip_preview(tip_text, tip_pv_canvas)

            def on_tip_mod(_e: tk.Event | None = None) -> None:
                if mod_guard["flag"]:
                    return
                if not tip_text.edit_modified():
                    return
                mod_guard["flag"] = True
                try:
                    tip_text.edit_modified(False)
                    commit_tip()
                finally:
                    mod_guard["flag"] = False

            def set_tip_silent(v: str) -> None:
                if not alive["ok"]:
                    return
                mod_guard["flag"] = True
                try:
                    tip_text.delete("1.0", "end")
                    tip_text.insert("1.0", v)
                    tip_text.edit_modified(False)
                finally:
                    mod_guard["flag"] = False
                apply_tip_style()
                self.update_dirty_label()
                self._update_edit_lang_info()
                self._schedule_preview_redraw()
                self._draw_sidebar_tip_preview(tip_text, tip_pv_canvas)

            self.field_setters[opt.tooltip_key] = set_tip_silent
            self._text_committers[str(tip_text)] = commit_tip

            def on_tip_focus_out(_e: tk.Event | None = None) -> None:
                commit_tip()
                self._history_for(lang).break_coalesce()

            tip_text.bind("<<Modified>>", on_tip_mod)
            tip_text.bind("<FocusOut>", on_tip_focus_out)
            tip_text.bind("<Destroy>", lambda _e: alive.__setitem__("ok", False), add="+")
            self._bind_undo_shortcuts(tip_text)
            tip_text.bind("<FocusIn>", lambda _ev, w=tip_text: self._set_active_text_widget(w))
            tip_text.bind("<KeyRelease>", lambda _ev: self._update_fmt_status())
            apply_tip_style()
            ttk.Button(
                self.side_fields, text="填入参考 tooltip", style="Small.TButton",
                command=lambda: self._fill_tip_from_ref(tip_text, set_tip_silent, opt.tooltip_key),
            ).pack(anchor="w", pady=(3, 2))

            # Live formatted tooltip preview (renders § colors and real newlines).
            ttp_label = tk.Label(self.side_fields, text="游戏内 tooltip 效果预览（§ 颜色与换行实时渲染）：", bg=PALETTE["panel"], fg=PALETTE["accent_hover"], font=("Microsoft YaHei UI", 8, "bold"), anchor="w")
            ttp_label.pack(fill="x", pady=(8, 2))
            tip_pv_canvas = tk.Canvas(self.side_fields, bg=PALETTE["panel"], highlightthickness=0, bd=0, height=80)
            tip_pv_canvas.pack(fill="x")
            self.tip_pv_canvas = tip_pv_canvas
            last_w = {"w": 0}

            def on_tip_pv_cfg(ev: tk.Event) -> None:
                if abs(ev.width - last_w["w"]) >= 4 and ev.width > 40:
                    last_w["w"] = ev.width
                    self._draw_sidebar_tip_preview(tip_text, tip_pv_canvas)

            tip_pv_canvas.bind("<Configure>", on_tip_pv_cfg)
            self._draw_sidebar_tip_preview(tip_text, tip_pv_canvas)

            # Value labels block.
            if vks:
                vh = tk.Frame(self.side_fields, bg=PALETTE["panel"])
                vh.pack(fill="x", pady=(10, 2))
                tk.Label(vh, text=f"取值文字（按钮 “:” 后面的文字，共 {len(vks)} 项）", bg=PALETTE["panel"], fg=PALETTE["fg"], font=("Microsoft YaHei UI", 10, "bold")).pack(side="left")
                ttk.Button(vh, text="填齐缺失", style="Small.TButton", command=self._fill_values_ref).pack(side="right")

                grid = tk.Frame(self.side_fields, bg=PALETTE["panel"])
                grid.pack(fill="x")
                for i, vk in enumerate(vks):
                    r, c = divmod(i, 2)
                    cell = tk.Frame(grid, bg=PALETTE["card_alt"], highlightbackground=PALETTE["border"], highlightthickness=1)
                    cell.grid(row=r, column=c, sticky="nsew", padx=3, pady=3)
                    grid.columnconfigure(c, weight=1, uniform="vc")
                    suffix = vk.rsplit(".", 1)[-1]
                    tk.Label(cell, text=f"后缀 {suffix}", bg=PALETTE["card_alt"], fg=PALETTE["key_fg"], font=("Consolas", 8, "bold"), anchor="w").pack(fill="x", padx=4, pady=(3, 0))
                    rv = ref.get(vk)
                    rl = tk.Label(cell, text=shorten(strip_mc_formatting(rv), 26) if isinstance(rv, str) else "无参考", bg=PALETTE["card_alt"], fg=PALETTE["muted"], font=("Microsoft YaHei UI", 8), anchor="w")
                    rl.pack(fill="x", padx=4)
                    ve = self._make_side_entry(cell, vk)
                    ve.pack(fill="x", padx=4, pady=(2, 4), ipady=2)
            else:
                note = tk.Label(self.side_fields, text="该选项使用数字与单位显示数值，没有单独的取值文本键。", bg=PALETTE["panel"], fg=PALETTE["muted"], font=("Microsoft YaHei UI", 9), wraplength=360, justify="left")
                note.pack(fill="x", pady=(10, 4))

            if opt.restart:
                rk = "caustica.options.rt.restartNeeded"
                rb = ttk.Button(self.side_fields, text=f"编辑重启提示后缀 ({shorten(self._fallback_text(rk), 18)})", style="Small.TButton", command=lambda: self.select_item(("key", rk, "重启提示后缀键", None), True))
                rb.pack(anchor="w", pady=(8, 4))

        else:
            _, key, context, page_link = sel
            self.side_context_var.set(context)
            self._side_field_header(self.side_fields, "按钮 / 文本内容", key)
            self._side_ref_label(self.side_fields, key)
            ke = self._make_side_entry(self.side_fields, key)
            ke.pack(fill="x", ipady=4, pady=(3, 4))

            kb = tk.Frame(self.side_fields, bg=PALETTE["panel"])
            kb.pack(fill="x", pady=(0, 6))
            ttk.Button(kb, text="填参考", style="Small.TButton", command=lambda: self._set_entry_value(ke, str(ref.get(key, "")))).pack(side="left", padx=(0, 4))
            ttk.Button(kb, text="清空", style="Small.TButton", command=lambda: self._set_entry_value(ke, "")).pack(side="left", padx=4)

            orig = self.lang_data.get(lang, {})

            def refresh_rm_label() -> None:
                try:
                    if rm_btn.winfo_exists():
                        rm_btn.configure(text="移除此键（保存时删除）" if key in w else "恢复此键")
                except tk.TclError:
                    pass

            def toggle_remove() -> None:
                with self._undo_scope(lang):
                    if key in w:
                        w.pop(key, None)
                        self.field_setters[key]("")  # silent set keeps popped state
                    elif key in orig and isinstance(orig[key], str):
                        w[key] = orig[key]
                        self.field_setters[key](orig[key])
                self.render_preview(True)
                self._draw_mini_preview()
                self.update_dirty_label()
                refresh_rm_label()

            rm_btn = ttk.Button(kb, text="移除此键（保存时删除）" if key in w else "恢复此键", style="Small.TButton", command=toggle_remove)
            self._side_refreshers.append(refresh_rm_label)
            rm_btn.pack(side="left", padx=4)

            if page_link:
                pframe = tk.Frame(self.side_fields, bg=PALETTE["panel"])
                pframe.pack(fill="x", pady=(12, 4))
                ttk.Button(pframe, text="打开此分页的游戏预览 →", style="Accent.TButton", command=lambda nid=page_link: self.goto_node(nid)).pack(fill="x")
                tk.Label(pframe, text="提示：也可以直接双击中间预览里的这个分页按钮进入。", bg=PALETTE["panel"], fg=PALETTE["muted"], font=("Microsoft YaHei UI", 9), wraplength=360, justify="left").pack(fill="x", pady=(6, 0))

        self._draw_mini_preview()
        # Default formatting-palette target to the first Entry in this panel.
        def walk_first_entry(w: tk.Misc) -> tk.Entry | None:
            for sub in w.winfo_children():
                if isinstance(sub, tk.Entry):
                    return sub
                found = walk_first_entry(sub)
                if found is not None:
                    return found
            return None

        self._last_text_widget = walk_first_entry(self.side_fields)
        self._update_fmt_status()

    # ---- § color/style insertion toolbar and live tooltip preview -----------------------------

    def _build_format_palette(self, parent: tk.Frame) -> None:
        box = tk.Frame(parent, bg=PALETTE["card_alt"], highlightbackground=PALETTE["border"], highlightthickness=1)
        box.pack(fill="x", padx=8, pady=(2, 6))

        head = tk.Frame(box, bg=PALETTE["card_alt"])
        head.pack(fill="x", padx=6, pady=(4, 2))
        tk.Label(head, text="插入 § 颜色 / 样式码（选中文字后点色块自动包裹）", bg=PALETTE["card_alt"], fg=PALETTE["warn"], font=("Microsoft YaHei UI", 8, "bold"), anchor="w").pack(side="left")
        ttk.Button(head, text="去除格式码", style="Small.TButton", command=self._strip_format_in_focus).pack(side="right")

        # 16 color swatches + reset in one row.
        sw_row = tk.Frame(box, bg=PALETTE["card_alt"])
        sw_row.pack(fill="x", padx=5, pady=2)
        bright_codes = {"2", "3", "7", "a", "b", "e", "f"}
        for code in "0123456789abcdef":
            fg = "#111111" if code in bright_codes else "#ffffff"
            b = tk.Button(
                sw_row, text=code, bg=MC_COLORS[code], fg=fg,
                activebackground=MC_COLORS[code], activeforeground=fg,
                font=("Consolas", 9, "bold"), width=1, height=1, padx=2, pady=1,
                relief="flat", bd=0, cursor="hand2",
                command=lambda c=code: self._insert_mc_code("§" + c, "§r"),
            )
            b.pack(side="left", padx=1)
        tk.Button(
            sw_row, text="§r", bg="#4a4d55", fg="#ffffff", font=("Consolas", 9, "bold"),
            width=3, padx=1, pady=1, relief="flat", cursor="hand2",
            command=lambda: self._insert_mc_code("§r"),
        ).pack(side="left", padx=(4, 1))

        # Style codes row.
        st_row = tk.Frame(box, bg=PALETTE["card_alt"])
        st_row.pack(fill="x", padx=5, pady=(2, 2))
        for label, c in [("粗体", "l"), ("斜体", "o"), ("下划线", "n"), ("删除线", "m"), ("混淆", "k")]:
            tk.Button(
                st_row, text=label, bg=PALETTE["mc_btn"], fg=PALETTE["fg"],
                font=("Microsoft YaHei UI", 8), padx=3, pady=1, relief="flat", cursor="hand2",
                command=lambda cc=c: self._insert_mc_code("§" + cc, "§r"),
            ).pack(side="left", padx=2)
        tk.Button(
            st_row, text="自定义色…", bg=PALETTE["accent"], fg="#ffffff",
            font=("Microsoft YaHei UI", 8), padx=5, pady=1, relief="flat", cursor="hand2",
            command=self._pick_hex_color_code,
        ).pack(side="left", padx=(4, 2))
        tk.Button(
            st_row, text="换行", bg=PALETTE["mc_btn"], fg=PALETTE["fg"],
            font=("Microsoft YaHei UI", 8), padx=4, pady=1, relief="flat", cursor="hand2",
            command=self._insert_newline_code,
        ).pack(side="left", padx=2)

        self.fmt_warn_var = tk.StringVar(value="代码：§l粗 §o斜 §n下划线 §m删 §k混淆；§0-f 颜色、§r 重置")
        self._fmt_warn_label = tk.Label(box, textvariable=self.fmt_warn_var, bg=PALETTE["card_alt"], fg=PALETTE["muted"], font=("Microsoft YaHei UI", 8), anchor="w", justify="left", wraplength=370)
        self._fmt_warn_label.pack(fill="x", padx=6, pady=(0, 4))

    def _active_text_widget(self) -> tk.Misc | None:
        w = self._last_text_widget
        if w is not None:
            try:
                if w.winfo_exists():
                    return w
            except Exception:
                pass
        def walk_any(w: tk.Misc) -> tk.Misc | None:
            for sub in w.winfo_children():
                if isinstance(sub, (tk.Entry, tk.Text)):
                    return sub
                found = walk_any(sub)
                if found is not None:
                    return found
            return None

        return walk_any(self.side_fields)

    def _set_active_text_widget(self, w: tk.Misc) -> None:
        if w is not self._last_text_widget:
            self._history_for(self.edit_lang).break_coalesce()
        self._last_text_widget = w
        self._update_fmt_status()

    def _widget_content(self, w: tk.Misc) -> str:
        if isinstance(w, tk.Text):
            return w.get("1.0", "end-1c")
        return w.get()  # type: ignore[union-attr]

    def _insert_mc_code(self, code: str, wrap_end: str | None = None) -> None:
        w = self._active_text_widget()
        if w is None:
            return
        with self._undo_scope(self.edit_lang):
            self._programmatic_edit = True
            try:
                try:
                    w.focus_set()
                except Exception:
                    pass
                if isinstance(w, tk.Text):
                    ranges = w.tag_ranges("sel")
                    if len(ranges) >= 2:
                        a, b = w.index(ranges[0]), w.index(ranges[1])
                        selected = w.get(a, b)
                        w.delete(a, b)
                        insert_text = code + selected + (wrap_end or "")
                        w.insert(a, insert_text)
                        w.tag_remove("sel", "1.0", "end")
                        w.mark_set("insert", w.index(f"{a} + {len(insert_text)}c"))
                    else:
                        w.insert("insert", code)
                else:
                    try:
                        has_sel = bool(w.selection_present())
                    except tk.TclError:
                        has_sel = False
                    if has_sel:
                        a = int(w.index("sel.first"))
                        b = int(w.index("sel.last"))
                        selected = w.get()[a:b]
                        w.delete(a, b)
                        insert_text = code + selected + (wrap_end or "")
                        w.insert(a, insert_text)
                        w.selection_clear()
                        w.icursor(a + len(insert_text))
                    else:
                        pos = int(w.index("insert"))
                        w.insert(pos, code)
                        w.icursor(pos + len(code))
            finally:
                self._programmatic_edit = False
        # Commit tooltip Text immediately so queued <<Modified>> events do not create duplicate steps.
        if isinstance(w, tk.Text):
            self._commit_text_widget_now(w)
        self._update_fmt_status()

    def _commit_text_widget_now(self, w: tk.Text) -> None:
        fn = self._text_committers.get(str(w))
        if fn is not None:
            self._programmatic_edit = True
            try:
                fn()
            finally:
                self._programmatic_edit = False
        try:
            w.edit_modified(False)
        except tk.TclError:
            pass

    def _insert_newline_code(self) -> None:
        w = self._active_text_widget()
        if isinstance(w, tk.Text):
            self._insert_mc_code("\n")
        else:
            messagebox.showinfo("仅 tooltip 支持换行", "单行按钮文字框不支持换行；请在 tooltip 悬浮提示框里插入换行。", parent=self.root)

    def _strip_format_in_focus(self) -> None:
        w = self._active_text_widget()
        if w is None:
            return
        raw = self._widget_content(w)
        stripped = strip_mc_formatting(raw)
        removed = len(raw) - len(stripped)
        if removed == 0:
            self.set_status("当前输入框没有可去除的 § 格式码")
            return
        with self._undo_scope(self.edit_lang):
            self._programmatic_edit = True
            try:
                if isinstance(w, tk.Text):
                    ranges = w.tag_ranges("sel")
                    if len(ranges) >= 2:
                        a, b = w.index(ranges[0]), w.index(ranges[1])
                        part = w.get(a, b)
                        w.delete(a, b)
                        w.insert(a, strip_mc_formatting(part))
                    else:
                        w.delete("1.0", "end")
                        w.insert("1.0", stripped)
                else:
                    try:
                        has_sel = bool(w.selection_present())
                    except tk.TclError:
                        has_sel = False
                    if has_sel:
                        a, b = int(w.index("sel.first")), int(w.index("sel.last"))
                        selected_part = raw[a:b]
                        w.delete(a, b)
                        w.insert(a, strip_mc_formatting(selected_part))
                    else:
                        w.delete(0, "end")
                        w.insert(0, stripped)
            finally:
                self._programmatic_edit = False
        if isinstance(w, tk.Text):
            self._commit_text_widget_now(w)
        self._update_fmt_status()
        self.set_status(f"已去除 {removed} 个格式码字符（可用 Ctrl+Z 撤销，尚未保存）")

    def _pick_hex_color_code(self) -> None:
        chosen = colorchooser.askcolor(parent=self.root, title="选择自定义颜色（生成原版 §x§R§R§G§G§B§B 代码）")
        if not chosen or not chosen[0]:
            return
        r, g, b = (int(round(float(v))) for v in chosen[0][:3])
        hex_seq = "§x" + "".join(f"§{d}" for d in f"{r:02x}{g:02x}{b:02x}")
        self._insert_mc_code(hex_seq, "§r")

    def _update_fmt_status(self) -> None:
        if not hasattr(self, "fmt_warn_var"):
            return
        w = self._active_text_widget()
        if w is None:
            self.fmt_warn_var.set("支持 §0-§f、§l/o/n/m/k、§r 及 §x 自定义十六进制色")
            return
        try:
            text = self._widget_content(w)
        except Exception:
            return
        _runs, warns = parse_mc_runs(text)
        if warns:
            self.fmt_warn_var.set("⚠ " + warns[0] + (f"（另有 {len(warns) - 1} 处问题）" if len(warns) > 1 else ""))
            try:
                self.fmt_warn_var._label_fg = PALETTE["red"]  # type: ignore[attr-defined]
            except Exception:
                pass
        elif "§" in text:
            self.fmt_warn_var.set("§ 格式码有效 · 上方按钮预览与下方 tooltip 预览已按颜色显示")
        else:
            self.fmt_warn_var.set("代码：§l粗 §o斜 §n下划线 §m删 §k混淆；§0-f 颜色、§r 重置、调色盘自定义色")
        # Update label color via tracked label reference if set.
        lbl = getattr(self, "_fmt_warn_label", None)
        if lbl is not None:
            try:
                lbl.configure(fg=PALETTE["red"] if warns else (PALETTE["green"] if "§" in text else PALETTE["muted"]))
            except tk.TclError:
                pass

    def _draw_sidebar_tip_preview(self, tip_text: tk.Text, canvas: tk.Canvas) -> None:
        try:
            if not canvas.winfo_exists():
                return
        except tk.TclError:
            return
        txt = tip_text.get("1.0", "end-1c")
        cw = max(360, canvas.winfo_width() - 4)
        box_w = cw - 8
        body_lines = self._tooltip_to_lines(txt or "（空 tooltip）", "#ffffff", box_w - 16, 9, max_lines=8)
        est_h = len(body_lines) * self._line_height(9) + 16
        canvas.configure(height=max(56, min(260, est_h + 8)))
        canvas.delete("all")
        self._draw_tooltip_box(canvas, txt or "（空 tooltip）", None, box_w, 4, 4)

    def _set_entry_value(self, entry: tk.Entry, value: str) -> None:
        # Outer undo scope groups delete+insert into one discrete action (absorbs trace scopes inside).
        with self._undo_scope(self.edit_lang):
            self._programmatic_edit = True
            try:
                entry.delete(0, "end")
                entry.insert(0, value)
            finally:
                self._programmatic_edit = False

    def _fill_option_missing(self, opt: OptionSpec, vks: list[str]) -> None:
        w = self.working_for(self.edit_lang)
        ref = self.reference_dict()
        added = 0
        with self._undo_scope(self.edit_lang):
            for k in [opt.name_key, opt.tooltip_key, *vks]:
                if k not in w and isinstance(ref.get(k), str):
                    w[k] = ref[k]
                    if k in self.field_setters:
                        self.field_setters[k](w[k])
                    added += 1
        self._schedule_preview_redraw()
        self._draw_mini_preview()
        self.update_dirty_label()
        self.set_status(f"已为 {opt.name_key} 补齐 {added} 个缺失文本（未保存）")

    def _fill_tip_from_ref(self, tip_text: tk.Text, setter: Callable[[str], None], tip_key: str) -> None:
        v = str(self.reference_dict().get(tip_key, ""))
        with self._undo_scope(self.edit_lang):
            self._programmatic_edit = True
            try:
                self.working_for(self.edit_lang)[tip_key] = v
                setter(v)
            finally:
                self._programmatic_edit = False

    def _fill_values_ref(self) -> None:
        if not self.selected_item or self.selected_item[0] != "option":
            return
        opt = self.selected_item[1]
        pnode = self.nodes.get("page:" + opt.page_enum)
        vks = self._option_value_keys_map(pnode).get(opt.name_key, []) if pnode else []
        w = self.working_for(self.edit_lang)
        ref = self.reference_dict()
        n = 0
        with self._undo_scope(self.edit_lang):
            for vk in vks:
                if vk not in w and isinstance(ref.get(vk), str):
                    w[vk] = ref[vk]
                    if vk in self.field_setters:
                        self.field_setters[vk](ref[vk])
                    n += 1
        self._schedule_preview_redraw()
        self._draw_mini_preview()
        self.set_status(f"已为 {opt.name_key} 填齐 {n} 个取值参考文本（未保存）")

    def show_node(self, node_id: str) -> None:
        if node_id not in self.nodes:
            node_id = "hub" if "hub" in self.nodes else (self.node_order[0] if self.node_order else "hub")
        changed_node = node_id != self.current_node_id
        self.current_node_id = node_id
        self._view_is_filter = False
        self._hover_idx = None
        self.render_preview(False)
        node_obj = self.nodes.get(node_id)
        if changed_node:
            self.selected_id = None
            if node_obj is not None and node_obj.page is not None:
                first_opt = next((s for s in self._view_items if s[0] == "option"), None)
                if first_opt is not None:
                    self.select_item(first_opt, rebuild_sidebar=True)
                    self.update_dirty_label()
                    self._update_edit_lang_info()
                    return
            if node_obj is not None and node_obj.node_id == "hub":
                first_page = next((s for s in self._view_items if s[0] == "key" and len(s) >= 4 and s[3]), None)
                if first_page is not None:
                    self.select_item(first_page, rebuild_sidebar=True)
                    self.update_dirty_label()
                    self._update_edit_lang_info()
                    return
        self._ensure_selection()
        self.update_dirty_label()
        self._update_edit_lang_info()

    def _apply_filter_mode(self) -> None:
        if self._filter_active():
            self._view_is_filter = True
            self.render_preview(True)
        else:
            self._view_is_filter = False
            self.render_preview(False)
        self._ensure_selection()
        self.update_dirty_label()
        self._update_edit_lang_info()

    def fill_node_missing(self) -> None:
        lang = self.edit_lang
        w = self.working_for(lang)
        ref = self.reference_dict()
        cur_node = self.nodes.get(self.current_node_id)
        pool = self._current_view_keys if self._filter_active() else (self._stat_keys_for_node(cur_node) if cur_node else [])
        added = 0
        with self._undo_scope(lang):
            for k in pool:
                if k not in w and isinstance(ref.get(k), str):
                    w[k] = ref[k]
                    added += 1
        self.render_preview(True)
        self._build_sidebar_for_selection()
        self.update_dirty_label()
        self.set_status(f"已用 {self.ref_lang} 参考文补齐当前预览 {added} 个缺失键到 {lang}（尚未写入磁盘）")

    def copy_text(self, text: str) -> None:
        self.root.clipboard_clear()
        self.root.clipboard_append(text)
        self.set_status(f"已复制键名：{text}")

    def fill_all_missing_with_ref(self) -> None:
        ref = self.reference_dict()
        if not ref:
            messagebox.showinfo("无参考文本", "参考语言没有可用键。", parent=self.root)
            return
        lang = self.edit_lang
        w = self.working_for(lang)
        missing = [k for k, v in ref.items() if isinstance(v, str) and k not in w]
        if not missing:
            messagebox.showinfo("没有缺失键", f"{lang} 相对 {self.ref_lang} 没有缺失键。", parent=self.root)
            return
        ok = messagebox.askokcancel(
            "补齐当前语言缺失键",
            f"将把 {len(missing)} 个 {lang} 缺少的键用 {self.ref_lang} 原文预填到当前编辑缓冲区。\n"
            "预填后可以直接逐个改成目标语言译文，确认无误后再点保存。\n\n是否继续？",
            parent=self.root,
        )
        if not ok:
            return
        with self._undo_scope(lang):
            for k in missing:
                w[k] = ref[k]
        self._rebuild_nav_tree()
        self.render_preview(True)
        self._build_sidebar_for_selection()
        self.update_dirty_label()
        self._update_edit_lang_info()
        self.set_status(f"已为 {lang} 预填 {len(missing)} 个缺失键（未保存）")

    def discard_current_language(self) -> None:
        if not self.is_lang_dirty(self.edit_lang):
            self.set_status(f"{self.edit_lang} 没有未保存修改")
            return
        if not messagebox.askyesno("放弃未保存修改", f"确定放弃 {self.edit_lang} 所有尚未写入磁盘的修改吗？", parent=self.root):
            return
        with self._undo_scope(self.edit_lang):
            w = self.working_for(self.edit_lang)
            w.clear()
            w.update(copy.deepcopy(self.lang_data.get(self.edit_lang, {})))
        self._rebuild_nav_tree()
        self.render_preview(True)
        self._build_sidebar_for_selection()
        self.update_dirty_label()
        self._update_edit_lang_info()

    def open_add_key_dialog(self) -> None:
        dlg = tk.Toplevel(self.root)
        dlg.title("新增语言键到 " + self.edit_lang)
        dlg.transient(self.root)
        dlg.grab_set()
        dlg.configure(bg=PALETTE["bg"])
        dlg.geometry("680x260")

        ttk.Label(dlg, text="键名（例如 caustica.options.rt.myButton）：", padding=(14, 12, 14, 2)).pack(anchor="w")
        key_var = tk.StringVar(value="caustica.options.rt." if self.edit_lang in self.lang_data else "")
        ke = make_entry(dlg, key_var)
        ke.pack(fill="x", padx=14, ipady=4)
        ttk.Label(dlg, text="文本内容：", padding=(14, 8, 14, 2)).pack(anchor="w")
        val_var = tk.StringVar()
        ve = make_entry(dlg, val_var)
        ve.pack(fill="x", padx=14, ipady=4)

        def confirm() -> None:
            k = key_var.get().strip()
            if not k or any(ch.isspace() for ch in k):
                messagebox.showwarning("键名无效", "键名不能为空且不能包含空白字符。", parent=dlg)
                return
            w = self.working_for(self.edit_lang)
            if k in w and not messagebox.askyesno("键已存在", "该键已存在，覆盖它的值吗？", parent=dlg):
                return
            with self._undo_scope(self.edit_lang):
                w[k] = val_var.get()
            if k not in self.known_keys and k not in self.extra_keys:
                self.extra_keys.append(k)
            self._rebuild_model()
            self._rebuild_nav_tree()
            self.clear_filters()
            self.search_var.set(k)
            self.root.after(260, self._apply_filter_mode)
            self.update_dirty_label()
            dlg.destroy()

        btns = ttk.Frame(dlg, padding=14)
        btns.pack(fill="x", side="bottom")
        ttk.Button(btns, text="确定添加", style="Accent.TButton", command=confirm).pack(side="right", padx=4)
        ttk.Button(btns, text="取消", command=dlg.destroy).pack(side="right")
        ke.focus_set()
        dlg.bind("<Return>", lambda _e: confirm())

    # ---- saving from Tab 1 -------------------------------------------------------------------

    def _save_languages_impl(self, codes: list[str]) -> tuple[bool, list[str]]:
        written: list[str] = []
        backup_dir: Path | None = None
        for code in codes:
            if not is_valid_lang_code(code):
                messagebox.showerror("语言代码无效", f"{code!r} 不是合法的语言代码，未保存。", parent=self.root)
                return False, written
            target = self.lang_dir / f"{code}.json"
            original = self.lang_data.get(code, {})
            working = self.working_for(code)
            if working == original and target.is_file():
                continue

            if target.is_file() and code in self.lang_data:
                try:
                    disk_now, _ = read_lang_file(target)
                except Exception as exc:  # noqa: BLE001
                    messagebox.showerror("读取磁盘文件失败", f"{target.name}: {exc}", parent=self.root)
                    return False, written
                if disk_now != original:
                    use_disk = messagebox.askyesno(
                        "磁盘文件已被外部修改",
                        f"{target.name} 在本工具加载后被其他程序修改过。\n\n"
                        "是 = 放弃本工具的未保存修改并采用磁盘最新内容\n"
                        "否 = 停止保存（保留编辑缓冲区，不覆盖磁盘）",
                        parent=self.root,
                    )
                    if use_disk:
                        self.working[code] = copy.deepcopy(disk_now)
                        self.lang_data[code] = disk_now
                    return False, written

            if target.is_file() and self.backup_var.get():
                if backup_dir is None:
                    backup_dir = unique_backup_dir(backup_root_for(self.lang_dir, self.project_root))
                    backup_dir.mkdir(parents=True, exist_ok=True)
                shutil.copy2(target, backup_dir / target.name)

            fmt = self.lang_formats.get(
                code,
                self.lang_formats.get(self.ref_lang, FileFormat(indent="  ", newline="\n", bom=False, trailing_newline=True)),
            )
            ordered = ordered_for_save(working, original.keys(), self._reference_order())
            try:
                write_lang_file_atomic(target, ordered, fmt)
                saved_data, _ = read_lang_file(target)
            except Exception as exc:  # noqa: BLE001
                messagebox.showerror("保存失败", f"写入 {target} 失败：\n{exc}", parent=self.root)
                return False, written
            self.lang_data[code] = saved_data
            self.working[code] = copy.deepcopy(saved_data)
            self.lang_formats[code] = fmt
            self.lang_sizes[code] = target.stat().st_size
            written.append(code)

        if backup_dir is not None:
            self.last_backup_dir = backup_dir
            self.open_backup_btn.state(["!disabled"])
        return True, written

    def _after_languages_saved(self) -> None:
        self._rebuild_model()
        self._populate_lang_combos()
        self._rebuild_nav_tree()
        self._apply_filter_mode()
        self.update_dirty_label()
        self.refresh_export_target_list(select_all_initial=False)
        if self.current_parsed_import is not None:
            self.refresh_import_preview()

    def save_current_language(self) -> None:
        ok, written = self._save_languages_impl([self.edit_lang])
        if ok:
            self._after_languages_saved()
            self.set_status(f"已保存 {self.edit_lang}.json（{len(self.working_for(self.edit_lang))} 个键）" if written else f"{self.edit_lang} 无变化，无需写入")

    def save_all_languages(self) -> bool:
        dirty = self.dirty_codes()
        if not dirty:
            return True
        ok, written = self._save_languages_impl(dirty)
        self._after_languages_saved()
        self.set_status(f"已保存 {len(written)} 个语言文件：{', '.join(written)}" if written else "没有需要写入的变化")
        return ok

    def on_ctrl_s(self, _event: tk.Event | None = None) -> None:
        if self.notebook.index(self.notebook.select()) == 0:
            if self.is_lang_dirty(self.edit_lang):
                self.save_current_language()
            elif self.dirty_codes():
                self.save_all_languages()
        elif self.dirty_codes():
            self.save_all_languages()

    def on_ctrl_f(self, _event: tk.Event | None = None) -> None:
        self.notebook.select(self.tab_edit)
        self.search_entry.focus_set()

    # ---- directory controls -----------------------------------------------------------------

    def browse_lang_dir(self) -> None:
        initial = self.lang_dir if self.lang_dir.is_dir() else Path.home()
        chosen = filedialog.askdirectory(parent=self.root, title="选择语言 JSON 所在目录", initialdir=str(initial))
        if not chosen:
            return
        if self.dirty_codes() and not self._confirm_discard_all("切换语言目录会丢弃所有语言未保存的修改。"):
            return
        self.lang_dir = Path(chosen).resolve()
        self.project_root = detect_project_root(self.lang_dir) or self.project_root
        self.last_export_dir = self.lang_dir
        self.last_import_dir = self.lang_dir
        self.current_parsed_import = None
        self.current_import_path = None
        self.import_path_var.set("")
        self.reload_everything()

    def browse_project_root(self) -> None:
        initial = self.project_root if self.project_root and self.project_root.is_dir() else self.lang_dir
        chosen = filedialog.askdirectory(parent=self.root, title="选择 bettercaustica 仓库根目录（含 src/main/java）", initialdir=str(initial))
        if not chosen:
            return
        self.project_root = Path(chosen).resolve()
        cand_lang = self.project_root / LANG_REL
        if cand_lang.is_dir():
            switch = messagebox.askyesno("同时切换语言目录？", f"检测到该仓库的语言目录：\n{cand_lang}\n\n是否同时切换语言目录到此处？", parent=self.root)
            if switch:
                if self.dirty_codes() and not self._confirm_discard_all("切换会丢弃未保存修改。"):
                    return
                self.lang_dir = cand_lang.resolve()
                self.lang_dir_var.set(str(self.lang_dir))
                self.reload_everything()
                return
        self._rebuild_model()
        self._rebuild_nav_tree()
        self.show_node(self.current_node_id)
        self.set_status(f"设置目录源码根目录已设为：{self.project_root}（解析到 {len(self.catalog.options) if self.catalog else 0} 个选项）")

    def _confirm_discard_all(self, detail: str) -> bool:
        dirty = self.dirty_codes()
        ans = messagebox.askyesnocancel("存在未保存修改", f"{detail}\n未保存语言：{', '.join(dirty)}\n\n是 = 先全部保存再继续\n否 = 放弃未保存修改并继续\n取消 = 不操作", parent=self.root)
        if ans is None:
            return False
        if ans is True:
            return self.save_all_languages()
        self.working = {c: copy.deepcopy(d) for c, d in self.lang_data.items()}
        return True

    def manual_reload(self) -> None:
        if self.dirty_codes() and not self._confirm_discard_all("重新从磁盘加载语言文件将覆盖编辑缓冲区。"):
            return
        keep_edit, keep_ref, keep_node = self.edit_lang, self.ref_lang, self.current_node_id
        self.reload_everything(initial_lang=keep_edit, initial_ref=keep_ref)
        if keep_node in self.nodes:
            self.goto_node(keep_node)

    def open_lang_dir_in_os(self) -> None:
        target = Path(self.lang_dir_var.get()).expanduser()
        if target.is_dir():
            self._open_in_os(target)
        else:
            messagebox.showinfo("目录不存在", f"目录不存在：{target}", parent=self.root)

    def open_backup_dir(self) -> None:
        if self.last_backup_dir and self.last_backup_dir.is_dir():
            self._open_in_os(self.last_backup_dir)

    def _open_in_os(self, path: Path) -> None:
        try:
            if sys.platform.startswith("win"):
                os.startfile(str(path))  # noqa: S606 - user-initiated folder open
            elif sys.platform == "darwin":
                import subprocess

                subprocess.Popen(["open", str(path)])
            else:
                import subprocess

                subprocess.Popen(["xdg-open", str(path)])
        except Exception as exc:  # noqa: BLE001
            messagebox.showwarning("无法打开文件夹", str(exc), parent=self.root)

    def on_close(self) -> None:
        if self.dirty_codes():
            ans = messagebox.askyesnocancel("有未保存的语言修改", "仍有语言修改尚未写入文件。\n\n是 = 全部保存后退出\n否 = 不保存直接退出\n取消 = 返回继续编辑", parent=self.root)
            if ans is None:
                return
            if ans is True and not self.save_all_languages():
                return
        self.root.destroy()

    # ---- Tab 2 UI ---------------------------------------------------------------------------

    def _build_io_tab(self, parent: ttk.Frame) -> None:
        paned = tk.PanedWindow(
            parent, orient="horizontal", bg=PALETTE["bg"], bd=0, sashwidth=6,
            sashrelief="flat", showhandle=False, opaqueresize=True,
        )
        paned.pack(fill="both", expand=True, padx=8, pady=8)

        left_outer = ttk.Frame(paned)
        right_outer = ttk.Frame(paned)
        paned.add(left_outer, width=600, minsize=540, stretch="never")
        paned.add(right_outer, minsize=560, stretch="always")

        export_scroll = ScrollFrame(left_outer, min_content_width=560)
        export_scroll.pack(fill="both", expand=True, padx=(0, 4))
        left = export_scroll.content

        ttk.Label(left, text="导出其余语言缺少的键（合并成单个文件）", style="Section.TLabel").pack(anchor="w", padx=8, pady=(6, 4))

        ref_box = tk.Frame(left, bg=PALETTE["card"], highlightbackground=PALETTE["border"], highlightthickness=1)
        ref_box.pack(fill="x", padx=6, pady=4)
        tk.Label(ref_box, text="基准（参考）语言文件 — 其他语言与它对比，找出缺少的键：", bg=PALETTE["card"], fg=PALETTE["fg"], font=("Microsoft YaHei UI", 9, "bold"), anchor="w").pack(fill="x", padx=10, pady=(8, 4))
        ref_row = tk.Frame(ref_box, bg=PALETTE["card"])
        ref_row.pack(fill="x", padx=10, pady=2)
        self.export_ref_path_var = tk.StringVar()
        ref_entry = make_entry(ref_row, self.export_ref_path_var)
        ref_entry.pack(side="left", fill="x", expand=True, ipady=4)
        ttk.Button(ref_row, text="浏览…（推荐最大）", command=self.browse_export_reference).pack(side="left", padx=(6, 0))

        self._make_largest_banner(ref_box, command=self.use_largest_as_export_ref)

        ref_quick = tk.Frame(ref_box, bg=PALETTE["card"])
        ref_quick.pack(fill="x", padx=10, pady=(0, 8))
        ttk.Button(ref_quick, text="用 en_us.json 作基准", style="Small.TButton", command=self.use_en_us_as_export_ref).pack(side="left")
        self.export_ref_info_var = tk.StringVar()
        tk.Label(ref_quick, textvariable=self.export_ref_info_var, bg=PALETTE["card"], fg=PALETTE["muted"], font=("Microsoft YaHei UI", 9), anchor="w").pack(side="left", padx=10)
        self.export_ref_path_var.trace_add("write", lambda *_: self._on_export_ref_changed())

        target_box = tk.Frame(left, bg=PALETTE["card"], highlightbackground=PALETTE["border"], highlightthickness=1)
        target_box.pack(fill="x", padx=6, pady=6)
        tk.Label(target_box, text="参与导出的目标语言（点击勾选，可全选/反选）：", bg=PALETTE["card"], fg=PALETTE["fg"], font=("Microsoft YaHei UI", 9, "bold"), anchor="w").pack(fill="x", padx=10, pady=(8, 2))

        t_tools = tk.Frame(target_box, bg=PALETTE["card"])
        t_tools.pack(fill="x", padx=8, pady=2)
        ttk.Button(t_tools, text="全选", style="Small.TButton", command=lambda: self._export_select_mode("all")).pack(side="left", padx=2)
        ttk.Button(t_tools, text="全不选", style="Small.TButton", command=lambda: self._export_select_mode("none")).pack(side="left", padx=2)
        ttk.Button(t_tools, text="反选", style="Small.TButton", command=lambda: self._export_select_mode("invert")).pack(side="left", padx=2)
        ttk.Button(t_tools, text="刷新列表/缺失数", style="Small.TButton", command=lambda: self.refresh_export_target_list(select_all_initial=False)).pack(side="left", padx=8)

        lb_wrap = tk.Frame(target_box, bg=PALETTE["card"])
        lb_wrap.pack(fill="x", padx=10, pady=4)
        self.export_target_lb = tk.Listbox(
            lb_wrap,
            selectmode="multiple",
            exportselection=False,
            height=8,
            bg=PALETTE["entry_bg"],
            fg=PALETTE["fg"],
            selectbackground=PALETTE["accent"],
            selectforeground="#ffffff",
            highlightthickness=1,
            highlightbackground=PALETTE["border"],
            relief="flat",
            font=("Microsoft YaHei UI", 10),
            activestyle="none",
        )
        ex_sb = ttk.Scrollbar(lb_wrap, orient="vertical", command=self.export_target_lb.yview)
        self.export_target_lb.configure(yscrollcommand=ex_sb.set)
        self.export_target_lb.pack(side="left", fill="x", expand=True)
        ex_sb.pack(side="right", fill="y")
        self.export_target_lb.bind("<<ListboxSelect>>", lambda _e: self._update_export_summary())

        self.export_summary_var = tk.StringVar(value="")
        tk.Label(target_box, textvariable=self.export_summary_var, bg=PALETTE["card"], fg=PALETTE["accent_hover"], font=("Microsoft YaHei UI", 9, "bold"), anchor="w", justify="left", wraplength=540).pack(fill="x", padx=10, pady=(2, 8))

        opt_box = tk.Frame(left, bg=PALETTE["card"], highlightbackground=PALETTE["border"], highlightthickness=1)
        opt_box.pack(fill="x", padx=6, pady=6)

        def opt_row(label: str, var: tk.StringVar, values: list[str], command: Callable[[], None]) -> None:
            r = tk.Frame(opt_box, bg=PALETTE["card"])
            r.pack(fill="x", padx=10, pady=4)
            tk.Label(r, text=label, bg=PALETTE["card"], fg=PALETTE["fg"], width=12, anchor="w").pack(side="left")
            cb = ttk.Combobox(r, textvariable=var, values=values, state="readonly", width=36)
            cb.pack(side="left", fill="x", expand=True)
            cb.bind("<<ComboboxSelected>>", lambda _e: command())

        self.export_scope_var = tk.StringVar(value="基准文件全部键")
        opt_row("缺失判定范围：", self.export_scope_var, ["基准文件全部键", "仅设置界面键"], lambda: self.refresh_export_target_list(select_all_initial=False))
        self.export_fill_var = tk.StringVar(value="预填基准原文（推荐）")
        opt_row("导出值内容：", self.export_fill_var, ["预填基准原文（推荐）", "留空字符串（导入时跳过空值）"], lambda: None)
        self.export_format_var = tk.StringVar(value="按语言分组（多语言合并推荐）")
        opt_row("合并格式：", self.export_format_var, ["按语言分组（多语言合并推荐）", "单语言扁平 JSON（仅选 1 种）"], lambda: None)

        ex_btn_row = tk.Frame(left, bg=PALETTE["bg"])
        ex_btn_row.pack(fill="x", padx=6, pady=8)
        ttk.Button(ex_btn_row, text="导出合并 JSON 文件…", style="Accent.TButton", command=self.export_missing_pack).pack(side="left")
        ttk.Button(ex_btn_row, text="打开上次导出目录", style="Small.TButton", command=self.open_last_export_dir).pack(side="left", padx=10)

        self.export_result_var = tk.StringVar(value="")
        tk.Label(left, textvariable=self.export_result_var, bg=PALETTE["bg"], fg=PALETTE["green"], font=("Microsoft YaHei UI", 9), wraplength=560, justify="left", anchor="w").pack(fill="x", padx=10, pady=(0, 12))

        # Import side.
        ttk.Label(right_outer, text="导入翻译好的 JSON，覆盖到 bettercaustica 语言目录", style="Section.TLabel").pack(anchor="w", padx=6, pady=(6, 4))

        imp_file_box = tk.Frame(right_outer, bg=PALETTE["card"], highlightbackground=PALETTE["border"], highlightthickness=1)
        imp_file_box.pack(fill="x", padx=4, pady=4)
        row_if = tk.Frame(imp_file_box, bg=PALETTE["card"])
        row_if.pack(fill="x", padx=10, pady=(8, 2))
        tk.Label(row_if, text="翻译文件：", bg=PALETTE["card"], fg=PALETTE["fg"], font=("Microsoft YaHei UI", 10, "bold")).pack(side="left")
        self.import_path_var = tk.StringVar()
        imp_entry = make_entry(row_if, self.import_path_var)
        imp_entry.pack(side="left", fill="x", expand=True, padx=(4, 6), ipady=4)
        ttk.Button(row_if, text="选择文件…", command=lambda: self.browse_import_file(False)).pack(side="left", padx=2)
        ttk.Button(row_if, text="语言目录里选（推荐最大）", style="Small.TButton", command=lambda: self.browse_import_file(True)).pack(side="left", padx=2)

        self._make_largest_banner(imp_file_box, command=self.use_largest_as_import_file)

        imp_links = tk.Frame(imp_file_box, bg=PALETTE["card"])
        imp_links.pack(fill="x", padx=10, pady=(0, 8))
        ttk.Button(imp_links, text="上次导出目录…", style="Small.TButton", command=self.browse_last_export_dir_for_import).pack(side="left")
        self.import_parse_info_var = tk.StringVar(value='支持分组 {"zh_cn": {"键": "译文"}} 或扁平 {"键": "译文"}')
        tk.Label(imp_links, textvariable=self.import_parse_info_var, bg=PALETTE["card"], fg=PALETTE["muted"], font=("Microsoft YaHei UI", 8), anchor="w", wraplength=540, justify="left").pack(side="left", padx=8)
        self.import_path_var.trace_add("write", self._on_import_path_trace)

        tgt_imp = tk.Frame(right_outer, bg=PALETTE["card"], highlightbackground=PALETTE["border"], highlightthickness=1)
        tgt_imp.pack(fill="x", padx=4, pady=4)
        tk.Label(tgt_imp, text="目标语言：分组 JSON 按顶层语言代码自动分发；扁平 JSON 写入下面点击勾选的语言（单击即可多选）：", bg=PALETTE["card"], fg=PALETTE["fg"], font=("Microsoft YaHei UI", 9), anchor="w", wraplength=680, justify="left").pack(fill="x", padx=10, pady=(6, 2))

        it_tools = tk.Frame(tgt_imp, bg=PALETTE["card"])
        it_tools.pack(fill="x", padx=10, pady=2)
        ttk.Button(it_tools, text="当前编辑语言", style="Small.TButton", command=lambda: self._select_import_targets([self.edit_lang])).pack(side="left", padx=(0, 4))
        ttk.Button(it_tools, text="全选", style="Small.TButton", command=lambda: self._select_import_targets(self.import_target_codes)).pack(side="left", padx=2)
        ttk.Button(it_tools, text="清空选择", style="Small.TButton", command=lambda: self._select_import_targets([])).pack(side="left", padx=2)
        ttk.Button(it_tools, text="刷新预览", style="Small.TButton", command=self.refresh_import_preview).pack(side="left", padx=6)
        tk.Label(it_tools, text="新语言代码:", bg=PALETTE["card"], fg=PALETTE["muted"], font=("Microsoft YaHei UI", 8)).pack(side="left", padx=(10, 2))
        self.new_lang_code_var = tk.StringVar()
        nce = make_entry(it_tools, self.new_lang_code_var, width=12, font=("Microsoft YaHei UI", 9))
        nce.pack(side="left", padx=2, ipady=2)
        ttk.Button(it_tools, text="添加并选中", style="Small.TButton", command=self.add_import_target_code).pack(side="left", padx=2)

        it_lb_frame = tk.Frame(tgt_imp, bg=PALETTE["card"])
        it_lb_frame.pack(fill="x", padx=10, pady=(2, 6))
        self.import_target_lb = tk.Listbox(
            it_lb_frame,
            selectmode="multiple",
            exportselection=False,
            height=4,
            bg=PALETTE["entry_bg"],
            fg=PALETTE["fg"],
            selectbackground=PALETTE["accent"],
            selectforeground="#ffffff",
            highlightthickness=1,
            highlightbackground=PALETTE["border"],
            relief="flat",
            font=("Microsoft YaHei UI", 9),
            activestyle="none",
        )
        it_sb = ttk.Scrollbar(it_lb_frame, orient="vertical", command=self.import_target_lb.yview)
        self.import_target_lb.configure(yscrollcommand=it_sb.set)
        self.import_target_lb.pack(side="left", fill="x", expand=True)
        it_sb.pack(side="right", fill="y")
        self.import_target_lb.bind("<<ListboxSelect>>", self._on_import_target_select)

        io_opts = ttk.Frame(right_outer, padding=(4, 4))
        io_opts.pack(fill="x")
        self.ignore_empty_var = tk.BooleanVar(value=True)
        ttk.Checkbutton(io_opts, text='忽略空字符串 ""（不写入）', variable=self.ignore_empty_var, command=self.refresh_import_preview).pack(side="left", padx=(0, 10))
        self.only_missing_var = tk.BooleanVar(value=False)
        ttk.Checkbutton(io_opts, text="仅写缺失键（不覆盖已有译文）", variable=self.only_missing_var, command=self.refresh_import_preview).pack(side="left", padx=4)
        self.import_backup_var = tk.BooleanVar(value=True)
        ttk.Checkbutton(io_opts, text="写入前备份原文件", variable=self.import_backup_var).pack(side="left", padx=8)

        self.import_summary_var = tk.StringVar(value="尚未载入翻译文件。")
        tk.Label(right_outer, textvariable=self.import_summary_var, bg=PALETTE["bg"], fg=PALETTE["accent_hover"], font=("Microsoft YaHei UI", 9, "bold"), anchor="w", justify="left", wraplength=720).pack(fill="x", padx=8, pady=(2, 4))

        pv_frame = tk.Frame(right_outer, bg=PALETTE["bg"])
        pv_frame.pack(fill="both", expand=True, padx=4, pady=2)
        cols = ("lang", "action", "key", "new", "old")
        self.import_tree = ttk.Treeview(pv_frame, columns=cols, show="headings", selectmode="browse", height=10)
        self.import_tree.heading("lang", text="目标语言")
        self.import_tree.heading("action", text="动作")
        self.import_tree.heading("key", text="键")
        self.import_tree.heading("new", text="导入值（预览）")
        self.import_tree.heading("old", text="当前值（预览）")
        self.import_tree.column("lang", width=82, anchor="w", stretch=False)
        self.import_tree.column("action", width=76, anchor="center", stretch=False)
        self.import_tree.column("key", width=235, anchor="w")
        self.import_tree.column("new", width=220, anchor="w")
        self.import_tree.column("old", width=180, anchor="w")
        pv_y = ttk.Scrollbar(pv_frame, orient="vertical", command=self.import_tree.yview)
        pv_x = ttk.Scrollbar(pv_frame, orient="horizontal", command=self.import_tree.xview)
        self.import_tree.configure(yscrollcommand=pv_y.set, xscrollcommand=pv_x.set)
        self.import_tree.grid(row=0, column=0, sticky="nsew")
        pv_y.grid(row=0, column=1, sticky="ns")
        pv_x.grid(row=1, column=0, sticky="ew")
        pv_frame.rowconfigure(0, weight=1)
        pv_frame.columnconfigure(0, weight=1)
        self.import_tree.tag_configure("新增", foreground=PALETTE["green"])
        self.import_tree.tag_configure("覆盖", foreground=PALETTE["warn"])
        self.import_tree.tag_configure("跳过", foreground=PALETTE["muted"])
        self.import_tree.tag_configure("无变化", foreground="#777b86")

        apply_row = ttk.Frame(right_outer, padding=(4, 6))
        apply_row.pack(fill="x")
        self.apply_import_btn = ttk.Button(apply_row, text="确认导入并写入 bettercaustica", style="Accent.TButton", command=self.apply_import)
        self.apply_import_btn.pack(side="left")
        self.apply_import_btn.state(["disabled"])
        ttk.Label(apply_row, text="默认 = 新增缺失 + 覆盖同名键；写入后自动刷新设置编辑页。", style="BgMuted.TLabel").pack(side="left", padx=10)

    def _make_largest_banner(self, parent: tk.Frame, command: Callable[[], None]) -> None:
        banner = tk.Frame(parent, bg=PALETTE["banner_bg"], highlightbackground=PALETTE["accent"], highlightthickness=1)
        banner.pack(fill="x", padx=10, pady=4)
        var = tk.StringVar()
        tk.Label(banner, textvariable=var, bg=PALETTE["banner_bg"], fg="#cfe2ff", font=("Microsoft YaHei UI", 9, "bold"), anchor="w", justify="left", wraplength=540).pack(side="left", fill="x", expand=True, padx=(8, 4), pady=5)
        ttk.Button(banner, text="使用推荐最大文件", style="Small.TButton", command=command).pack(side="right", padx=6, pady=4)

        def update_banner() -> None:
            largest = find_largest_lang_file(self.lang_dir)
            if largest:
                var.set(f"★ 文件选择推荐（体积最大语言文件）：{largest.name} · {human_size(largest.stat().st_size)}\n浏览对话框已默认填入本目录最大文件名（点此按钮可直接选用）")
            else:
                var.set("★ 当前语言目录暂无 .json 语言文件")

        update_banner()
        self._largest_banners.append(update_banner)

    def _refresh_largest_banners(self) -> None:
        for fn in self._largest_banners:
            try:
                fn()
            except Exception:
                pass

    # ---- Tab 2 export logic -----------------------------------------------------------------

    def refresh_export_ref_defaults(self) -> None:
        en_us = self.lang_dir / "en_us.json"
        if en_us.is_file():
            self.export_ref_path_var.set(str(en_us))
        else:
            largest = find_largest_lang_file(self.lang_dir)
            self.export_ref_path_var.set(str(largest) if largest else "")
        self._refresh_largest_banners()

    def use_en_us_as_export_ref(self) -> None:
        en_us = self.lang_dir / "en_us.json"
        if not en_us.is_file():
            messagebox.showinfo("不存在 en_us.json", "语言目录中没有 en_us.json。", parent=self.root)
            return
        self.export_ref_path_var.set(str(en_us))
        self.refresh_export_target_list(select_all_initial=False)

    def use_largest_as_export_ref(self) -> None:
        largest = find_largest_lang_file(self.lang_dir)
        if not largest:
            messagebox.showinfo("无可用语言文件", "当前语言目录里没有 .json 语言文件。", parent=self.root)
            return
        self.export_ref_path_var.set(str(largest))
        self.refresh_export_target_list(select_all_initial=False)

    def _ask_lang_file_recommended(self, title: str, initial_dir: Path | None) -> str:
        largest_lang = find_largest_lang_file(self.lang_dir)
        dialog_dir = initial_dir if (initial_dir and initial_dir.is_dir()) else self.lang_dir
        if not dialog_dir.is_dir():
            dialog_dir = Path.home()
        largest_in_dialog = find_largest_lang_file(dialog_dir)
        preferred_initial = largest_in_dialog or largest_lang
        initial_file = preferred_initial.name if preferred_initial else ""
        biggest_note = (
            f"推荐体积最大语言文件: {largest_lang.name} ({human_size(largest_lang.stat().st_size)})"
            if largest_lang
            else ""
        )
        full_title = f"{title} — {biggest_note}" if biggest_note else title
        if initial_file:
            full_title += f" [已预填 {initial_file}]"
        return filedialog.askopenfilename(
            parent=self.root,
            title=full_title,
            initialdir=str(dialog_dir),
            initialfile=initial_file,
            filetypes=[("JSON 文件", "*.json"), ("所有文件", "*.*")],
        )

    def browse_export_reference(self) -> None:
        chosen = self._ask_lang_file_recommended("选择基准语言文件（用于对比缺失键）", self.lang_dir)
        if chosen:
            self.export_ref_path_var.set(chosen)
            self.refresh_export_target_list(select_all_initial=False)

    def _load_export_reference(self, quiet: bool = False) -> tuple[dict[str, Any], Path] | None:
        raw_path = self.export_ref_path_var.get().strip()
        if not raw_path:
            if not quiet:
                self.export_ref_info_var.set("请填写基准语言 JSON 路径")
            return None
        p = Path(raw_path).expanduser()
        try:
            if not p.is_absolute() and (self.lang_dir / p).is_file():
                p = self.lang_dir / p
            p = p.resolve()
            d, _ = read_lang_file(p)
        except Exception as exc:  # noqa: BLE001
            if not quiet:
                self.export_ref_info_var.set(f"读取失败：{shorten(str(exc), 60)}")
            return None
        if not quiet:
            str_count = sum(1 for v in d.values() if isinstance(v, str))
            self.export_ref_info_var.set(f"基准共 {str_count} 个文本键")
        return d, p

    def _on_export_ref_changed(self) -> None:
        if not hasattr(self, "export_target_lb"):
            return
        self.refresh_export_target_list(select_all_initial=False)

    def refresh_export_target_list(self, select_all_initial: bool = False) -> None:
        if not hasattr(self, "export_target_lb"):
            return
        old_selected = set(self._selected_export_codes())
        had_items = bool(self.export_list_codes)
        self._export_guard = True
        try:
            ref_info = self._load_export_reference()
            ref_data = ref_info[0] if ref_info else {}
            ref_resolved = ref_info[1] if ref_info else None
            scope = self.export_scope_var.get()

            self.export_target_lb.delete(0, "end")
            codes: list[str] = []
            self.export_target_data = {}
            for code in list_lang_codes(self.lang_dir):
                p = self.lang_dir / f"{code}.json"
                if ref_resolved is not None and p.resolve() == ref_resolved:
                    continue
                codes.append(code)
            self.export_list_codes = codes

            largest = find_largest_lang_file(self.lang_dir)
            largest_code = largest.stem.lower() if largest else ""

            for code in codes:
                p = self.lang_dir / f"{code}.json"
                try:
                    d, _ = read_lang_file(p)
                except Exception:
                    d = {}
                self.export_target_data[code] = d
                missing = compute_missing_keys(ref_data, d, scope, self.settings_keys)
                tag_txt = "  ★体积最大" if code == largest_code else ""
                self.export_target_lb.insert("end", f"{code}.json  缺 {len(missing)} 键 / 共 {len(d)} · {human_size(p.stat().st_size) if p.exists() else '-'}{tag_txt}")

            if select_all_initial or not had_items:
                choose = set(codes)
            else:
                choose = old_selected & set(codes)
            for i, c in enumerate(codes):
                if c in choose:
                    self.export_target_lb.selection_set(i)
        finally:
            self._export_guard = False
        self._update_export_summary()

    def _selected_export_codes(self) -> list[str]:
        if not hasattr(self, "export_target_lb"):
            return []
        return [self.export_list_codes[i] for i in self.export_target_lb.curselection() if 0 <= i < len(self.export_list_codes)]

    def _export_select_mode(self, mode: str) -> None:
        self._export_guard = True
        try:
            if mode == "all":
                self.export_target_lb.selection_set(0, "end")
            elif mode == "none":
                self.export_target_lb.selection_clear(0, "end")
            elif mode == "invert":
                cur = set(self.export_target_lb.curselection())
                self.export_target_lb.selection_clear(0, "end")
                for i in range(len(self.export_list_codes)):
                    if i not in cur:
                        self.export_target_lb.selection_set(i)
        finally:
            self._export_guard = False
        self._update_export_summary()

    def _update_export_summary(self) -> None:
        if not hasattr(self, "export_summary_var"):
            return
        selected = self._selected_export_codes()
        scope = self.export_scope_var.get()
        ref_info = self._load_export_reference(quiet=True)
        ref_data = ref_info[0] if ref_info else {}
        total_items = 0
        distinct: set[str] = set()
        for code in selected:
            d = self.export_target_data.get(code)
            if d is None:
                try:
                    d, _ = read_lang_file(self.lang_dir / f"{code}.json")
                except Exception:
                    d = {}
            miss = compute_missing_keys(ref_data, d, scope, self.settings_keys)
            total_items += len(miss)
            distinct.update(miss)
        self.export_summary_var.set(f"已选 {len(selected)} 种语言 · 共 {total_items} 个待翻译条目（合并了 {len(distinct)} 个不同键）")

    def export_missing_pack(self) -> None:
        selected = self._selected_export_codes()
        if not selected:
            messagebox.showwarning("未选择目标语言", "请至少选择一种要导出缺失键的目标语言。", parent=self.root)
            return
        ref_info = self._load_export_reference()
        if ref_info is None:
            messagebox.showwarning("基准文件不可用", "请检查基准语言文件路径是否正确且为 JSON 对象。", parent=self.root)
            return
        ref_data, ref_path = ref_info
        scope = self.export_scope_var.get()
        missing_by_lang: dict[str, list[str]] = {}
        for code in selected:
            try:
                d, _ = read_lang_file(self.lang_dir / f"{code}.json")
            except Exception as exc:  # noqa: BLE001
                messagebox.showerror("读取语言文件失败", f"{code}: {exc}", parent=self.root)
                return
            missing_by_lang[code] = compute_missing_keys(ref_data, d, scope, self.settings_keys)

        total_items = sum(len(v) for v in missing_by_lang.values())
        flat = self.export_format_var.get().startswith("单语言扁平")
        if flat and len(selected) != 1:
            messagebox.showwarning("格式与语言数量不符", "选择了“单语言扁平 JSON”，但目标语言选了多个。\n请只保留 1 个目标语言，或改用“按语言分组”格式。", parent=self.root)
            return

        prefill = not self.export_fill_var.get().startswith("留空")
        payload = build_export_payload(missing_by_lang, ref_data, prefill=prefill, flat=flat)

        initial_dir = self.last_export_dir if self.last_export_dir.is_dir() else self.lang_dir
        stamp = datetime.now().strftime("%Y%m%d_%H%M")
        default_name = f"bettercaustica_missing_{selected[0]}_{stamp}.json" if flat else f"bettercaustica_missing_merged_{stamp}.json"
        save_path = filedialog.asksaveasfilename(
            parent=self.root,
            title="保存合并后的缺失键 JSON",
            initialdir=str(initial_dir),
            initialfile=default_name,
            defaultextension=".json",
            filetypes=[("JSON 文件", "*.json")],
        )
        if not save_path:
            return
        out = Path(save_path).resolve()
        try:
            out.write_bytes((json.dumps(payload, ensure_ascii=False, indent=2) + "\n").encode("utf-8"))
        except Exception as exc:  # noqa: BLE001
            messagebox.showerror("导出失败", f"写入文件失败：\n{exc}", parent=self.root)
            return

        self.last_export_dir = out.parent
        self.last_export_path = out
        per_lang = "，".join(f"{k}:{len(v)}" for k, v in missing_by_lang.items())
        msg = (
            f"导出成功：{out.name}（{human_size(out.stat().st_size)}）\n"
            f"保存位置：{out}\n"
            f"基准：{ref_path.name} · 目标 {len(selected)} 种语言 · 共 {total_items} 个条目\n"
            f"各语言缺失数：{per_lang}\n\n"
            "翻译完成后到右侧“导入”区选择此文件即可覆盖回语言目录。"
        )
        self.export_result_var.set(msg)
        self.set_status(f"已导出缺失键合并文件：{out}")
        messagebox.showinfo("缺失键导出完成", msg, parent=self.root)

    def open_last_export_dir(self) -> None:
        target = self.last_export_dir if self.last_export_dir.is_dir() else self.lang_dir
        self._open_in_os(target)

    # ---- Tab 2 import logic -----------------------------------------------------------------

    def reset_import_targets(self, initial: bool = False) -> None:
        self.import_target_codes = list_lang_codes(self.lang_dir)
        if not initial and self.edit_lang not in self.import_target_codes and is_valid_lang_code(self.edit_lang):
            self.import_target_codes.append(self.edit_lang)
        default_sel = [self.edit_lang] if self.edit_lang in self.import_target_codes else (["en_us"] if "en_us" in self.import_target_codes else self.import_target_codes[:1])
        self._rebuild_import_target_listbox(selected=default_sel)
        self.refresh_import_preview()

    def _rebuild_import_target_listbox(self, selected: list[str]) -> None:
        self._import_target_guard = True
        try:
            self.import_target_lb.delete(0, "end")
            for code in self.import_target_codes:
                suffix = "" if (self.lang_dir / f"{code}.json").is_file() else "  [新文件]"
                self.import_target_lb.insert("end", code + suffix)
            for i, c in enumerate(self.import_target_codes):
                if c in selected:
                    self.import_target_lb.selection_set(i)
        finally:
            self._import_target_guard = False

    def _selected_import_targets(self) -> list[str]:
        return [self.import_target_codes[i] for i in self.import_target_lb.curselection() if 0 <= i < len(self.import_target_codes)]

    def _select_import_targets(self, codes: list[str]) -> None:
        for c in codes:
            c = normalize_lang_code(c)
            if is_valid_lang_code(c) and c not in self.import_target_codes:
                self.import_target_codes.append(c)
        self._rebuild_import_target_listbox(selected=[normalize_lang_code(c) for c in codes])
        self.refresh_import_preview()

    def _on_import_target_select(self, _event: tk.Event) -> None:
        if not self._import_target_guard:
            self.refresh_import_preview()

    def add_import_target_code(self) -> None:
        code = normalize_lang_code(self.new_lang_code_var.get())
        if not is_valid_lang_code(code):
            messagebox.showwarning("语言代码无效", "请输入形如 zh_cn、en_us 的语言代码（仅限字母数字和下划线）。", parent=self.root)
            return
        self.new_lang_code_var.set("")
        current = self._selected_import_targets()
        if code not in current:
            current.append(code)
        self._select_import_targets(current)

    def browse_import_file(self, force_lang_dir: bool) -> None:
        initial = self.lang_dir if force_lang_dir else (self.last_import_dir if self.last_import_dir.is_dir() else self.lang_dir)
        chosen = self._ask_lang_file_recommended("选择要导入的翻译 JSON", initial)
        if chosen:
            self.import_path_var.set(chosen)
            self.load_import_from_path(Path(chosen))
            self.last_import_dir = Path(chosen).resolve().parent

    def browse_last_export_dir_for_import(self) -> None:
        initial = self.last_export_dir if self.last_export_dir.is_dir() else self.lang_dir
        chosen = self._ask_lang_file_recommended("从上次导出目录选择已翻译 JSON", initial)
        if chosen:
            self.import_path_var.set(chosen)
            self.load_import_from_path(Path(chosen))
            self.last_import_dir = Path(chosen).resolve().parent

    def use_largest_as_import_file(self) -> None:
        largest = find_largest_lang_file(self.lang_dir)
        if not largest:
            messagebox.showinfo("无语言文件", "当前语言目录没有 .json 文件。", parent=self.root)
            return
        self.import_path_var.set(str(largest))
        self.load_import_from_path(largest)

    def _on_import_path_trace(self, *_args: Any) -> None:
        if self._import_debounce:
            try:
                self.root.after_cancel(self._import_debounce)
            except Exception:
                pass
        self._import_debounce = self.root.after(450, self._debounced_import_load)

    def _debounced_import_load(self) -> None:
        self._import_debounce = None
        raw = self.import_path_var.get().strip()
        if not raw:
            return
        p = Path(raw).expanduser()
        if self.current_import_path is not None and p.resolve() == self.current_import_path.resolve():
            return
        if p.is_file() and p.suffix.lower() == ".json":
            self.load_import_from_path(p)

    def load_import_from_path(self, path: Path) -> None:
        try:
            parsed = parse_import_file(path)
        except Exception as exc:  # noqa: BLE001
            self.current_parsed_import = None
            self.current_import_path = None
            self.import_parse_info_var.set(f"解析失败：{shorten(str(exc), 150)}")
            self.refresh_import_preview()
            messagebox.showerror("无法解析导入文件", f"{path.name}\n\n{exc}", parent=self.root)
            return

        self.current_parsed_import = parsed
        self.current_import_path = path.resolve()
        self.last_import_dir = path.resolve().parent

        if parsed.mode == "grouped":
            codes = list(parsed.grouped.keys())
            for c in codes:
                if c not in self.import_target_codes:
                    self.import_target_codes.append(c)
            self._rebuild_import_target_listbox(selected=codes)
            mode_txt = f"按语言分组格式：自动分发到 {len(codes)} 个语言（{', '.join(codes[:8])}{'…' if len(codes) > 8 else ''}）"
        else:
            inferred = infer_lang_from_filename(path.name, list_lang_codes(self.lang_dir)) or self.edit_lang
            targets = [inferred] if is_valid_lang_code(inferred) else ["en_us"]
            self.import_target_codes = list(dict.fromkeys(self.import_target_codes + targets))
            self._rebuild_import_target_listbox(selected=targets)
            mode_txt = f"扁平单语言格式：目标语言预选 {targets[0]}（可点击上方列表多选更改）"

        warn_txt = ("\n注意：" + "；".join(parsed.warnings[:3])) if parsed.warnings else ""
        total_entries = sum(len(v) for v in parsed.grouped.values()) if parsed.mode == "grouped" else len(parsed.flat)
        self.import_parse_info_var.set(f"{path.name} · {mode_txt} · 共 {total_entries} 个键值{warn_txt}")
        self.refresh_import_preview()
        self.set_status(f"已载入导入文件：{path.name}")

    def refresh_import_preview(self) -> None:
        if not hasattr(self, "import_tree"):
            return
        self.import_tree.delete(*self.import_tree.get_children())
        parsed = self.current_parsed_import
        if parsed is None:
            self.import_summary_var.set("尚未成功载入翻译 JSON 文件。请选择文件后自动预览，再确认写入。")
            self.apply_import_btn.state(["disabled"])
            return

        flat_targets = self._selected_import_targets()
        if parsed.mode == "flat" and not flat_targets:
            self.import_summary_var.set("扁平 JSON 尚未选择目标语言：请在上方列表勾选至少一个目标语言。")
            self.apply_import_btn.state(["disabled"])
            return

        try:
            plans = build_import_plans(
                parsed,
                flat_targets,
                self.lang_dir,
                self.lang_formats.get(self.ref_lang, FileFormat()),
                ignore_empty=self.ignore_empty_var.get(),
                only_missing=self.only_missing_var.get(),
            )
        except Exception as exc:  # noqa: BLE001
            self.import_summary_var.set(f"预览失败：{exc}")
            self.apply_import_btn.state(["disabled"])
            return

        actionable = [p for p in plans if p.change_count > 0 or (not p.exists and p.merged)]
        summary_lines: list[str] = []
        shown = 0
        total_rows = 0
        for p in plans:
            summary_lines.append(
                f"{p.code}.json{'(新建)' if not p.exists else ''}：新增 {p.added} / 覆盖 {p.overwritten} / 无变化 {p.unchanged} / 跳过 {p.skipped}"
            )
            total_rows += len(p.rows)
            for r in p.rows:
                if shown >= self.PREVIEW_CAP:
                    break
                tag = r.action if r.action in ("新增", "覆盖") else ("无变化" if r.action == "无变化" else "跳过")
                self.import_tree.insert(
                    "",
                    "end",
                    values=(p.code, r.action, r.key, shorten(r.new_value, 70), shorten(r.old_value if r.old_value is not None else "—", 55)),
                    tags=(tag,),
                )
                shown += 1

        head = f"待写入文件 {len(actionable)} 个 / 总计可写入键 {sum(p.change_count for p in plans)} 个。"
        if total_rows > shown:
            head += f"（下表仅显示前 {shown} 行，实际写入全部更改）"
        self.import_summary_var.set(head + "\n" + "\n".join(summary_lines[:6]) + ("\n…" if len(summary_lines) > 6 else ""))
        if actionable:
            self.apply_import_btn.state(["!disabled"])
        else:
            self.apply_import_btn.state(["disabled"])

    def apply_import(self) -> None:
        parsed = self.current_parsed_import
        if parsed is None:
            return
        self.refresh_import_preview()
        flat_targets = self._selected_import_targets()
        fallback_fmt = self.lang_formats.get(self.ref_lang, FileFormat())
        plans = build_import_plans(
            parsed,
            flat_targets,
            self.lang_dir,
            fallback_fmt,
            ignore_empty=self.ignore_empty_var.get(),
            only_missing=self.only_missing_var.get(),
        )
        target_codes = [p.code for p in plans]
        dirty_overlap = [c for c in target_codes if self.is_lang_dirty(c)]
        if dirty_overlap:
            ans = messagebox.askyesnocancel(
                "与设置编辑页的未保存修改重叠",
                f"以下语言在“设置界面按钮语言编辑”标签页有未保存修改：\n{', '.join(dirty_overlap)}\n\n"
                "是 = 先保存这些未保存修改，再继续导入\n"
                "否 = 放弃这些未保存修改，以磁盘内容为基础导入\n"
                "取消 = 取消本次导入",
                parent=self.root,
            )
            if ans is None:
                return
            if ans is True:
                if not self._save_languages_impl(dirty_overlap)[0]:
                    return
            else:
                for c in dirty_overlap:
                    self.working[c] = copy.deepcopy(self.lang_data.get(c, {}))
            plans = build_import_plans(
                parsed,
                flat_targets,
                self.lang_dir,
                fallback_fmt,
                ignore_empty=self.ignore_empty_var.get(),
                only_missing=self.only_missing_var.get(),
            )

        actionable = [p for p in plans if p.change_count > 0 or (not p.exists and p.merged)]
        if not actionable:
            messagebox.showinfo("无需写入", "按当前选项没有需要新增或覆盖的键（可能全部为跳过或值完全相同）。", parent=self.root)
            return

        lines = [f"{p.code}.json{'（新建文件）' if not p.exists else ''}：新增 {p.added}，覆盖 {p.overwritten}，跳过 {p.skipped}" for p in actionable]
        extra_notes = [
            "空字符串：" + ("忽略不写入" if self.ignore_empty_var.get() else "正常写入"),
            "已有同名键：" + ("保留不覆盖" if self.only_missing_var.get() else "用导入值覆盖"),
        ]
        if self.import_backup_var.get():
            extra_notes.append(f"原文件将备份到：{backup_root_for(self.lang_dir, self.project_root)}")
        if self.project_root and (self.project_root / "AGENTS.md").is_file() and any(p.code != "en_us" for p in actionable):
            extra_notes.append("提示：仓库 AGENTS.md 约定发布前只改 en_us.json；本次将按你的要求写入其他语言文件。")

        confirm_text = "即将把翻译导入 bettercaustica 语言目录：\n" + str(self.lang_dir) + "\n\n" + "\n".join(lines) + "\n\n" + "\n".join(extra_notes) + "\n\n确认写入吗？"
        if not messagebox.askokcancel("确认覆盖导入", confirm_text, parent=self.root):
            return

        try:
            result_plans, backup_dir = execute_import_plans(
                parsed,
                flat_targets,
                self.lang_dir,
                fallback_fmt,
                ignore_empty=self.ignore_empty_var.get(),
                only_missing=self.only_missing_var.get(),
                backup=self.import_backup_var.get(),
                project_root=self.project_root,
            )
        except Exception as exc:  # noqa: BLE001
            messagebox.showerror("导入写入失败", str(exc), parent=self.root)
            return

        if backup_dir is not None:
            self.last_backup_dir = backup_dir
            self.open_backup_btn.state(["!disabled"])

        # Reload every target language from disk into Tab 1's working buffer.
        touched = {p.code for p in result_plans}
        self._load_disk_languages()
        for c in touched:
            if c in self.lang_data:
                self.working[c] = copy.deepcopy(self.lang_data[c])
            else:
                self.working.setdefault(c, {})
        self._rebuild_model()
        self._populate_lang_combos()
        self._rebuild_nav_tree()
        self._apply_filter_mode()
        self.update_dirty_label()
        self.refresh_export_target_list(select_all_initial=False)

        self.import_target_codes = list(dict.fromkeys(list(self.import_target_codes) + list_lang_codes(self.lang_dir)))
        sel = self._selected_import_targets()
        self._rebuild_import_target_listbox(selected=sel)
        self._refresh_largest_banners()
        self.refresh_import_preview()

        total_add = sum(p.added for p in actionable)
        total_ov = sum(p.overwritten for p in actionable)
        done_msg = f"已导入并写入 {len(actionable)} 个语言文件：新增 {total_add} 键，覆盖 {total_ov} 键。\n"
        if backup_dir is not None:
            done_msg += f"原文件备份位于：{backup_dir}\n"
        done_msg += "下方预览已刷新（刚写入的键现在显示为“无变化”）。"
        self.set_status(f"导入完成：{', '.join(p.code for p in actionable)}（新增 {total_add}，覆盖 {total_ov}）")
        messagebox.showinfo("导入完成", done_msg, parent=self.root)


# ---------------------------------------------------------------------------
# Self-tests (never write to the repository's real language files)
# ---------------------------------------------------------------------------


def run_self_test(lang_dir: Path | None = None, project_root: Path | None = None) -> None:
    import hashlib

    real_lang_dir = (lang_dir or find_default_lang_dir()).resolve()
    root = project_root or detect_project_root(real_lang_dir)
    assert real_lang_dir.is_dir(), f"语言目录不存在: {real_lang_dir}"

    before_hashes = {
        p.name: hashlib.sha256(p.read_bytes()).hexdigest()
        for p in real_lang_dir.glob("*.json")
    }

    real_codes = list_lang_codes(real_lang_dir)
    assert real_codes, "没有找到任何语言 JSON"
    for code in real_codes:
        raw = (real_lang_dir / f"{code}.json").read_bytes()
        data, fmt = read_lang_file(real_lang_dir / f"{code}.json")
        assert fmt.dumps(data) == raw, f"{code} 格式往返不一致"

    catalog = parse_settings_catalog(root)
    if catalog is not None:
        assert len(catalog.sections) == 3, f"Section 数量异常: {len(catalog.sections)}"
        assert len(catalog.pages) >= 10, f"Page 数量异常: {len(catalog.pages)}"
        assert len(catalog.options) >= 150, f"Option 解析过少: {len(catalog.options)}"

    with tempfile.TemporaryDirectory(prefix="bc_lang_editor_test_") as tmp:
        tmp_path = Path(tmp)
        tlang = tmp_path / "lang"
        tlang.mkdir()
        for code in real_codes:
            shutil.copy2(real_lang_dir / f"{code}.json", tlang / f"{code}.json")

        loaded = {}
        formats = {}
        for code in real_codes:
            loaded[code], formats[code] = read_lang_file(tlang / f"{code}.json")
        known = list(dict.fromkeys(k for d in loaded.values() for k in d))
        nodes, order, key_to_node, placed = build_navigation(catalog, known)
        assert set(placed) == set(known), f"导航未覆盖全部键: 缺少 {len(set(known) - set(placed))} 个"
        assert set(order) == set(nodes.keys())

        # Every key in known must appear in a rendered block of exactly one primary owner node or catch-all.
        rendered_block_keys: set[str] = set()
        for n in nodes.values():
            for b in n.blocks:
                if b[0] == "key":
                    rendered_block_keys.add(b[1])
                elif b[0] == "page_button":
                    rendered_block_keys.add(b[1].title_key)
                elif b[0] == "option":
                    _, opt, vkeys = b
                    rendered_block_keys.add(opt.name_key)
                    rendered_block_keys.add(opt.tooltip_key)
                    rendered_block_keys.update(vkeys)
                elif b[0] == "group" and b[1]:
                    rendered_block_keys.add(b[1])
        missing_render = set(known) - rendered_block_keys
        assert not missing_render, f"有 {len(missing_render)} 个键不会在任何列表或卡片中出现: {sorted(missing_render)[:5]}"

        if catalog is not None and "en_us" in loaded:
            en = loaded["en_us"]
            option_names = {o.name_key for o in catalog.options}
            option_tips = {o.tooltip_key for o in catalog.options}
            for opt in catalog.options:
                assert opt.name_key.startswith("caustica."), opt.name_key
                assert opt.tooltip_key == opt.name_key + ".tooltip"
            if "caustica.options.rt.exposureMode" in en:
                exposure = next(o for o in catalog.options if o.name_key == "caustica.options.rt.exposureMode")
                vks = resolve_option_value_keys(exposure, known, option_names, option_tips)
                assert "caustica.options.rt.exposureMode.auto" in vks
                assert "caustica.options.rt.exposureMode.manual" in vks
            if "caustica.options.rt.debugView" in en:
                dbg = next(o for o in catalog.options if o.name_key == "caustica.options.rt.debugView")
                vks = resolve_option_value_keys(dbg, known, option_names, option_tips)
                assert "caustica.options.rt.debugView.0" in vks and "caustica.options.rt.debugView.14" in vks
                assert "caustica.options.rt.debugView.tooltip" not in vks

        largest = find_largest_lang_file(tlang)
        assert largest is not None
        sizes = {p.name: p.stat().st_size for p in tlang.glob("*.json")}
        assert sizes[largest.name] == max(sizes.values()), "最大语言文件推荐错误"

        ref_code = "en_us" if "en_us" in loaded else largest.stem.lower()
        ref_data = loaded[ref_code]
        other_codes = [c for c in real_codes if c != ref_code]
        assert other_codes, "至少需要一个非基准语言用于缺失测试"

        missing_by_lang: dict[str, list[str]] = {
            c: compute_missing_keys(ref_data, loaded[c], "基准文件全部键", set()) for c in other_codes
        }
        if sum(len(v) for v in missing_by_lang.values()) == 0:
            target_c = other_codes[0]
            probe_key = next(k for k in ref_data if isinstance(ref_data[k], str))
            loaded[target_c].pop(probe_key, None)
            write_lang_file_atomic(tlang / f"{target_c}.json", loaded[target_c], formats[target_c])
            missing_by_lang[target_c] = [probe_key]

        # 1. Grouped prefill export -> translate -> overwrite import into temp lang dir only.
        payload = build_export_payload(missing_by_lang, ref_data, prefill=True, flat=False)
        pack_path = tmp_path / "merged_pack.json"
        pack_path.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
        parsed = parse_import_file(pack_path)
        assert parsed.mode == "grouped"

        target_codes_test = list(parsed.grouped.keys())[:2]
        chosen_key = next(
            (k for k in parsed.grouped[target_codes_test[0]]),
            next(iter(ref_data)),
        )
        for c in target_codes_test:
            parsed.grouped[c][chosen_key] = f"[测试译文]{c}·中文abc%1$s"

        original_bytes_before = {c: (tlang / f"{c}.json").read_bytes() for c in target_codes_test}
        fallback_fmt = formats.get(ref_code, FileFormat())
        result_plans, bdir = execute_import_plans(
            parsed, [], tlang, fallback_fmt, ignore_empty=True, only_missing=False, backup=True, project_root=None
        )
        assert bdir is not None and bdir.is_dir(), "备份目录未创建"
        for c in target_codes_test:
            after_disk, after_fmt = read_lang_file(tlang / f"{c}.json")
            assert after_disk[chosen_key] == f"[测试译文]{c}·中文abc%1$s"
            assert after_fmt == formats[c], f"{c} 文件缩进/换行格式被改变"
            bak = (bdir / f"{c}.json").read_bytes()
            assert bak == original_bytes_before[c], f"{c} 备份内容不等于覆盖前内容"

        # 2. ignore_empty + only_missing idempotence (no actual changes -> no backup dir and no mtime bump).
        re_parsed = parse_import_file(pack_path)
        for c in list(re_parsed.grouped)[:1]:
            for k in list(re_parsed.grouped[c])[:2]:
                re_parsed.grouped[c][k] = ""
        mtime_before = {p.name: p.stat().st_mtime_ns for p in tlang.glob("*.json")}
        _, bdir2 = execute_import_plans(
            re_parsed, [], tlang, fallback_fmt, ignore_empty=True, only_missing=True, backup=True, project_root=None
        )
        assert bdir2 is None, "全部被忽略时不应创建备份或重写文件"
        assert all(p.stat().st_mtime_ns == mtime_before[p.name] for p in tlang.glob("*.json"))

        # 3. Flat import with filename inference, overwrite and add.
        flat_target = other_codes[-1]
        flat_obj = {chosen_key: "扁平覆盖文本", "brand.new.key.test": "新键"}
        flat_path = tmp_path / f"{flat_target}_translated.json"
        flat_path.write_text(json.dumps(flat_obj, ensure_ascii=False), encoding="utf-8")
        fparsed = parse_import_file(flat_path)
        assert fparsed.mode == "flat"
        assert infer_lang_from_filename(flat_path.name, real_codes) == flat_target
        flat_plans = build_import_plans(fparsed, [flat_target], tlang, fallback_fmt, ignore_empty=False, only_missing=False)
        assert flat_plans[0].added + flat_plans[0].overwritten >= 1
        execute_import_plans(fparsed, [flat_target], tlang, fallback_fmt, ignore_empty=False, only_missing=False, backup=False, project_root=None)
        final_flat_disk, _ = read_lang_file(tlang / f"{flat_target}.json")
        assert final_flat_disk[chosen_key] == "扁平覆盖文本"
        assert final_flat_disk["brand.new.key.test"] == "新键"

        # 4. New language creation + path traversal rejection + blank-only skip guard.
        nparsed = parse_import_object({"zh_test": {chosen_key: "全新语言条目"}})
        execute_import_plans(nparsed, [], tlang, fallback_fmt, ignore_empty=True, only_missing=False, backup=True, project_root=None)
        assert (tlang / "zh_test.json").is_file()
        ndata, _ = read_lang_file(tlang / "zh_test.json")
        assert ndata[chosen_key] == "全新语言条目"

        bad_rejected = False
        try:
            parse_import_object({"../evil": {"a": "b"}})
        except ValueError:
            bad_rejected = True
        assert bad_rejected, "路径穿越语言代码未被拒绝"

        blank_parsed = parse_import_object({"only.blank.key.xyz": ""})
        execute_import_plans(blank_parsed, ["fr_test"], tlang, fallback_fmt, ignore_empty=True, only_missing=False, backup=False, project_root=None)
        assert not (tlang / "fr_test.json").exists(), "全空值不应创建空的新语言文件"

    # Minecraft § formatting parsing, stripping and layout tests.
    sample = "性能影响：§c非常高§f\n每帧采样数"
    runs_s, warns_s = parse_mc_runs(sample, "#ffffff")
    assert not warns_s, f"Unexpected § warnings: {warns_s}"
    colored_texts = [(r.text, r.style.color) for r in runs_s]
    assert ("非常高", "#ff5555") in colored_texts, colored_texts
    assert strip_mc_formatting(sample) == "性能影响：非常高\n每帧采样数"
    r2, w2 = parse_mc_runs("§l§a加粗绿§r普通")
    assert not w2 and r2[0].style.bold and r2[0].style.color == "#55ff55" and r2[-1].style.color == "#ffffff" and not r2[-1].style.bold
    r3, w3 = parse_mc_runs("§x§f§f§0§0§0§0红")
    assert not w3 and r3[0].style.color == "#ff0000", r3
    r4, w4 = parse_mc_runs("错误码§z测试§")
    assert w4 and "§z" in strip_mc_formatting("错误码§z测试§"), (w4, strip_mc_formatting("错误码§z测试§"))
    # Styles carry across real newlines until §r (vanilla behavior).
    lines_lay = layout_mc_lines("§c第一行\n第二行", 200, 10, lambda s, st: len(s) * 10, "#ffffff")
    assert len(lines_lay) == 2 and lines_lay[1] and lines_lay[1][0].style.color == "#ff5555"
    assert strip_mc_formatting("性能影响：§c非常高§f") == "性能影响：非常高"

    # HistoryStacks coalescing, branching and redo tests.
    h = HistoryStacks(max_entries=10, coalesce_seconds=0.9)
    s0 = {"k": ""}
    cur = dict(s0)
    cur["k"] = "a"
    h.record(dict(s0), cur, coalesce_key="entry:k", now=100.0)
    c1 = dict(cur); cur["k"] = "ab"
    h.record(c1, cur, coalesce_key="entry:k", now=100.3)
    c2 = dict(cur); cur["k"] = "abc"
    h.record(c2, cur, coalesce_key="entry:k", now=100.6)
    assert len(h.undo_stack) == 1, "Typing burst did not coalesce into one undo step"
    prev = h.undo(cur)
    assert prev == {"k": ""}, f"Coalesced undo should restore start of burst, got {prev}"
    cur = prev
    assert not h.can_undo and h.can_redo
    rback = h.redo(cur)
    assert rback == {"k": "abc"}, f"Coalesced redo failed: {rback}"
    cur = rback
    # Discrete action breaks coalescing.
    c3 = dict(cur); cur["k"] = "abc!"
    h.record(c3, cur, coalesce_key=None, now=101.0)
    assert len(h.undo_stack) == 2 and not h.can_redo, "New edit after undo should clear redo stack"
    # Expired coalesce window creates new step.
    c4 = dict(cur); cur["k"] = "abc!def"
    h.record(c4, cur, coalesce_key="entry:k", now=102.5)
    assert len(h.undo_stack) == 3
    # Switching key breaks coalesce.
    c4_copy = dict(cur)
    c5 = {**cur, "k2": "x"}
    h.record(c4_copy, c5, coalesce_key="entry:k2", now=102.6)
    assert len(h.undo_stack) == 4

    after_hashes = {
        p.name: hashlib.sha256(p.read_bytes()).hexdigest()
        for p in real_lang_dir.glob("*.json")
    }
    assert before_hashes == after_hashes, "自检测试意外修改了真实语言目录中的文件！"
    print(
        f"[OK] lang_editor self-test passed: undo/redo history, § codes, format roundtrip ({len(real_codes)} files), "
        f"catalog options={len(catalog.options) if catalog else 0}, full key coverage, grouped/flat export-import, "
        "backup & byte format preservation, path safety. Real language directory untouched."
    )


# ---------------------------------------------------------------------------
# Entry point
# ---------------------------------------------------------------------------


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="bettercaustica 设置界面语言与缺失键编辑工具（单文件）")
    parser.add_argument("--lang-dir", help="语言 JSON 所在目录（默认自动查找 src/main/resources/assets/bettercaustica/lang）")
    parser.add_argument("--project", help="bettercaustica 仓库根目录（用于读取设置界面 Java 目录与备份目录）")
    parser.add_argument("--lang", help="初始编辑的语言代码，如 zh_cn（默认有 zh_cn 则用 zh_cn）")
    parser.add_argument("--ref", help="初始参考对照语言代码，如 en_us")
    parser.add_argument("--self-test", action="store_true", help="在系统临时目录副本上运行自检（不修改仓库文件）后退出")
    args = parser.parse_args(argv)

    lang_dir = find_default_lang_dir(args.lang_dir)
    project_root = Path(args.project).expanduser().resolve() if args.project else detect_project_root(lang_dir)
    if project_root is None:
        project_root = detect_project_root(Path(__file__).resolve().parent)

    if args.self_test:
        run_self_test(lang_dir, project_root)
        return 0

    if sys.platform.startswith("win"):
        try:
            import ctypes

            ctypes.windll.shcore.SetProcessDpiAwareness(1)
        except Exception:
            pass

    root = tk.Tk()
    LangEditorApp(root, lang_dir=lang_dir, project_root=project_root, initial_lang=args.lang, initial_ref=args.ref)
    root.mainloop()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
