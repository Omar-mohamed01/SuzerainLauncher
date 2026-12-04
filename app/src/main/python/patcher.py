import gc
import json
import os
import re
import textwrap

import UnityPy
import arabic_reshaper
from bidi.algorithm import get_display

# القواعد الصارمة: الملفات الممنوع تعديلها نهائياً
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

# أسماء TextAsset المعتمدة للترجمة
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

# حقول العرض المسموح تعديلها داخل JSON الخاص بـ TextAsset
DISPLAY_FIELDS = {
    "title", "subtitle", "text", "description", "summary", "header",
    "body", "name", "displayName", "label", "caption", "quote",
    "headline", "content", "tooltip", "buttonText", "question", "answer",
}

EXCLUDED_LOCAIDS = {"X", "SSAO"}

_STATE = {
    "loaded": False,
    "translations": {},
    "bundle_map": {},
    "ui_targets": {},
    "locaid_targets": {},
}


def init_assets(assets_dir: str) -> str:
    if _STATE["loaded"]:
        return "already_loaded"

    with open(os.path.join(assets_dir, "translations_cache.json"), "r", encoding="utf-8") as f:
        _STATE["translations"] = json.load(f)
    with open(os.path.join(assets_dir, "bundle_map.json"), "r", encoding="utf-8") as f:
        _STATE["bundle_map"] = json.load(f)
    with open(os.path.join(assets_dir, "ui_targets.json"), "r", encoding="utf-8") as f:
        _STATE["ui_targets"] = json.load(f)
    with open(os.path.join(assets_dir, "locaid_targets.json"), "r", encoding="utf-8") as f:
        _STATE["locaid_targets"] = json.load(f)

    _STATE["loaded"] = True
    return f"loaded:{len(_STATE['translations'])}"


def get_target_bundles() -> list:
    targets = set(_STATE["bundle_map"].keys())
    targets.update(_STATE["ui_targets"].keys())
    targets.update(_STATE["locaid_targets"].keys())
    # استبعاد data.unity3d و datapack.unity3d تماماً
    return sorted(
        b for b in targets
        if not b.endswith("data.unity3d") and not b.endswith("datapack.unity3d")
    )


def fix_ar(text: str, is_title: bool = False) -> str:
    if not text or not isinstance(text, str):
        return text

    # 1. تحويل <br> إلى 
 وحذف وسوم <...>
    cleaned = re.sub(r"<br\s*/?>", "
", text, flags=re.IGNORECASE)
    cleaned = re.sub(r"</?[a-zA-Z][^>]*>", "", cleaned)

    # 2. حماية المتغيرات {...} باستبدالها مؤقتاً بـ chr(0xE000 + i)
    placeholders = []

    def _protect(match):
        idx = len(placeholders)
        placeholders.append(match.group(0))
        return chr(0xE000 + idx)

    protected = re.sub(r"\{[^{}]+\}", _protect, cleaned)

    # 3. تقطيع السطور بعرض 48 للفقرات و120 للعناوين
    width = 120 if is_title else 48
    wrapped_lines = []
    for paragraph in protected.split("
"):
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

    # 4. تطبيق reshape ثم get_display لكل سطر على حدة
    bidi_lines = []
    for line in wrapped_lines:
        if not line:
            bidi_lines.append("")
            continue
        reshaped = arabic_reshaper.reshape(line)
        bidi_lines.append(get_display(reshaped))

    result = "
".join(bidi_lines)

    # 5. استعادة المتغيرات {...}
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
            if isinstance(v, str) and k in DISPLAY_FIELDS:
                is_title = k in {"title", "subtitle", "header", "headline", "name", "displayName"}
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
    """يعدل حزمة واحدة فقط ويعيد بايتات الحزمة المضغوطة بـ lz4."""
    if not _STATE["loaded"]:
        raise RuntimeError("Assets not initialized")

    if bundle_key.endswith("data.unity3d") or bundle_key.endswith("datapack.unity3d"):
        return bytes(bundle_bytes)

    raw = bytes(bundle_bytes)
    env = UnityPy.load(raw)
    modified = False

    ui_path_ids = set(_STATE["ui_targets"].get(bundle_key, []))
    locaid_path_ids = set(_STATE["locaid_targets"].get(bundle_key, []))
    has_text_assets = bundle_key in _STATE["bundle_map"]

    for obj in env.objects:
        if obj.type.name == "TextAsset" and has_text_assets:
            data = obj.read()
            asset_name = getattr(data, "m_Name", "")
            if _is_allowed_text_asset(asset_name):
                script_bytes = data.m_Script
                if isinstance(script_bytes, bytes):
                    text_str = script_bytes.decode("utf-8", errors="ignore")
                else:
                    text_str = str(script_bytes)

                try:
                    parsed = json.loads(text_str)
                    _patch_json_node(parsed)
                    new_text = json.dumps(parsed, ensure_ascii=False)
                    data.m_Script = new_text.encode("utf-8") if isinstance(script_bytes, bytes) else new_text
                    data.save()
                    modified = True
                except Exception:
                    pass

        elif obj.type.name == "MonoBehaviour":
            pid = obj.path_id
            if pid not in ui_path_ids and pid not in locaid_path_ids:
                continue

            try:
                tree = obj.read_typetree()
            except Exception:
                continue

            # TextMeshProUGUI الصريح فقط
            if pid in ui_path_ids and all(k in tree for k in ("m_fontAsset", "m_fontSize", "m_text")):
                orig = tree.get("m_text", "")
                new_val = _translate_value(orig, is_title=False)
                if new_val != orig:
                    tree["m_text"] = new_val
                    obj.save_typetree(tree)
                    modified = True

            # locaId + textMeshProUGUI فقط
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
