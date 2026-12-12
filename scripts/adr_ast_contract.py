#!/usr/bin/env python3
"""
Tit-for-Tat Bidirectional ADR <-> AST Contract & Parity Engine.

Makes Accepted ADRs executable AST contracts across Java, JS/HTML, and Python:
  - Layer 1 (Bidirectional Symbol & Signature Parity):
      * Docs -> AST: verifies backticked `Class#method`, `Class#method(...)`, `Outer.Inner`,
        and explicit repo file paths in normative ADR sections (`## Decision`,
        `## Invariants & Prohibitions`) against the AST index and live files.
      * AST -> Docs: verifies that edits to ADR-governed files do not delete, rename, or
        break signatures of symbols required by their governing Accepted ADRs without
        reconciling the ADR.
  - Layer 2 (Executable `adr-contract` Blocks):
      * Strict, fail-closed (`S-004`) stdlib YAML-subset parser for fenced ```adr-contract
        blocks supporting `require` (`symbol`, `fields`, `callers_only`, `test_binding`)
        and `forbid` (`import`, `call`, `pattern`/`selector`).
      * Whole-file & AST-graph evaluation (not `+`-line regex) with explicit
        `adr-prohibit-ok(<ADR-ID>)` waiver enforcement.
  - Layer 3 (Overlay / CoW & CLI Integration):
      * Evaluates combined CoW overlays (`overlay_files`) in `< 50 ms` for `repo_ast_project`,
        `repo_ast_audit`, `mcp_server.py`, `agent-gate.py`, `pre_commit.py`, and CI.

Stdlib only (Python 3.12+). Zero external dependencies (`corpus-atlas-ADR-004`).
Governed by: `ADR-115`, `ADR-094`, `ADR-000`, `corpus-atlas-ADR-004`, `S-004`.
"""
from __future__ import annotations

import argparse
import ast as py_ast
import fnmatch
import io
import json
import os
import pathlib
import re
import sqlite3
import subprocess
import sys
import time
import tokenize
from typing import Any

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent

ADR_GLOB_PATTERNS: tuple[str, ...] = (
    "docs/adr/*.md",
    "resource/*/docs/adr/*.md",
    "api/*/docs/adr/*.md",
    "platforms/*/docs/adr/*.md",
    "plugins/*/docs/adr/*.md",
    "helpers/*/docs/adr/*.md",
    "corpus-atlas/docs/adr/*.md",
    "media-atlas/docs/adr/*.md",
)

_ADR_FILENAME_ID_RE = re.compile(r"^((?:[A-Za-z0-9_-]+-)?ADR-\d+)\b", re.IGNORECASE)
_ADR_STATUS_RE = re.compile(r"^\s*(?:[-*]\s+)?\*\*Status:\*\*\s*(.+?)\s*$", re.IGNORECASE | re.MULTILINE)
_INLINE_GOV_ADR_RE = re.compile(r"@(?:governedBy|trace)\s+((?:[A-Za-z0-9_-]+-)?ADR-\d+)\b", re.IGNORECASE)
_FENCED_CONTRACT_RE = re.compile(r"```adr-contract[ \t]*\r?\n(.*?)\r?\n```", re.DOTALL)
_BACKTICK_SPAN_RE = re.compile(r"`([^`\r\n]{2,140})`")

# Java AST extraction regexes (applied after comment/string stripping)
_JAVA_PKG_RE = re.compile(r"^\s*package\s+([A-Za-z_][A-Za-z0-9_.]*)\s*;", re.MULTILINE)
_JAVA_IMPORT_RE = re.compile(r"^\s*import\s+(?:static\s+)?([A-Za-z_][A-Za-z0-9_.*]*)\s*;", re.MULTILINE)
_JAVA_TYPE_RE = re.compile(
    r"\b(?:public|protected|private|static|final|abstract|sealed|non-sealed|strictfp|\s)+"
    r"(class|interface|record|enum)\s+([A-Z][A-Za-z0-9_]*)\b"
)
_JAVA_RECORD_RE = re.compile(
    r"\brecord\s+([A-Z][A-Za-z0-9_]*)\s*(?:<[^>{;]+>)?\s*\(([^)]*)\)",
    re.DOTALL,
)
_JAVA_METHOD_RE = re.compile(
    r"(?:^|[;{}])\s*(?:@[A-Za-z0-9_$.]+(?:\([^)]*\))?\s*)*"
    r"(?:(?:public|protected|private|static|final|abstract|default|synchronized|native|strictfp)\s+)*"
    r"(?:<[^>{;]+>\s+)?"
    r"([A-Za-z_][A-Za-z0-9_$.<>, ?\[\]]*?)\s+"
    r"([a-zA-Z_][A-Za-z0-9_]*)\s*\(([^)]*)\)\s*(?:throws\s+[^{;]+)?\s*(?:\{|;)",
    re.MULTILINE,
)
_JAVA_FIELD_RE = re.compile(
    r"^\s*(?:(?:public|protected|private|static|final|volatile|transient)\s+)+"
    r"[A-Za-z_][A-Za-z0-9_$.<>, ?\[\]]*\s+([a-zA-Z_][A-Za-z0-9_]*)\s*(?:=|;)",
    re.MULTILINE,
)
_JAVA_CONTROL_KEYWORDS = frozenset({
    "if", "for", "while", "switch", "catch", "try", "else", "do", "return", "new", "throw", "assert", "synchronized",
})

# JS / HTML extraction regexes
_JS_FUNC_RE = re.compile(
    r"\b(?:async\s+)?function\s+([A-Za-z_$][A-Za-z0-9_$]*)\s*\(([^)]*)\)"
    r"|\b(?:const|let|var)\s+([A-Za-z_$][A-Za-z0-9_$]*)\s*=\s*(?:async\s*)?\(([^)]*)\)\s*=>",
    re.MULTILINE,
)
_HTML_ID_RE = re.compile(r"""\bid\s*=\s*["']([^"']+)["']""", re.IGNORECASE)

# Cache: (root_str) -> (timestamp_ns_sig, parsed_adrs)
_ADR_CACHE: dict[str, tuple[tuple[tuple[str, int], ...], list[dict[str, Any]]]] = {}
_JAVA_SURFACE_CACHE: dict[tuple[str, int], dict[str, Any]] = {}


def _norm_path(p: str) -> str:
    return str(p or "").replace("\\", "/").lstrip("/")


def _match_glob(rel_path: str, glob_pat: str) -> bool:
    norm_p = _norm_path(rel_path)
    norm_g = _norm_path(glob_pat).strip()
    if not norm_p or not norm_g:
        return False
    if norm_g.endswith("/**"):
        prefix = norm_g[:-3].rstrip("/") + "/"
        if norm_p.startswith(prefix):
            return True
    if "**/" in norm_g:
        regex = re.escape(norm_g).replace(r"\*\*/", "(?:.+/)?").replace(r"\*", "[^/]*").replace(r"\?", "[^/]")
        return bool(re.fullmatch(regex, norm_p))
    return fnmatch.fnmatch(norm_p, norm_g)


def _is_test_path(rel_path: str) -> bool:
    norm = _norm_path(rel_path)
    return (
        "/src/test/" in f"/{norm}"
        or "/tests/" in f"/{norm}"
        or norm.endswith("Test.java")
        or norm.startswith("scripts/tests/")
    )


def _is_adr_path(rel_path: str) -> bool:
    norm = _norm_path(rel_path)
    return norm.startswith("docs/adr/") or "/docs/adr/" in f"/{norm}"


def _strip_c_style_comments_and_strings(text: str, strip_strings: bool = True) -> str:
    """Strips //, /* */ comments and optionally '...' / "..." literals while preserving line numbers."""
    out: list[str] = []
    i = 0
    n = len(text)
    in_line_comment = False
    in_block_comment = False
    in_str: str | None = None
    while i < n:
        ch = text[i]
        nxt = text[i + 1] if i + 1 < n else ""
        if in_line_comment:
            if ch == "\n":
                in_line_comment = False
                out.append("\n")
            else:
                out.append(" ")
            i += 1
            continue
        if in_block_comment:
            if ch == "*" and nxt == "/":
                in_block_comment = False
                out.append("  ")
                i += 2
            else:
                out.append("\n" if ch == "\n" else " ")
                i += 1
            continue
        if in_str is not None:
            if ch == "\\" and i + 1 < n:
                out.append("  " if strip_strings else ch + nxt)
                i += 2
                continue
            if ch == in_str:
                in_str = None
                out.append(ch if not strip_strings else " ")
                i += 1
                continue
            out.append("\n" if ch == "\n" else (" " if strip_strings else ch))
            i += 1
            continue
        if ch == "/" and nxt == "/":
            in_line_comment = True
            out.append("  ")
            i += 2
            continue
        if ch == "/" and nxt == "*":
            in_block_comment = True
            out.append("  ")
            i += 2
            continue
        if ch in ('"', "'"):
            in_str = ch
            out.append(" " if strip_strings else ch)
            i += 1
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def _strip_html_comments(text: str) -> str:
    def _repl(m: re.Match[str]) -> str:
        return re.sub(r"[^\n]", " ", m.group(0))

    return re.sub(r"<!--.*?-->", _repl, text, flags=re.DOTALL)


def _has_explicit_waiver(line: str, adr_id: str) -> bool:
    """Requires explicit `adr-prohibit-ok(<ADR-ID>)` waiver; bare `adr-prohibit-ok` is rejected."""
    low = (line or "").lower()
    if "adr-prohibit-ok" not in low:
        return False
    m = re.search(r"adr-prohibit-ok\s*\(\s*([a-z0-9_-]+)\s*\)", low)
    if not m:
        return False
    return m.group(1).strip() == adr_id.lower()


# ---------------------------------------------------------------------------
# Strict, Fail-Closed Stdlib YAML-Subset Parser for ```adr-contract blocks
# ---------------------------------------------------------------------------

class ContractParseError(ValueError):
    """Raised when an `adr-contract` block is malformed (fail-closed per S-004)."""


def _parse_yaml_scalar(raw: str) -> Any:
    s = raw.strip()
    if not s:
        return ""
    if (s.startswith('"') and s.endswith('"')) or (s.startswith("'") and s.endswith("'")):
        if len(s) >= 2:
            return s[1:-1]
    if s.startswith("[") and s.endswith("]"):
        inner = s[1:-1].strip()
        if not inner:
            return []
        items: list[Any] = []
        cur: list[str] = []
        quote: str | None = None
        for ch in inner:
            if quote is not None:
                cur.append(ch)
                if ch == quote:
                    quote = None
            elif ch in ('"', "'"):
                quote = ch
                cur.append(ch)
            elif ch == ",":
                items.append(_parse_yaml_scalar("".join(cur)))
                cur = []
            else:
                cur.append(ch)
        if cur:
            items.append(_parse_yaml_scalar("".join(cur)))
        return items
    low = s.lower()
    if low == "true":
        return True
    if low == "false":
        return False
    if re.fullmatch(r"-?\d+", s):
        return int(s)
    return s


def _strip_yaml_inline_comment(line: str) -> str:
    quote: str | None = None
    for i, ch in enumerate(line):
        if quote is not None:
            if ch == quote:
                quote = None
        elif ch in ('"', "'"):
            quote = ch
        elif ch == "#" and (i == 0 or line[i - 1].isspace()):
            return line[:i].rstrip()
    return line.rstrip()


def parse_adr_contract_yaml(raw_yaml: str) -> dict[str, Any]:
    """
    Parses the structured YAML subset used inside ```adr-contract blocks.
    Supports nested dicts, lists of scalars, lists of dicts, and inline `[a, b]` arrays.
    Fail-closed: raises ContractParseError on syntax errors or unknown top-level keys.
    """
    lines: list[tuple[int, int, str]] = []
    for idx, raw_ln in enumerate(raw_yaml.splitlines(), 1):
        cleaned = _strip_yaml_inline_comment(raw_ln)
        if not cleaned.strip():
            continue
        if "\t" in cleaned[: len(cleaned) - len(cleaned.lstrip(" \t"))]:
            raise ContractParseError(f"Line {idx}: tabs are not allowed in adr-contract indentation")
        indent = len(cleaned) - len(cleaned.lstrip(" "))
        lines.append((idx, indent, cleaned.strip()))

    if not lines:
        raise ContractParseError("Empty adr-contract block")

    def _parse_block(pos: int, base_indent: int) -> tuple[Any, int]:
        if pos >= len(lines):
            return {}, pos
        _, first_ind, first_txt = lines[pos]
        if first_txt.startswith("- "):
            return _parse_list(pos, first_ind)
        return _parse_dict(pos, first_ind)

    def _parse_list(pos: int, list_indent: int) -> tuple[list[Any], int]:
        out: list[Any] = []
        while pos < len(lines):
            ln_no, ind, txt = lines[pos]
            if ind < list_indent:
                break
            if ind > list_indent:
                raise ContractParseError(f"Line {ln_no}: unexpected indentation inside list")
            if not txt.startswith("- "):
                break
            rest = txt[2:].strip()
            pos += 1
            if not rest:
                if pos < len(lines) and lines[pos][1] > list_indent:
                    val, pos = _parse_block(pos, lines[pos][1])
                    out.append(val)
                else:
                    out.append(None)
                continue
            # Check if `- key: value` (dict item inside list)
            m_kv = re.match(r"^([A-Za-z_][A-Za-z0-9_-]*)\s*:(.*)$", rest)
            if m_kv and not rest.startswith(('"', "'")):
                item_dict: dict[str, Any] = {}
                k = m_kv.group(1)
                v_raw = m_kv.group(2).strip()
                if v_raw:
                    item_dict[k] = _parse_yaml_scalar(v_raw)
                elif pos < len(lines) and lines[pos][1] > list_indent:
                    val, pos = _parse_block(pos, lines[pos][1])
                    item_dict[k] = val
                else:
                    item_dict[k] = None
                # Consume additional keys belonging to this list-item dict
                item_indent = list_indent + 2
                while pos < len(lines) and lines[pos][1] >= item_indent:
                    sub_ln, sub_ind, sub_txt = lines[pos]
                    if sub_ind > item_indent:
                        raise ContractParseError(f"Line {sub_ln}: unexpected indentation in list-item mapping")
                    m_sub = re.match(r"^([A-Za-z_][A-Za-z0-9_-]*)\s*:(.*)$", sub_txt)
                    if not m_sub:
                        raise ContractParseError(f"Line {sub_ln}: expected 'key: value', got {sub_txt!r}")
                    sk = m_sub.group(1)
                    sv_raw = m_sub.group(2).strip()
                    pos += 1
                    if sv_raw:
                        item_dict[sk] = _parse_yaml_scalar(sv_raw)
                    elif pos < len(lines) and lines[pos][1] > sub_ind:
                        sval, pos = _parse_block(pos, lines[pos][1])
                        item_dict[sk] = sval
                    else:
                        item_dict[sk] = None
                out.append(item_dict)
            else:
                out.append(_parse_yaml_scalar(rest))
        return out, pos

    def _parse_dict(pos: int, dict_indent: int) -> tuple[dict[str, Any], int]:
        out: dict[str, Any] = {}
        while pos < len(lines):
            ln_no, ind, txt = lines[pos]
            if ind < dict_indent:
                break
            if ind > dict_indent:
                raise ContractParseError(f"Line {ln_no}: unexpected indentation inside mapping")
            if txt.startswith("- "):
                break
            m_kv = re.match(r"^([A-Za-z_][A-Za-z0-9_-]*)\s*:(.*)$", txt)
            if not m_kv:
                raise ContractParseError(f"Line {ln_no}: expected 'key: value', got {txt!r}")
            k = m_kv.group(1)
            v_raw = m_kv.group(2).strip()
            pos += 1
            if v_raw:
                out[k] = _parse_yaml_scalar(v_raw)
            elif pos < len(lines) and lines[pos][1] > dict_indent:
                val, pos = _parse_block(pos, lines[pos][1])
                out[k] = val
            else:
                out[k] = None
        return out, pos

    parsed, next_pos = _parse_block(0, lines[0][1])
    if next_pos < len(lines):
        raise ContractParseError(f"Line {lines[next_pos][0]}: trailing unparsed content")
    if not isinstance(parsed, dict):
        raise ContractParseError("adr-contract root must be a YAML mapping")

    allowed_top = {"contract_version", "scope", "strict_parity", "require", "forbid"}
    unknown = set(parsed.keys()) - allowed_top
    if unknown:
        raise ContractParseError(f"Unknown top-level adr-contract key(s): {', '.join(sorted(unknown))}")
    if "contract_version" in parsed and parsed["contract_version"] != 1:
        raise ContractParseError(f"Unsupported contract_version: {parsed['contract_version']!r} (expected 1)")
    return parsed


# ---------------------------------------------------------------------------
# AST Surface Extraction (Java, JS/HTML, Python)
# ---------------------------------------------------------------------------

def _split_top_level_commas(raw: str) -> list[str]:
    parts: list[str] = []
    cur: list[str] = []
    depth = 0
    for ch in raw:
        if ch in "<([":
            depth += 1
            cur.append(ch)
        elif ch in ">)]":
            depth = max(0, depth - 1)
            cur.append(ch)
        elif ch == "," and depth == 0:
            tok = "".join(cur).strip()
            if tok:
                parts.append(tok)
            cur = []
        else:
            cur.append(ch)
    tok = "".join(cur).strip()
    if tok:
        parts.append(tok)
    return parts


def _normalize_java_type(raw_type: str) -> str:
    t = re.sub(r"@\w+(?:\([^)]*\))?\s*", "", str(raw_type or "")).strip()
    t = re.sub(r"\bfinal\s+", "", t)
    t = re.sub(r"\s+", " ", t).strip()
    t = t.replace(" <", "<").replace("< ", "<").replace(" >", ">").replace(" ,", ",").replace(", ", ",")
    return t


def _extract_param_types(params_str: str) -> list[str]:
    raw = (params_str or "").strip()
    if not raw:
        return []
    out: list[str] = []
    for p in _split_top_level_commas(raw):
        p_clean = re.sub(r"@\w+(?:\([^)]*\))?\s*", "", p).strip()
        p_clean = re.sub(r"\bfinal\s+", "", p_clean).strip()
        if not p_clean:
            continue
        # Remove trailing parameter variable name if present
        tokens = p_clean.rsplit(" ", 1)
        if len(tokens) == 2 and re.fullmatch(r"[A-Za-z_$][A-Za-z0-9_$]*", tokens[1]):
            out.append(_normalize_java_type(tokens[0]))
        else:
            out.append(_normalize_java_type(p_clean))
    return out


def _extract_record_component_names(params_str: str) -> list[str]:
    out: list[str] = []
    for p in _split_top_level_commas(params_str or ""):
        p_clean = re.sub(r"@\w+(?:\([^)]*\))?\s*", "", p).strip()
        tokens = p_clean.rsplit(" ", 1)
        if len(tokens) == 2 and re.fullmatch(r"[A-Za-z_$][A-Za-z0-9_$]*", tokens[1]):
            out.append(tokens[1])
    return out


def parse_java_ast_surface(text: str) -> dict[str, Any]:
    """Extracts imports, types (top-level & nested), record components, fields, and methods from Java source."""
    stripped = _strip_c_style_comments_and_strings(text, strip_strings=True)
    pkg_m = _JAVA_PKG_RE.search(stripped)
    package_name = pkg_m.group(1) if pkg_m else ""
    imports: list[str] = []
    import_lines: list[int] = []
    for m_imp in _JAVA_IMPORT_RE.finditer(stripped):
        imports.append(m_imp.group(1))
        import_lines.append(stripped.count("\n", 0, m_imp.end()) + 1)

    types: dict[str, dict[str, Any]] = {}
    type_order: list[str] = []
    for m_t in _JAVA_TYPE_RE.finditer(stripped):
        kind = m_t.group(1)
        tname = m_t.group(2)
        if tname not in types:
            types[tname] = {
                "name": tname,
                "kind": kind,
                "fields": [],
                "record_components": [],
                "methods": [],
            }
            type_order.append(tname)

    for m_r in _JAVA_RECORD_RE.finditer(stripped):
        rname = m_r.group(1)
        comps = _extract_record_component_names(m_r.group(2))
        entry = types.setdefault(rname, {"name": rname, "kind": "record", "fields": [], "record_components": [], "methods": []})
        entry["kind"] = "record"
        for c in comps:
            if c not in entry["record_components"]:
                entry["record_components"].append(c)
            if c not in entry["fields"]:
                entry["fields"].append(c)
        if rname not in type_order:
            type_order.append(rname)

    primary_type = type_order[0] if type_order else ""
    all_fields: list[str] = []
    for m_f in _JAVA_FIELD_RE.finditer(stripped):
        fname = m_f.group(1)
        if fname not in _JAVA_CONTROL_KEYWORDS and fname not in all_fields:
            all_fields.append(fname)
    if primary_type:
        for fn in all_fields:
            if fn not in types[primary_type]["fields"]:
                types[primary_type]["fields"].append(fn)

    all_methods: list[dict[str, Any]] = []
    for m_m in _JAVA_METHOD_RE.finditer(stripped):
        ret_type = _normalize_java_type(m_m.group(1))
        m_name = m_m.group(2)
        if m_name in _JAVA_CONTROL_KEYWORDS or ret_type in _JAVA_CONTROL_KEYWORDS:
            continue
        if ret_type in ("return", "throw", "new", "case", "else"):
            continue
        params = _extract_param_types(m_m.group(3))
        line_no = stripped.count("\n", 0, m_m.start()) + 1
        rec = {
            "name": m_name,
            "return_type": ret_type,
            "params": params,
            "arity": len(params),
            "line": line_no,
        }
        all_methods.append(rec)
        if primary_type:
            types[primary_type]["methods"].append(rec)

    # Also register Outer.Inner aliases
    if primary_type:
        for tname in list(type_order[1:]):
            alias = f"{primary_type}.{tname}"
            types[alias] = types[tname]

    return {
        "package": package_name,
        "imports": imports,
        "import_lines": import_lines,
        "primary_type": primary_type,
        "types": types,
        "methods": all_methods,
        "fields": all_fields,
        "stripped_code": stripped,
    }


def parse_js_html_surface(text: str) -> dict[str, Any]:
    """Extracts JS function declarations, DOM element IDs, and comment-stripped text."""
    no_html_comm = _strip_html_comments(text)
    stripped = _strip_c_style_comments_and_strings(no_html_comm, strip_strings=False)
    funcs: dict[str, dict[str, Any]] = {}
    for m in _JS_FUNC_RE.finditer(stripped):
        fname = m.group(1) or m.group(3)
        p_raw = m.group(2) if m.group(1) else m.group(4)
        if fname:
            params = [p.strip() for p in (p_raw or "").split(",") if p.strip()]
            funcs[fname] = {"name": fname, "arity": len(params)}
    dom_ids = set(_HTML_ID_RE.findall(no_html_comm))
    return {
        "functions": funcs,
        "dom_ids": dom_ids,
        "no_html_comments": no_html_comm,
        "stripped_code": stripped,
    }


def _strip_python_comments_and_strings(text: str) -> str:
    """Blanks Python comments, string literals, and f-string literal segments while preserving line numbers."""
    lines = text.splitlines(keepends=True)
    if not lines:
        return text
    offsets: list[int] = [0]
    pos = 0
    for ln in lines:
        offsets.append(pos)
        pos += len(ln)
    offsets.append(pos)
    chars = list(text)
    strip_types = {tokenize.COMMENT, tokenize.STRING}
    for attr in ("FSTRING_START", "FSTRING_MIDDLE", "FSTRING_END"):
        val = getattr(tokenize, attr, None)
        if val is not None:
            strip_types.add(val)
    try:
        for tok in tokenize.generate_tokens(io.StringIO(text).readline):
            if tok.type in strip_types:
                srow, scol = tok.start
                erow, ecol = tok.end
                if srow < len(offsets) and erow < len(offsets):
                    start_idx = offsets[srow] + scol
                    end_idx = offsets[erow] + ecol
                    for i in range(start_idx, min(end_idx, len(chars))):
                        if chars[i] not in ("\n", "\r"):
                            chars[i] = " "
    except (tokenize.TokenError, IndentationError):
        return text
    return "".join(chars)


def parse_python_ast_surface(text: str) -> dict[str, Any]:
    """Extracts Python classes, methods, top-level functions, imports (with lines), and stripped code."""
    classes: dict[str, list[str]] = {}
    functions: set[str] = set()
    imports: list[str] = []
    import_lines: list[int] = []
    import_alias_lines: list[int] = []
    stripped = _strip_python_comments_and_strings(text)
    try:
        tree = py_ast.parse(text)
    except SyntaxError:
        return {
            "classes": classes,
            "functions": functions,
            "imports": imports,
            "import_lines": import_lines,
            "import_alias_lines": import_alias_lines,
            "stripped_code": stripped,
        }
    for node in tree.body:
        if isinstance(node, (py_ast.FunctionDef, py_ast.AsyncFunctionDef)):
            functions.add(node.name)
        elif isinstance(node, py_ast.ClassDef):
            methods = [
                n.name for n in node.body
                if isinstance(n, (py_ast.FunctionDef, py_ast.AsyncFunctionDef))
            ]
            classes[node.name] = methods
        elif isinstance(node, py_ast.Import):
            for al in node.names:
                imports.append(al.name)
                import_lines.append(node.lineno)
                import_alias_lines.append(getattr(al, "lineno", None) or node.lineno)
        elif isinstance(node, py_ast.ImportFrom):
            mod = node.module or ""
            for al in node.names:
                imports.append(f"{mod}.{al.name}" if mod else al.name)
                import_lines.append(node.lineno)
                import_alias_lines.append(getattr(al, "lineno", None) or node.lineno)
    return {
        "classes": classes,
        "functions": functions,
        "imports": imports,
        "import_lines": import_lines,
        "import_alias_lines": import_alias_lines,
        "stripped_code": stripped,
    }


# ---------------------------------------------------------------------------
# ADR Discovery, Normative Reference Extraction & Contract Loading
# ---------------------------------------------------------------------------

def _extract_normative_refs(adr_text: str) -> list[dict[str, Any]]:
    """
    Extracts backticked AST references (`Class#method`, `Class#method(...)`, `Outer.Inner`,
    explicit repo paths) from `## Decision` and `## Invariants & Prohibitions` sections,
    ignoring `## Context`, `## Alternatives Considered`, `PROHIBIT-*` bullets, and fenced blocks.
    """
    refs: list[dict[str, Any]] = []
    seen: set[str] = set()
    in_fence = False
    sec_name = ""
    for line_no, raw_ln in enumerate(adr_text.splitlines(), 1):
        s_ln = raw_ln.strip()
        if s_ln.startswith("```"):
            in_fence = not in_fence
            continue
        if in_fence:
            continue
        if s_ln.startswith("## "):
            sec_name = s_ln[3:].strip().lower()
            continue
        if not ("decision" in sec_name or "invariant" in sec_name or "prohibit" in sec_name):
            continue
        # Skip prohibition bullets (they intentionally name forbidden/removed symbols)
        low_ln = s_ln.lower()
        if "prohibit-" in low_ln or "[forbid-" in low_ln or "shall not" in low_ln or "removed" in low_ln:
            continue

        for m_bt in _BACKTICK_SPAN_RE.finditer(s_ln):
            tok = m_bt.group(1).strip()
            if not tok or tok in seen:
                continue
            # 1. Explicit Class#method or Class#method(params)
            m_cm = re.fullmatch(
                r"([A-Z][A-Za-z0-9_]*(?:\.[A-Z][A-Za-z0-9_]*)?)#([a-zA-Z_][A-Za-z0-9_]*)(?:\(([^)]*)\))?",
                tok,
            )
            if m_cm:
                seen.add(tok)
                params_raw = m_cm.group(3)
                refs.append({
                    "kind": "class_method",
                    "raw": tok,
                    "class_name": m_cm.group(1),
                    "method_name": m_cm.group(2),
                    "arity": len(_split_top_level_commas(params_raw)) if params_raw is not None and params_raw.strip() else (0 if params_raw is not None else None),
                    "line": line_no,
                })
                continue
            # 2. Explicit nested type Outer.Inner (CamelCase; skip ALL_CAPS static constants like Foo.BAR_BAZ)
            m_nested = re.fullmatch(r"([A-Z][A-Za-z0-9_]*)\.([A-Z][A-Za-z0-9_]*[a-z][A-Za-z0-9_]*)", tok)
            if m_nested:
                seen.add(tok)
                refs.append({
                    "kind": "nested_type",
                    "raw": tok,
                    "outer": m_nested.group(1),
                    "inner": m_nested.group(2),
                    "line": line_no,
                })
                continue
            # 3. Explicit repo file path (e.g. api/anvil-api/docs/adr/anvil-api-ADR-001-anvil-subsystem.md)
            if "/" in tok and re.fullmatch(
                r"(?:resource|api|platforms|plugins|helpers|scripts|corpus-atlas|docs)/[A-Za-z0-9_./-]+\.[A-Za-z0-9]+",
                tok,
            ):
                seen.add(tok)
                refs.append({
                    "kind": "file_path",
                    "raw": tok,
                    "path": tok,
                    "line": line_no,
                })
    return refs


def parse_adr_document(
    adr_path: str,
    adr_text: str,
) -> dict[str, Any] | None:
    """Parses a single ADR markdown file into status, scope, normative refs, and adr-contract blocks."""
    norm_p = _norm_path(adr_path)
    p_obj = pathlib.Path(norm_p)
    if p_obj.name.lower() == "readme.md":
        return None
    m_id = _ADR_FILENAME_ID_RE.match(p_obj.stem)
    if not m_id:
        return None
    adr_id = m_id.group(1)

    m_st = _ADR_STATUS_RE.search(adr_text)
    raw_status = m_st.group(1).strip() if m_st else ""
    status_low = raw_status.lower()
    if "accepted" in status_low or "active" in status_low:
        status = "accepted"
    elif "superseded" in status_low or "deprecated" in status_low or "rejected" in status_low:
        status = "inactive"
    else:
        status = "proposed"

    subproject_prefix = ""
    if "/docs/adr/" in norm_p:
        subproject_prefix = norm_p.split("/docs/adr/", 1)[0].strip("/") + "/"

    contracts: list[dict[str, Any]] = []
    parse_errors: list[dict[str, Any]] = []
    for block_idx, m_c in enumerate(_FENCED_CONTRACT_RE.finditer(adr_text), 1):
        block_line = adr_text.count("\n", 0, m_c.start()) + 1
        try:
            parsed_c = parse_adr_contract_yaml(m_c.group(1))
            parsed_c["_block_index"] = block_idx
            parsed_c["_line"] = block_line
            contracts.append(parsed_c)
        except ContractParseError as exc:
            parse_errors.append({
                "rule_id": "ADR-CONTRACT-PARSE-ERROR",
                "adr_id": adr_id,
                "path": f"{norm_p}:{block_line}",
                "message": f"Malformed `adr-contract` block #{block_idx} in `{adr_id}`: {exc}",
            })

    scope_globs: list[str] = []
    strict_parity = False
    for c in contracts:
        sc = c.get("scope")
        if isinstance(sc, list):
            for g in sc:
                gs = str(g).strip()
                if gs and gs not in scope_globs:
                    scope_globs.append(gs)
        elif isinstance(sc, str) and sc.strip():
            if sc.strip() not in scope_globs:
                scope_globs.append(sc.strip())
        if bool(c.get("strict_parity", False)):
            strict_parity = True
    if not scope_globs and subproject_prefix:
        scope_globs.append(f"{subproject_prefix}**")

    return {
        "adr_id": adr_id,
        "adr_path": norm_p,
        "status": status,
        "raw_status": raw_status,
        "subproject_prefix": subproject_prefix,
        "scope_globs": scope_globs,
        "strict_parity": strict_parity,
        "contracts": contracts,
        "parse_errors": parse_errors,
        "normative_refs": _extract_normative_refs(adr_text),
    }


def load_all_adr_documents(
    repo_root: pathlib.Path = REPO_ROOT,
    overlay_files: dict[str, str] | None = None,
) -> list[dict[str, Any]]:
    """Loads and mtime-caches all ADR documents, applying any staged CoW `overlay_files`."""
    root_res = repo_root.resolve()
    root_key = str(root_res)

    disk_paths: list[pathlib.Path] = []
    for pat in ADR_GLOB_PATTERNS:
        disk_paths.extend(sorted(root_res.glob(pat)))

    sig_items: list[tuple[str, int]] = []
    for p in disk_paths:
        try:
            st = p.stat()
            sig_items.append((str(p), st.st_mtime_ns))
        except OSError:
            continue
    sig = tuple(sig_items)

    cached = _ADR_CACHE.get(root_key)
    if cached is not None and cached[0] == sig:
        base_docs = cached[1]
    else:
        base_docs = []
        for p in disk_paths:
            try:
                rel = _norm_path(str(p.relative_to(root_res)))
                txt = p.read_text(encoding="utf-8", errors="replace")
            except (OSError, ValueError):
                continue
            doc = parse_adr_document(rel, txt)
            if doc is not None:
                base_docs.append(doc)
        _ADR_CACHE[root_key] = (sig, base_docs)

    if not overlay_files:
        return base_docs

    norm_overlay = {_norm_path(k): v for k, v in overlay_files.items() if _is_adr_path(k)}
    if not norm_overlay:
        return base_docs

    out_by_path = {d["adr_path"]: d for d in base_docs}
    for rel_p, txt in norm_overlay.items():
        doc = parse_adr_document(rel_p, txt)
        if doc is not None:
            out_by_path[rel_p] = doc
        else:
            out_by_path.pop(rel_p, None)
    return list(out_by_path.values())


# ---------------------------------------------------------------------------
# AST Index + Overlay Resolver
# ---------------------------------------------------------------------------

class _AstResolver:
    """Resolves classes, nested types, methods, fields, and files across overlay + SQLite + disk."""

    def __init__(
        self,
        repo_root: pathlib.Path,
        conn: sqlite3.Connection | None = None,
        overlay_files: dict[str, str] | None = None,
    ) -> None:
        self.repo_root = repo_root.resolve()
        self.conn = conn
        self.overlay = {_norm_path(k): v for k, v in (overlay_files or {}).items()}
        self._class_path_cache: dict[str, list[str]] = {}
        self._java_cache: dict[str, dict[str, Any]] = {}
        self._js_cache: dict[str, dict[str, Any]] = {}
        self._py_cache: dict[str, dict[str, Any]] = {}
        self._all_java_scanned = False

    def read_text(self, rel_path: str) -> str | None:
        norm = _norm_path(rel_path)
        if norm in self.overlay:
            return self.overlay[norm]
        disk_p = self.repo_root / norm
        if disk_p.is_file():
            try:
                return disk_p.read_text(encoding="utf-8", errors="replace")
            except OSError:
                return None
        return None

    def file_exists(self, rel_path: str) -> bool:
        norm = _norm_path(rel_path)
        if norm in self.overlay:
            return True
        return (self.repo_root / norm).is_file()

    def get_java_surface(self, rel_path: str) -> dict[str, Any] | None:
        norm = _norm_path(rel_path)
        if norm in self._java_cache:
            return self._java_cache[norm]
        if norm in self.overlay:
            surf = parse_java_ast_surface(self.overlay[norm])
            self._java_cache[norm] = surf
            return surf
        disk_p = self.repo_root / norm
        if not disk_p.is_file():
            return None
        try:
            mtime_ns = disk_p.stat().st_mtime_ns
        except OSError:
            return None
        ck = (str(disk_p), mtime_ns)
        cached = _JAVA_SURFACE_CACHE.get(ck)
        if cached is not None:
            self._java_cache[norm] = cached
            return cached
        try:
            txt = disk_p.read_text(encoding="utf-8", errors="replace")
        except OSError:
            return None
        surf = parse_java_ast_surface(txt)
        _JAVA_SURFACE_CACHE[ck] = surf
        self._java_cache[norm] = surf
        return surf

    def get_js_surface(self, rel_path: str) -> dict[str, Any] | None:
        norm = _norm_path(rel_path)
        if norm in self._js_cache:
            return self._js_cache[norm]
        txt = self.read_text(norm)
        if txt is None:
            return None
        surf = parse_js_html_surface(txt)
        self._js_cache[norm] = surf
        return surf

    def get_py_surface(self, rel_path: str) -> dict[str, Any] | None:
        norm = _norm_path(rel_path)
        if norm in self._py_cache:
            return self._py_cache[norm]
        txt = self.read_text(norm)
        if txt is None:
            return None
        surf = parse_python_ast_surface(txt)
        self._py_cache[norm] = surf
        return surf

    def find_class_paths(self, class_name: str, scope_globs: list[str] | None = None) -> list[str]:
        """Finds repo-relative `.java` paths defining `class_name` (supports `Outer.Inner` and nested types)."""
        outer_name = class_name.split(".", 1)[0]
        cache_key = f"{class_name}|{'|'.join(scope_globs or [])}"
        if cache_key in self._class_path_cache:
            return self._class_path_cache[cache_key]

        candidates: list[str] = []

        # 1. Check overlay files first
        for rel_p, txt in self.overlay.items():
            if not rel_p.endswith(".java"):
                continue
            if pathlib.Path(rel_p).stem == outer_name or class_name in txt:
                surf = self.get_java_surface(rel_p)
                if surf and (class_name in surf["types"] or outer_name in surf["types"]):
                    if rel_p not in candidates:
                        candidates.append(rel_p)

        # 2. Check SQLite index (`code_class_meta` and `test_class_meta`)
        if self.conn is not None:
            try:
                for row in self.conn.execute(
                    "SELECT path FROM code_class_meta WHERE class_name = ?",
                    (outer_name,),
                ).fetchall():
                    rp = _norm_path(row[0])
                    if rp not in candidates:
                        candidates.append(rp)
            except sqlite3.Error:
                pass
            try:
                for row in self.conn.execute(
                    "SELECT path FROM test_class_meta WHERE test_class_name = ?",
                    (outer_name,),
                ).fetchall():
                    rp = _norm_path(row[0])
                    if rp not in candidates:
                        candidates.append(rp)
            except sqlite3.Error:
                pass

        # 3. Fallback disk glob for `<Outer>.java` (works without SQLite in CI/unit tests)
        if not candidates:
            search_roots: list[pathlib.Path] = []
            for g in (scope_globs or []):
                base = g.split("*", 1)[0].rstrip("/")
                if base and (self.repo_root / base).is_dir():
                    search_roots.append(self.repo_root / base)
            if not search_roots:
                search_roots = [self.repo_root]
            for sr in search_roots:
                for p in sr.rglob(f"{outer_name}.java"):
                    try:
                        rp = _norm_path(str(p.relative_to(self.repo_root)))
                    except ValueError:
                        continue
                    if rp not in candidates:
                        candidates.append(rp)
            # Cross-module fallback (e.g. product ADR citing api/maps-api WorldBlockFeed)
            if not candidates and search_roots != [self.repo_root]:
                for top_dir in ("api", "platforms", "resource", "plugins", "helpers"):
                    td = self.repo_root / top_dir
                    if not td.is_dir():
                        continue
                    for p in td.rglob(f"{outer_name}.java"):
                        try:
                            rp = _norm_path(str(p.relative_to(self.repo_root)))
                        except ValueError:
                            continue
                        if rp not in candidates:
                            candidates.append(rp)

        # 4. If `class_name` is a bare nested type (e.g. `RegionScaleSpec`) not matching filename,
        #    search `.java` files within `scope_globs`
        if not candidates and scope_globs:
            for rp in self.iter_files_matching_globs(scope_globs, suffixes=(".java",)):
                txt = self.read_text(rp)
                if txt and re.search(rf"\b(?:class|interface|record|enum)\s+{re.escape(class_name)}\b", txt):
                    surf = self.get_java_surface(rp)
                    if surf and class_name in surf["types"]:
                        candidates.append(rp)

        # Prefer paths matching scope_globs if any
        if scope_globs and len(candidates) > 1:
            in_scope = [c for c in candidates if any(_match_glob(c, g) for g in scope_globs)]
            if in_scope:
                candidates = in_scope

        self._class_path_cache[cache_key] = candidates
        return candidates

    def iter_files_matching_globs(
        self,
        globs: list[str],
        suffixes: tuple[str, ...] | None = None,
        include_tests: bool = False,
    ) -> list[str]:
        """Lists repo-relative files matching any glob (union of disk + overlay)."""
        found: set[str] = set()
        for rel_p in self.overlay:
            if any(_match_glob(rel_p, g) for g in globs):
                if suffixes and not rel_p.endswith(suffixes):
                    continue
                if not include_tests and _is_test_path(rel_p):
                    continue
                if _is_adr_path(rel_p):
                    continue
                found.add(rel_p)

        for g in globs:
            base = _norm_path(g).split("*", 1)[0].rstrip("/")
            start_dir = (self.repo_root / base) if base else self.repo_root
            if start_dir.is_file():
                rel = _norm_path(str(start_dir.relative_to(self.repo_root)))
                if (not suffixes or rel.endswith(suffixes)) and (include_tests or not _is_test_path(rel)) and not _is_adr_path(rel):
                    found.add(rel)
                continue
            if not start_dir.is_dir():
                continue
            for root_dir, dirnames, filenames in os.walk(start_dir):
                dirnames[:] = [
                    d for d in dirnames
                    if d not in (".git", "build", ".gradle", "node_modules", "__pycache__", ".atlas-swap", "out", "target")
                ]
                for fn in filenames:
                    if suffixes and not fn.endswith(suffixes):
                        continue
                    abs_f = pathlib.Path(root_dir) / fn
                    try:
                        rel = _norm_path(str(abs_f.relative_to(self.repo_root)))
                    except ValueError:
                        continue
                    if _is_adr_path(rel):
                        continue
                    if not include_tests and _is_test_path(rel):
                        continue
                    if _match_glob(rel, g):
                        found.add(rel)
        return sorted(found)


# ---------------------------------------------------------------------------
# Symbol Spec Parsing & Matching
# ---------------------------------------------------------------------------

def _parse_symbol_spec(spec: str) -> dict[str, Any]:
    """
    Parses a `require.symbol` spec:
      - `ConfigExtensionProvider#mapViews() -> List<MapViewDescriptor>`
      - `ConfigExtensionRegistry#collectMapViews`
      - `ConfigExtensionProvider.RegionScaleSpec`
      - `api/maps-api/docs/editor/index.html#ingestSessionPayload`
    """
    raw = str(spec or "").strip()
    ret_type: str | None = None
    if "->" in raw:
        lhs, rhs = raw.split("->", 1)
        raw = lhs.strip()
        ret_type = _normalize_java_type(rhs.strip())

    # File#symbol form
    if "/" in raw and "#" in raw:
        fpath, sym = raw.split("#", 1)
        sym_name = sym.split("(", 1)[0].strip()
        return {"kind": "file_symbol", "path": _norm_path(fpath), "symbol": sym_name, "raw": spec}

    # Class#method or Class#method(params)
    if "#" in raw:
        cls_part, meth_part = raw.split("#", 1)
        m_p = re.fullmatch(r"([A-Za-z_][A-Za-z0-9_]*)(?:\(([^)]*)\))?", meth_part.strip())
        if not m_p:
            return {"kind": "invalid", "raw": spec}
        m_name = m_p.group(1)
        params_raw = m_p.group(2)
        params: list[str] | None = None
        if params_raw is not None:
            params = _extract_param_types(params_raw)
        return {
            "kind": "class_method",
            "class_name": cls_part.strip(),
            "method_name": m_name,
            "params": params,
            "return_type": ret_type,
            "raw": spec,
        }

    # Type only (Class or Outer.Inner)
    return {"kind": "type", "class_name": raw, "raw": spec}


def _check_symbol_exists(
    resolver: _AstResolver,
    spec_str: str,
    scope_globs: list[str],
) -> tuple[bool, str]:
    parsed = _parse_symbol_spec(spec_str)
    kind = parsed["kind"]
    if kind == "invalid":
        return False, f"Invalid symbol specification `{spec_str}`"

    if kind == "file_symbol":
        rp = parsed["path"]
        sym = parsed["symbol"]
        if not resolver.file_exists(rp):
            return False, f"File `{rp}` does not exist"
        if rp.endswith((".html", ".htm", ".js", ".mjs", ".ts")):
            surf = resolver.get_js_surface(rp)
            if not surf:
                return False, f"Unable to parse `{rp}`"
            if sym in surf["functions"] or sym in surf["dom_ids"]:
                return True, ""
            return False, f"Symbol `{sym}` not found in `{rp}`"
        if rp.endswith(".py"):
            surf = resolver.get_py_surface(rp)
            if not surf:
                return False, f"Unable to parse `{rp}`"
            if sym in surf["functions"] or sym in surf["classes"]:
                return True, ""
            for cls_methods in surf["classes"].values():
                if sym in cls_methods:
                    return True, ""
            return False, f"Python symbol `{sym}` not found in `{rp}`"
        txt = resolver.read_text(rp) or ""
        if re.search(rf"\b{re.escape(sym)}\b", txt):
            return True, ""
        return False, f"Symbol `{sym}` not found in `{rp}`"

    cls_name = parsed["class_name"]
    paths = resolver.find_class_paths(cls_name, scope_globs=scope_globs)
    if not paths:
        return False, f"Class/type `{cls_name}` not found in AST"

    if kind == "type":
        for rp in paths:
            surf = resolver.get_java_surface(rp)
            if surf and cls_name in surf["types"]:
                return True, ""
        return False, f"Type `{cls_name}` not declared in {', '.join(paths)}"

    # kind == "class_method"
    m_name = parsed["method_name"]
    want_params: list[str] | None = parsed["params"]
    want_ret: str | None = parsed["return_type"]

    found_any_name = False
    observed_sigs: list[str] = []
    for rp in paths:
        surf = resolver.get_java_surface(rp)
        if not surf:
            continue
        for m in surf["methods"]:
            if m["name"] != m_name:
                continue
            found_any_name = True
            sig_str = f"{m_name}({', '.join(m['params'])}) -> {m['return_type']}"
            observed_sigs.append(sig_str)
            if want_params is not None:
                if len(m["params"]) != len(want_params):
                    continue
                # Compare simple type names if specified
                param_ok = True
                for got_p, exp_p in zip(m["params"], want_params):
                    got_s = got_p.split(".")[-1]
                    exp_s = exp_p.split(".")[-1]
                    if got_s != exp_s and got_p != exp_p:
                        param_ok = False
                        break
                if not param_ok:
                    continue
            if want_ret is not None:
                got_r = m["return_type"]
                if got_r != want_ret and got_r.split(".")[-1] != want_ret.split(".")[-1]:
                    continue
            return True, ""

    if found_any_name:
        return (
            False,
            f"Method `{cls_name}#{m_name}` signature mismatch: ADR requires `{spec_str}`, "
            f"AST has `{'; '.join(observed_sigs[:3])}`",
        )
    return False, f"Method `{cls_name}#{m_name}` not found in `{paths[0]}`"


# ---------------------------------------------------------------------------
# Core Contract Evaluator (Layer 2)
# ---------------------------------------------------------------------------

def evaluate_adr_contract_block(
    doc: dict[str, Any],
    contract: dict[str, Any],
    resolver: _AstResolver,
    restrict_files: set[str] | None = None,
) -> list[dict[str, Any]]:
    """Evaluates a single parsed `adr-contract` block against the AST/overlay."""
    violations: list[dict[str, Any]] = []
    adr_id = doc["adr_id"]
    adr_path = doc["adr_path"]
    scope_globs = contract.get("scope") or doc["scope_globs"]
    if isinstance(scope_globs, str):
        scope_globs = [scope_globs]

    # 1. `require` predicates
    req_list = contract.get("require") or []
    if isinstance(req_list, list):
        for req in req_list:
            if not isinstance(req, dict):
                continue
            # 1a. require.symbol
            if "symbol" in req:
                sym_spec = str(req["symbol"]).strip()
                ok, reason = _check_symbol_exists(resolver, sym_spec, scope_globs)
                if not ok:
                    violations.append({
                        "rule_id": "ADR-CONTRACT-REQUIRE-SYMBOL",
                        "adr_id": adr_id,
                        "path": adr_path,
                        "message": f"[{adr_id}] Required symbol violated (`{sym_spec}`): {reason}",
                    })
            # 1b. require.fields
            if "fields" in req and isinstance(req["fields"], dict):
                f_spec = req["fields"]
                owner = str(f_spec.get("owner") or "").strip()
                must_have = f_spec.get("must_have") or []
                if isinstance(must_have, str):
                    must_have = [must_have]
                paths = resolver.find_class_paths(owner, scope_globs=scope_globs)
                if not paths:
                    violations.append({
                        "rule_id": "ADR-CONTRACT-REQUIRE-FIELDS",
                        "adr_id": adr_id,
                        "path": adr_path,
                        "message": f"[{adr_id}] Required field owner `{owner}` not found in AST",
                    })
                else:
                    found_fields: set[str] = set()
                    for rp in paths:
                        surf = resolver.get_java_surface(rp)
                        if not surf:
                            continue
                        t_entry = surf["types"].get(owner)
                        if t_entry:
                            found_fields.update(t_entry.get("fields", []))
                            found_fields.update(t_entry.get("record_components", []))
                        else:
                            found_fields.update(surf.get("fields", []))
                    missing = [str(f) for f in must_have if str(f) not in found_fields]
                    if missing:
                        violations.append({
                            "rule_id": "ADR-CONTRACT-REQUIRE-FIELDS",
                            "adr_id": adr_id,
                            "path": paths[0],
                            "message": (
                                f"[{adr_id}] `{owner}` is missing required field(s)/record component(s): "
                                f"{', '.join(f'`{m}`' for m in missing)}"
                            ),
                        })
            # 1c. require.callers_only
            if "callers_only" in req and isinstance(req["callers_only"], dict):
                co = req["callers_only"]
                target_sym = str(co.get("target") or "").strip()
                allowed = {str(a).strip() for a in (co.get("allowed") or []) if str(a).strip()}
                if "#" in target_sym:
                    t_cls, t_meth = target_sym.split("#", 1)
                    t_meth = t_meth.split("(", 1)[0].strip()
                else:
                    t_cls, t_meth = "", target_sym
                cand_files = resolver.iter_files_matching_globs(scope_globs, suffixes=(".java",))
                if restrict_files is not None:
                    cand_files = [f for f in cand_files if f in restrict_files]
                call_pat = re.compile(rf"\b{re.escape(t_meth)}\s*\(") if t_meth else None
                for rp in cand_files:
                    stem = pathlib.Path(rp).stem
                    if stem in allowed or stem == t_cls:
                        continue
                    surf = resolver.get_java_surface(rp)
                    if not surf or not call_pat:
                        continue
                    code_clean = surf["stripped_code"]
                    if t_cls and t_cls not in code_clean:
                        continue
                    m_call = call_pat.search(code_clean)
                    if m_call:
                        ln_no = code_clean.count("\n", 0, m_call.start()) + 1
                        violations.append({
                            "rule_id": "ADR-CONTRACT-CALLERS-ONLY",
                            "adr_id": adr_id,
                            "path": f"{rp}:{ln_no}",
                            "message": (
                                f"[{adr_id}] Unauthorized caller `{stem}` invokes `{target_sym}` "
                                f"(allowed callers: {', '.join(sorted(allowed))})"
                            ),
                        })
            # 1d. require.test_binding
            if "test_binding" in req and isinstance(req["test_binding"], dict):
                tb = req["test_binding"]
                goal = str(tb.get("goal") or adr_id).strip()
                tests = tb.get("tests") or []
                if isinstance(tests, str):
                    tests = [tests]
                for t_spec in tests:
                    t_str = str(t_spec).strip()
                    if "#" in t_str:
                        t_cls, t_meth = t_str.split("#", 1)
                        t_meth = t_meth.split("(", 1)[0].strip()
                    else:
                        t_cls, t_meth = t_str, ""
                    t_paths = resolver.find_class_paths(t_cls, scope_globs=scope_globs)
                    if not t_paths:
                        violations.append({
                            "rule_id": "ADR-CONTRACT-TEST-BINDING",
                            "adr_id": adr_id,
                            "path": adr_path,
                            "message": f"[{adr_id} / {goal}] Bound test class `{t_cls}` not found",
                        })
                    elif t_meth:
                        found_tm = False
                        for tp in t_paths:
                            surf = resolver.get_java_surface(tp)
                            if surf and any(m["name"] == t_meth for m in surf["methods"]):
                                found_tm = True
                                break
                        if not found_tm:
                            violations.append({
                                "rule_id": "ADR-CONTRACT-TEST-BINDING",
                                "adr_id": adr_id,
                                "path": t_paths[0],
                                "message": f"[{adr_id} / {goal}] Bound test method `{t_cls}#{t_meth}` not found",
                            })

    # 2. `forbid` predicates
    forb_list = contract.get("forbid") or []
    if isinstance(forb_list, list):
        for forb in forb_list:
            if not isinstance(forb, dict):
                continue
            # 2a. forbid.import
            if "import" in forb and isinstance(forb["import"], dict):
                imp_spec = forb["import"]
                from_globs = imp_spec.get("from") or scope_globs
                if isinstance(from_globs, str):
                    from_globs = [from_globs]
                to_pats = imp_spec.get("to") or []
                if isinstance(to_pats, str):
                    to_pats = [to_pats]
                cand_files = resolver.iter_files_matching_globs(from_globs, suffixes=(".java", ".py"))
                if restrict_files is not None:
                    cand_files = [f for f in cand_files if f in restrict_files]
                for rp in cand_files:
                    raw_txt = resolver.read_text(rp) or ""
                    raw_lines = raw_txt.splitlines()
                    if rp.endswith(".java"):
                        surf = resolver.get_java_surface(rp)
                    else:
                        surf = resolver.get_py_surface(rp)
                    imports = surf["imports"] if surf else []
                    import_lines = surf.get("import_lines", []) if surf else []
                    import_alias_lines = surf.get("import_alias_lines", []) if surf else []
                    for idx_imp, imp in enumerate(imports):
                        if any(fnmatch.fnmatch(imp, pat) or imp == pat or (pat.endswith(".*") and imp.startswith(pat[:-1])) for pat in to_pats):
                            # Check for explicit waiver on the exact import (or multiline alias) line
                            ln_no = import_lines[idx_imp] if idx_imp < len(import_lines) else 0
                            al_ln = import_alias_lines[idx_imp] if idx_imp < len(import_alias_lines) else 0
                            waived = (
                                (1 <= ln_no <= len(raw_lines) and _has_explicit_waiver(raw_lines[ln_no - 1], adr_id))
                                or (1 <= al_ln <= len(raw_lines) and _has_explicit_waiver(raw_lines[al_ln - 1], adr_id))
                            )
                            if not waived:
                                violations.append({
                                    "rule_id": "ADR-CONTRACT-FORBID-IMPORT",
                                    "adr_id": adr_id,
                                    "path": rp,
                                    "message": f"[{adr_id}] Forbidden import `{imp}` in `{rp}`",
                                })
            # 2b. forbid.call (whole-file AST-aware symbol/call prohibition)
            if "call" in forb and isinstance(forb["call"], dict):
                call_spec = forb["call"]
                in_globs = call_spec.get("in") or scope_globs
                if isinstance(in_globs, str):
                    in_globs = [in_globs]
                target = str(call_spec.get("target") or "").strip()
                sym_name = target.split("#", 1)[-1].split("(", 1)[0].strip()
                if not sym_name:
                    continue
                cand_files = resolver.iter_files_matching_globs(
                    in_globs,
                    suffixes=(".java", ".js", ".mjs", ".ts", ".html", ".htm", ".py"),
                )
                if restrict_files is not None:
                    cand_files = [f for f in cand_files if f in restrict_files]
                tok_re = re.compile(rf"\b{re.escape(sym_name)}\b")
                for rp in cand_files:
                    raw_txt = resolver.read_text(rp) or ""
                    raw_lines = raw_txt.splitlines()
                    if rp.endswith(".java"):
                        surf = resolver.get_java_surface(rp)
                        clean_code = surf["stripped_code"] if surf else ""
                    elif rp.endswith((".html", ".htm", ".js", ".mjs", ".ts")):
                        surf = resolver.get_js_surface(rp)
                        clean_code = surf["stripped_code"] if surf else ""
                    elif rp.endswith(".py"):
                        surf = resolver.get_py_surface(rp)
                        clean_code = surf["stripped_code"] if surf else ""
                    else:
                        clean_code = raw_txt
                    for m_hit in tok_re.finditer(clean_code):
                        ln_no = clean_code.count("\n", 0, m_hit.start()) + 1
                        orig_ln = raw_lines[ln_no - 1] if 1 <= ln_no <= len(raw_lines) else ""
                        if _has_explicit_waiver(orig_ln, adr_id):
                            continue
                        violations.append({
                            "rule_id": "ADR-CONTRACT-FORBID-CALL",
                            "adr_id": adr_id,
                            "path": f"{rp}:{ln_no}",
                            "message": f"[{adr_id}] Forbidden symbol/call `{sym_name}` in `{rp}:{ln_no}`",
                        })
                        break
            # 2c. forbid.pattern / forbid.selector (whole-file comment-stripped check)
            if "pattern" in forb or "selector" in forb:
                pat_spec = forb.get("pattern") if isinstance(forb.get("pattern"), dict) else forb.get("selector")
                if isinstance(pat_spec, dict):
                    in_globs = pat_spec.get("in") or scope_globs
                    if isinstance(in_globs, str):
                        in_globs = [in_globs]
                    tok = str(pat_spec.get("pattern") or pat_spec.get("selector") or "").strip()
                    if tok.startswith("#") and len(tok) > 1:
                        tok = tok[1:]
                    if not tok:
                        continue
                    cand_files = resolver.iter_files_matching_globs(in_globs)
                    if restrict_files is not None:
                        cand_files = [f for f in cand_files if f in restrict_files]
                    for rp in cand_files:
                        raw_txt = resolver.read_text(rp) or ""
                        clean_txt = _strip_html_comments(raw_txt) if rp.endswith((".html", ".htm")) else _strip_c_style_comments_and_strings(raw_txt, strip_strings=False)
                        raw_lines = raw_txt.splitlines()
                        for idx_ln, cln in enumerate(clean_txt.splitlines(), 1):
                            if tok in cln:
                                orig_ln = raw_lines[idx_ln - 1] if idx_ln <= len(raw_lines) else cln
                                if _has_explicit_waiver(orig_ln, adr_id):
                                    continue
                                violations.append({
                                    "rule_id": "ADR-CONTRACT-FORBID-PATTERN",
                                    "adr_id": adr_id,
                                    "path": f"{rp}:{idx_ln}",
                                    "message": f"[{adr_id}] Forbidden pattern `{tok}` in `{rp}:{idx_ln}`",
                                })
                                break

    return violations


# ---------------------------------------------------------------------------
# Layer 1: Bidirectional Docs <-> AST Symbol Parity
# ---------------------------------------------------------------------------

def check_docs_to_ast_parity(
    docs: list[dict[str, Any]],
    resolver: _AstResolver,
) -> list[dict[str, Any]]:
    """Verifies backticked normative AST references in selected Accepted ADRs exist in the AST."""
    violations: list[dict[str, Any]] = []
    for doc in docs:
        if doc["status"] != "accepted":
            continue
        adr_id = doc["adr_id"]
        adr_path = doc["adr_path"]
        scope_globs = doc["scope_globs"]
        for ref in doc["normative_refs"]:
            rkind = ref["kind"]
            ln = ref["line"]
            if rkind == "file_path":
                if not resolver.file_exists(ref["path"]):
                    violations.append({
                        "rule_id": "ADR-DOC-DRIFT",
                        "adr_id": adr_id,
                        "path": f"{adr_path}:{ln}",
                        "message": f"[{adr_id}] Referenced file `{ref['path']}` does not exist on disk",
                    })
            elif rkind == "nested_type":
                full_t = f"{ref['outer']}.{ref['inner']}"
                ok, reason = _check_symbol_exists(resolver, full_t, scope_globs)
                if not ok:
                    violations.append({
                        "rule_id": "ADR-DOC-DRIFT",
                        "adr_id": adr_id,
                        "path": f"{adr_path}:{ln}",
                        "message": f"[{adr_id}] Referenced nested type `{full_t}` missing in AST: {reason}",
                    })
            elif rkind == "class_method":
                raw_ref = ref["raw"]
                ok, reason = _check_symbol_exists(resolver, raw_ref, scope_globs)
                if not ok:
                    violations.append({
                        "rule_id": "ADR-DOC-DRIFT",
                        "adr_id": adr_id,
                        "path": f"{adr_path}:{ln}",
                        "message": f"[{adr_id}] Referenced symbol `{raw_ref}` drifted from AST: {reason}",
                    })
    return violations


def check_ast_to_docs_parity(
    rel_path: str,
    content_text: str,
    docs: list[dict[str, Any]],
    resolver: _AstResolver,
    base_text: str = "",
) -> list[dict[str, Any]]:
    """
    AST -> Docs check: if `rel_path` is governed by an Accepted ADR (via `@governedBy` or
    subproject scope), verify that symbols cited by that ADR which belong to `rel_path`
    were not deleted or renamed without updating the ADR.
    """
    norm = _norm_path(rel_path)
    if _is_adr_path(norm) or _is_test_path(norm):
        return []

    explicit_adrs = {m.group(1).lower() for m in _INLINE_GOV_ADR_RE.finditer(content_text or "")}
    governing: list[dict[str, Any]] = []
    for d in docs:
        if d["status"] != "accepted":
            continue
        if d["adr_id"].lower() in explicit_adrs:
            governing.append(d)
        elif d["subproject_prefix"] and norm.startswith(d["subproject_prefix"]):
            governing.append(d)
        elif any(_match_glob(norm, g) for g in d["scope_globs"]):
            governing.append(d)

    if not governing:
        return []

    violations: list[dict[str, Any]] = []
    stem = pathlib.Path(norm).stem

    if norm.endswith(".java"):
        cur_surf = parse_java_ast_surface(content_text)
        cur_types = set(cur_surf["types"].keys())
        cur_methods = {m["name"] for m in cur_surf["methods"]}
        for d in governing:
            for ref in d["normative_refs"]:
                if ref["kind"] == "class_method":
                    r_cls = ref["class_name"].split(".", 1)[0]
                    if r_cls == stem or r_cls in cur_types:
                        if ref["method_name"] not in cur_methods:
                            violations.append({
                                "rule_id": "ADR-CODE-DRIFT",
                                "adr_id": d["adr_id"],
                                "path": norm,
                                "message": (
                                    f"[{d['adr_id']}] `{norm}` is missing method `{ref['raw']}` "
                                    f"required by `{d['adr_path']}:{ref['line']}` (update ADR or restore method)"
                                ),
                            })
                elif ref["kind"] == "nested_type":
                    if ref["outer"] == stem and ref["inner"] not in cur_types and f"{ref['outer']}.{ref['inner']}" not in cur_types:
                        violations.append({
                            "rule_id": "ADR-CODE-DRIFT",
                            "adr_id": d["adr_id"],
                            "path": norm,
                            "message": (
                                f"[{d['adr_id']}] `{norm}` is missing nested type `{ref['raw']}` "
                                f"required by `{d['adr_path']}:{ref['line']}` (update ADR or restore type)"
                            ),
                        })
    elif norm.endswith((".html", ".htm", ".js", ".mjs", ".ts")) and base_text:
        base_surf = parse_js_html_surface(base_text)
        cur_surf = parse_js_html_surface(content_text)
        removed_funcs = set(base_surf["functions"].keys()) - set(cur_surf["functions"].keys())
        if removed_funcs:
            for d in governing:
                for fn in sorted(removed_funcs):
                    # Check if the removed JS function is explicitly cited in the governing ADR
                    adr_txt = resolver.read_text(d["adr_path"]) or ""
                    if f"`{fn}`" in adr_txt:
                        violations.append({
                            "rule_id": "ADR-CODE-DRIFT",
                            "adr_id": d["adr_id"],
                            "path": norm,
                            "message": (
                                f"[{d['adr_id']}] `{norm}` removed function `{fn}` cited by `{d['adr_path']}` "
                                "(update ADR or restore function)"
                            ),
                        })

    return violations


# ---------------------------------------------------------------------------
# High-Level Entrypoints for repo_ast.py, mcp_server.py, agent-gate.py, CI
# ---------------------------------------------------------------------------

def evaluate_file_adr_contracts(
    rel_path: str,
    content_text: str,
    *,
    base_text: str = "",
    repo_root: pathlib.Path = REPO_ROOT,
    conn: sqlite3.Connection | None = None,
    overlay_files: dict[str, str] | None = None,
) -> list[dict[str, Any]]:
    """
    Fast (`< 50 ms`) per-file ADR <-> AST contract check for `run_fast_tier_static_check`
    and `repo_ast_project`. Supports both code files and ADR markdown files.
    """
    norm = _norm_path(rel_path)
    merged_overlay = dict(overlay_files or {})
    merged_overlay[norm] = content_text

    docs = load_all_adr_documents(repo_root=repo_root, overlay_files=merged_overlay)
    resolver = _AstResolver(repo_root=repo_root, conn=conn, overlay_files=merged_overlay)
    violations: list[dict[str, Any]] = []

    if _is_adr_path(norm):
        target_docs = [d for d in docs if d["adr_path"] == norm]
        for d in target_docs:
            violations.extend(d["parse_errors"])
            if d["status"] == "accepted":
                for c in d["contracts"]:
                    violations.extend(evaluate_adr_contract_block(d, c, resolver))
                if d["contracts"] or d["strict_parity"]:
                    violations.extend(check_docs_to_ast_parity([d], resolver))
        return violations

    # Code / template file: evaluate all Accepted ADR contracts whose scope matches `norm`
    for d in docs:
        if d["status"] != "accepted":
            continue
        if not d["contracts"]:
            continue
        if not any(_match_glob(norm, g) for g in d["scope_globs"]):
            continue
        violations.extend(d["parse_errors"])
        for c in d["contracts"]:
            violations.extend(evaluate_adr_contract_block(d, c, resolver, restrict_files={norm}))

    # AST -> Docs parity on this file
    violations.extend(check_ast_to_docs_parity(norm, content_text, docs, resolver, base_text=base_text))
    return violations


def evaluate_overlay_contracts(
    *,
    repo_root: pathlib.Path = REPO_ROOT,
    overlay_files: dict[str, str],
    conn: sqlite3.Connection | None = None,
) -> list[dict[str, Any]]:
    """
    Evaluates all files in a multi-file CoW transaction overlay atomically (pre-flush / post-flush
    merge guard for `repo_ast_project`).
    """
    if not overlay_files:
        return []
    norm_overlay = {_norm_path(k): v for k, v in overlay_files.items()}
    seen_keys: set[tuple[str, str, str]] = set()
    out: list[dict[str, Any]] = []
    for rp, txt in norm_overlay.items():
        disk_p = repo_root / rp
        base_txt = disk_p.read_text(encoding="utf-8", errors="replace") if disk_p.is_file() else ""
        for v in evaluate_file_adr_contracts(
            rp,
            txt,
            base_text=base_txt,
            repo_root=repo_root,
            conn=conn,
            overlay_files=norm_overlay,
        ):
            k = (str(v.get("rule_id", "")), str(v.get("path", "")), str(v.get("message", "")))
            if k not in seen_keys:
                seen_keys.add(k)
                out.append(v)
    return out


def _git_changed_files(repo_root: pathlib.Path) -> list[str]:
    """Returns modified + staged + untracked files relative to HEAD."""
    files: set[str] = set()
    for cmd in (
        ["git", "diff", "--name-only", "HEAD"],
        ["git", "ls-files", "--others", "--exclude-standard"],
    ):
        try:
            proc = subprocess.run(
                cmd,
                cwd=str(repo_root),
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=5,
                check=False,
            )
            if proc.returncode == 0:
                for ln in proc.stdout.splitlines():
                    s = _norm_path(ln.strip())
                    if s:
                        files.add(s)
        except (OSError, subprocess.SubprocessError):
            pass
    return sorted(files)


def audit_adr_ast_parity(
    *,
    repo_root: pathlib.Path = REPO_ROOT,
    conn: sqlite3.Connection | None = None,
    scoped_prefixes: list[str] | None = None,
    touched_files: list[str] | None = None,
    all_adrs: bool = False,
) -> dict[str, Any]:
    """
    Repo-wide or scoped bidirectional ADR <-> AST parity audit.
    1. Always validates all `adr-contract` blocks in Accepted ADRs (within scope if scoped).
    2. Runs Docs -> AST symbol parity on touched ADRs, ADRs with `adr-contract`/`strict_parity`,
       or all Accepted ADRs when `all_adrs=True`.
    3. Runs AST -> Docs drift checks on all touched/dirty files (within scope if scoped).
    """
    t0 = time.perf_counter()
    docs = load_all_adr_documents(repo_root=repo_root)
    resolver = _AstResolver(repo_root=repo_root, conn=conn)
    changed = [_norm_path(f) for f in (touched_files if touched_files is not None else _git_changed_files(repo_root))]

    norm_prefixes = [_norm_path(p).rstrip("/") for p in (scoped_prefixes or []) if _norm_path(p).strip("/")]

    def _in_scope(rp: str) -> bool:
        if not norm_prefixes:
            return True
        nrp = _norm_path(rp)
        return any(nrp == pref or nrp.startswith(pref + "/") for pref in norm_prefixes)

    violations: list[dict[str, Any]] = []
    seen_keys: set[tuple[str, str, str]] = set()

    def _add_v(v: dict[str, Any]) -> None:
        k = (str(v.get("rule_id", "")), str(v.get("path", "")), str(v.get("message", "")))
        if k not in seen_keys:
            seen_keys.add(k)
            violations.append(v)

    contracts_checked = 0
    adrs_checked = 0
    changed_set = set(changed)

    for d in docs:
        if norm_prefixes and not (_in_scope(d["adr_path"]) or any(_in_scope(g.split("*", 1)[0].rstrip("/")) for g in d["scope_globs"])):
            continue
        for pe in d["parse_errors"]:
            _add_v(pe)
        if d["status"] != "accepted":
            continue
        is_touched_adr = d["adr_path"] in changed_set
        has_contract = bool(d["contracts"])
        if has_contract:
            adrs_checked += 1
            for c in d["contracts"]:
                contracts_checked += 1
                for v in evaluate_adr_contract_block(d, c, resolver):
                    _add_v(v)
        if all_adrs or is_touched_adr or d["strict_parity"]:
            if not has_contract:
                adrs_checked += 1
            for v in check_docs_to_ast_parity([d], resolver):
                _add_v(v)

    # AST -> Docs parity on changed code files
    for rp in changed:
        if norm_prefixes and not _in_scope(rp):
            continue
        if _is_adr_path(rp) or _is_test_path(rp):
            continue
        txt = resolver.read_text(rp)
        if txt is None:
            continue
        # Fetch HEAD base text for JS/HTML removal detection
        base_txt = ""
        if rp.endswith((".html", ".htm", ".js", ".mjs", ".ts")):
            try:
                p_head = subprocess.run(
                    ["git", "show", f"HEAD:{rp}"],
                    cwd=str(repo_root),
                    capture_output=True,
                    text=True,
                    encoding="utf-8",
                    errors="replace",
                    timeout=3,
                    check=False,
                )
                if p_head.returncode == 0:
                    base_txt = p_head.stdout
            except (OSError, subprocess.SubprocessError):
                pass
        for v in check_ast_to_docs_parity(rp, txt, docs, resolver, base_text=base_txt):
            _add_v(v)

    elapsed_ms = round((time.perf_counter() - t0) * 1000.0, 3)
    return {
        "passed": len(violations) == 0,
        "adrs_checked": adrs_checked,
        "contracts_checked": contracts_checked,
        "touched_files_checked": len(changed),
        "violations_count": len(violations),
        "violations": violations,
        "elapsed_ms": elapsed_ms,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="adr_ast_contract.py",
        description="Tit-for-tat bidirectional ADR <-> AST contract and symbol parity verifier.",
    )
    parser.add_argument("--repo-root", type=pathlib.Path, default=REPO_ROOT, help="Repository root")
    parser.add_argument("--scoped", nargs="*", default=[], help="Restrict check to path prefix(es)")
    parser.add_argument("--files", nargs="*", default=None, help="Explicit touched file list")
    parser.add_argument("--all-adrs", action="store_true", help="Run Docs -> AST prose parity across all Accepted ADRs")
    parser.add_argument("--check", action="store_true", help="Exit 1 on any violation")
    parser.add_argument("--json", action="store_true", help="Emit JSON output")
    args = parser.parse_args(argv)

    conn: sqlite3.Connection | None = None
    db_path = args.repo_root / "corpus-atlas" / "generated" / "doc-index.sqlite"
    if db_path.is_file():
        try:
            conn = sqlite3.connect(f"file:{db_path.as_posix()}?mode=ro", uri=True)
        except sqlite3.Error:
            conn = None
    try:
        res = audit_adr_ast_parity(
            repo_root=args.repo_root,
            conn=conn,
            scoped_prefixes=args.scoped or None,
            touched_files=args.files,
            all_adrs=args.all_adrs,
        )
    finally:
        if conn is not None:
            conn.close()
    if args.json:
        print(json.dumps(res, indent=2))
    else:
        status = "PASS" if res["passed"] else "FAIL"
        print(
            f"ADR <-> AST Parity [{status}]: {res['violations_count']} violation(s) "
            f"(adrs={res['adrs_checked']}, contracts={res['contracts_checked']}, "
            f"touched={res['touched_files_checked']}, {res['elapsed_ms']} ms)"
        )
        for v in res["violations"]:
            print(f"  - [{v['rule_id']}] {v['path']}: {v['message']}")
    return 1 if (args.check and not res["passed"]) else 0


if __name__ == "__main__":
    raise SystemExit(main())
