import sys
import types
for _opt in ("etcpak", "texture2ddecoder", "astc_encoder", "pyfmodex", "fmod_toolkit"):
    if _opt not in sys.modules:
        sys.modules[_opt] = types.ModuleType(_opt)

import gc
import json
import os
import re
import textwrap

import UnityPy
import arabic_reshaper
from bidi.algorithm import get_display

FORBIDDEN_TEXT_ASSETS = {
    "FlowConditionData",
    "FlowInstructionData",
    "FlowDialogueData",
    "FlowFragmentData",
    "StoryPackData",
    "_GameFlow",
    "levelsConfig",
    "turnsConfig",
    "ConnectionsPanelData",
    "_Variables",
}

ALLOWED_TEXT_ASSET_PREFIXES = (
    "FlowDialogueFragmentData",
    "NewsData",
    "ReportData",
    "CodexEntryData",
    "CodexTopicData",
    "CodexCategoryData",
    "JournalEntryData",
    "DecisionData",
    "DecreeData",
    "BillData",
    "SituationData",
    "PagedDecisionPanelData",
    "ConversationData",
    "PolicyData",
    "FactionData",
    "CompositionData",
    "TimelineElementData",
    "CharacterCustomization",
    "ConnectionPositionData",
    "CharacterCustomizationTypeData",
    "CharacterCustomizationPanelData",
    "AdvisorsPageData",
    "FactionsPageData",
    "ArchetypeData",
    "SummaryData",
)

NON_DISPLAY_KEYS = {
    "id", "path", "nameindatabase", "storypacks", "notes", "guid",
    "key", "variable", "condition", "instruction", "tag", "scene",
}

EXCLUDED_LOCAIDS = {"X", "SSAO"}

_STATE = {
    "loaded": False,
    "translations": {},
    "ta_map": {},
    "ui_map": {},
    "locaid_map": {},
}


def _index_by_bundle(data, allowed_ta_only=False):
    out = {}
    if isinstance(data, dict):
        for b, pids in data.items():
            out[b] = set(pids) if isinstance(pids, list) else set()
        return out
    if isinstance(data, list):
        for item in data:
            if not isinstance(item, dict):
                continue
            b = item.get("bundle")
            pid = item.get("path_id")
            if not b or pid is None:
                continue
            if allowed_ta_only and not _is_allowed_text_asset(item.get("name", "")):
                continue
            out.setdefault(b, set()).add(pid)
    return out


def init_assets(assets_dir: str) -> str:
    if _STATE["loaded"]:
        return "already_loaded"

    with open(os.path.join(assets_dir, "translations_cache.json"), "r", encoding="utf-8") as f:
        _STATE["translations"] = json.load(f)
    with open(os.path.join(assets_dir, "bundle_map.json"), "r", encoding="utf-8") as f:
        _STATE["ta_map"] = _index_by_bundle(json.load(f), allowed_ta_only=True)
    with open(os.path.join(assets_dir, "ui_targets.json"), "r", encoding="utf-8") as f:
        _STATE["ui_map"] = _index_by_bundle(json.load(f))
    with open(os.path.join(assets_dir, "locaid_targets.json"), "r", encoding="utf-8") as f:
        _STATE["locaid_map"] = _index_by_bundle(json.load(f))

    _STATE["loaded"] = True
    return f"loaded:{len(_STATE['translations'])}"


def get_target_bundles() -> list:
    targets = set(_STATE["ta_map"].keys())
    targets.update(_STATE["ui_map"].keys())
    targets.update(_STATE["locaid_map"].keys())
    return sorted(
        b for b in targets
        if not b.endswith("data.unity3d") and not b.endswith("datapack.unity3d")
    )


def fix_ar(text: str, is_title: bool = False) -> str:
    if not text or not isinstance(text, str):
        return text

    cleaned = re.sub(r"<br\s*/?>", "\n", text, flags=re.IGNORECASE)
    cleaned = re.sub(r"</?[a-zA-Z][^>]*>", "", cleaned)

    placeholders = []

    def _protect(match):
        idx = len(placeholders)
        placeholders.append(match.group(0))
        return chr(0xE000 + idx)

    protected = re.sub(r"\{[^{}]+\}", _protect, cleaned)

    width = 120 if is_title else 48
    wrapped_lines = []
    for paragraph in protected.split("\n"):
        if not paragraph.strip():
            wrapped_lines.append("")
        else:
            wrapped_lines.extend(
                textwrap.wrap(
                    paragraph,
                    width=width,
                    break_long_words=False,
                    replace_whitespace=False,
                ) or [""]
            )

    bidi_lines = []
    for line in wrapped_lines:
        if not line:
            bidi_lines.append("")
            continue
        reshaped = arabic_reshaper.reshape(line)
        bidi_lines.append(get_display(reshaped))

    result = "\n".join(bidi_lines)

    for idx, original_var in enumerate(placeholders):
        result = result.replace(chr(0xE000 + idx), original_var)

    return result


def _translate_value(val: str, is_title: bool = False) -> str:
    if not val or not isinstance(val, str):
        return val
    translated = _STATE["translations"].get(val)
    if translated:
        return fix_ar(translated, is_title=is_title)
    return val


def _patch_json_node(node):
    if isinstance(node, dict):
        for k, v in node.items():
            kl = k.lower()
            if kl in NON_DISPLAY_KEYS:
                continue
            if isinstance(v, str):
                if v in _STATE["translations"]:
                    is_title = any(w in kl for w in ("title", "header", "name", "label"))
                    node[k] = _translate_value(v, is_title=is_title)
            elif isinstance(v, (dict, list)):
                _patch_json_node(v)
    elif isinstance(node, list):
        for item in node:
            _patch_json_node(item)


def _is_allowed_text_asset(name: str) -> bool:
    if not name:
        return False
    for forbidden in FORBIDDEN_TEXT_ASSETS:
        if forbidden in name:
            return False
    return name.startswith(ALLOWED_TEXT_ASSET_PREFIXES)


def patch_bundle(bundle_bytes: bytes, bundle_key: str) -> bytes:
    if not _STATE["loaded"]:
        raise RuntimeError("Assets not initialized")

    if bundle_key.endswith("data.unity3d") or bundle_key.endswith("datapack.unity3d"):
        return bytes(bundle_bytes)

    raw = bytes(bundle_bytes)
    env = UnityPy.load(raw)
    modified = False

    ta_path_ids = _STATE["ta_map"].get(bundle_key, set())
    ui_path_ids = _STATE["ui_map"].get(bundle_key, set())
    locaid_path_ids = _STATE["locaid_map"].get(bundle_key, set())

    for obj in env.objects:
        if obj.type.name == "TextAsset" and obj.path_id in ta_path_ids:
            data = obj.read()
            asset_name = getattr(data, "m_Name", "")
            if _is_allowed_text_asset(asset_name):
                script_bytes = data.m_Script
                text_str = script_bytes.decode("utf-8", errors="ignore") if isinstance(script_bytes, bytes) else str(script_bytes)
                del text_str
                gc.collect()
                # إعادة قراءة النص فقط عند الحاجة لتقليل الرام
                s_bytes = data.m_Script
                s_str = (s_bytes.decode("utf-8", errors="ignore") if isinstance(s_bytes, bytes) else str(s_bytes)).lstrip("\ufeff \t\r\n")
                if not s_str.startswith(("{", "[")):
                    del s_bytes, s_str
                    continue
                try:
                    parsed = json.loads(s_str)
                except json.JSONDecodeError:
                    del s_bytes, s_str
                    continue
                del s_str
                del s_bytes
                _patch_json_node(parsed)
                new_text = json.dumps(parsed, ensure_ascii=False)
                del parsed
                gc.collect()
                new_bytes = new_text.encode("utf-8")
                if hasattr(data, "script"):
                    data.script = new_bytes
                try:
                    data.m_Script = new_bytes if isinstance(script_bytes, bytes) else new_text
                except Exception:
                    pass
                del new_text
                data.save()
                modified = True

        elif obj.type.name == "MonoBehaviour":
            pid = obj.path_id
            if pid not in ui_path_ids and pid not in locaid_path_ids:
                continue

            try:
                tree = obj.read_typetree()
            except Exception:
                continue

            if pid in ui_path_ids and all(k in tree for k in ("m_fontAsset", "m_fontSize", "m_text")):
                orig = tree.get("m_text", "")
                new_val = _translate_value(orig, is_title=False)
                if new_val != orig:
                    tree["m_text"] = new_val
                    obj.save_typetree(tree)
                    modified = True

            elif pid in locaid_path_ids and "locaId" in tree and "textMeshProUGUI" in tree:
                loca = tree.get("locaId", "")
                if loca and loca not in EXCLUDED_LOCAIDS:
                    new_val = _translate_value(loca, is_title=False)
                    if new_val != loca:
                        tree["locaId"] = new_val
                        obj.save_typetree(tree)
                        modified = True

    out_bytes = env.file.save(packer="lz4") if modified else raw
    del env
    gc.collect()
    return out_bytes
