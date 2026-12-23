#!/usr/bin/env python3
"""Export SeeAssist's *fine-tuned* LiquidAI VLM to a merged Hugging Face checkpoint.

Run inside a Kaggle GPU notebook with this script and the saved
SeeAssist_VQA_New5000_Latest.zip (or extracted after_05000 adapter)
attached under /kaggle/input.

This step does NOT create a GGUF model or make Android inference work.
It merges the exact trained LoRA into the original LFM2.5-VL-3B weights,
preserving the vision encoder for a subsequent tested GGUF/mmproj export.

Requires: transformers==5.21.0 peft==0.21.2 accelerate==1.15.0
          safetensors==0.8.0 torch
"""

import hashlib
import importlib
import json
import shutil
import zipfile
from pathlib import Path

BASE = "LiquidAI/LFM2.5-VL-3B"
ROOT = Path("/kaggle/input")
WORK = Path("/kaggle/working")
DEST = WORK / "seeassist_lfm25_vl3b_finetuned_merged"


def locate_adapter() -> Path:
    candidates = [
        p.parent for p in ROOT.rglob("adapter_config.json")
        if p.parent.name == "after_05000"
        and (p.parent / "adapter_model.safetensors").is_file()
    ]
    if len(candidates) > 1:
        raise RuntimeError("More than one after_05000 adapter found; detach extras.")
    if candidates:
        return candidates[0]

    archives = [
        p for p in ROOT.rglob("*.zip")
        if p.name.lower().startswith("seeassist_vqa_new5000_latest")
    ]
    if len(archives) != 1:
        raise FileNotFoundError(
            "Attach exactly one final 5000-update SeeAssist checkpoint ZIP "
            "as Kaggle Input, or the saved output with after_05000/."
        )

    directory = WORK / "seeassist_export_adapter"
    directory.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(archives[0]) as z:
        assert z.testzip() is None, "Checkpoint ZIP failed integrity check"
        for name in ("adapter_model.safetensors", "adapter_config.json"):
            matches = [
                n for n in z.namelist()
                if Path(n).name == name and Path(n).parent.name == "after_05000"
            ]
            if len(matches) != 1:
                raise RuntimeError("Expected one after_05000/" + name)
            with z.open(matches[0]) as src, (directory / name).open("wb") as dst:
                shutil.copyfileobj(src, dst)
    return directory


def main() -> None:
    import torch
    from safetensors import safe_open
    from transformers import AutoModelForImageTextToText, AutoProcessor

    if not ROOT.is_dir():
        raise RuntimeError("Run this in Kaggle with your saved model attached.")
    if not torch.cuda.is_available():
        raise RuntimeError("Enable the T4 GPU for merging the 3B model.")
    if shutil.disk_usage(WORK).free < 9_000_000_000:
        raise RuntimeError("Not enough Kaggle disk space for the merged model.")

    adapter = locate_adapter()
    config = json.loads((adapter / "adapter_config.json").read_text())
    if config.get("base_model_name_or_path") != BASE:
        raise RuntimeError("Wrong adapter base model; refusing to merge.")

    weights = adapter / "adapter_model.safetensors"
    with safe_open(str(weights), framework="pt", device="cpu") as f:
        names = list(f.keys())
    if len(names) != 140:
        raise RuntimeError(f"Unexpected adapter format: {len(names)} tensors.")

    # PEFT 0.21+ can reject Kaggle's optional, older torchao 0.10.
    peft_utils = importlib.import_module("peft.import_utils")
    lora_torchao = importlib.import_module("peft.tuners.lora.torchao")
    peft_utils.is_torchao_available = lambda: False
    lora_torchao.is_torchao_available = lambda: False
    from peft import PeftModel

    print("Loading original VLM with its vision components...", flush=True)
    processor = AutoProcessor.from_pretrained(BASE)
    base = AutoModelForImageTextToText.from_pretrained(
        BASE, dtype=torch.float16, device_map="auto"
    )

    print("Applying trained SeeAssist 5000-update LoRA...", flush=True)
    peft_model = PeftModel.from_pretrained(
        base, str(adapter), is_trainable=False
    )
    peft_model.eval()

    print("Merging adapter into base weights...", flush=True)
    merged = peft_model.merge_and_unload(safe_merge=True)
    merged.eval()

    DEST.mkdir(parents=True, exist_ok=True)
    merged.save_pretrained(
        str(DEST), safe_serialization=True, max_shard_size="2GB"
    )
    processor.save_pretrained(str(DEST))

    metadata = {
        "base_model": BASE,
        "trained_adapter": "SeeAssist_VQA_New5000_Latest after_05000",
        "experiment": "5,000 additional VizWiz-VQA optimizer updates",
        "historical_training_branch": "11,150 updates before this continuation",
        "adapter_sha256": hashlib.sha256(weights.read_bytes()).hexdigest(),
        "export": "merged HF fp16, NOT GGUF or an Android APK",
        "requires": "GGUF quantization AND compatible multimodal mmproj "
                    "and an Android inference runtime",
    }
    (DEST / "seeassist_export_metadata.json").write_text(
        json.dumps(metadata, indent=2), encoding="utf-8"
    )
    if not list(DEST.glob("*.safetensors")):
        raise RuntimeError("Export did not produce model weights.")

    print("MERGED FINE-TUNED MODEL SAVED:", DEST, flush=True)
    print("IMPORTANT: This is NOT yet the quantized Android model.", flush=True)
    print("Save a Kaggle version WITH OUTPUT before ending the session.", flush=True)


if __name__ == "__main__":
    main()
