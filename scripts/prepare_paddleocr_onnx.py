#!/usr/bin/env python3
# Copyright (C) 2026 Hleb Kukleuski <hlebkukleuskiprojectssupport@gmail.com>
#
# This program is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
#
# This program is distributed in the hope that it will be useful,
# but WITHOUT ANY WARRANTY; without even the implied warranty of
# MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
# GNU General Public License for more details.
#
# You should have received a copy of the GNU General Public License
# along with this program. If not, see <https://gnu.org>.

"""
Reproducible downloader & dictionary extractor for FullFileStudio's official Apache-2.0
PP-OCRv6 / PP-OCRv5 / PP-LCNet / paddleocr-hebrew ONNX assets (`app/src/main/assets/models/`).

Prerequisites:
    pip install pyyaml onnx onnxruntime numpy
"""

import argparse
import urllib.request
from pathlib import Path
from typing import Dict, List, Optional

PROJECT_ROOT = Path(__file__).resolve().parent.parent
ASSETS_MODELS_DIR = PROJECT_ROOT / "app" / "src" / "main" / "assets" / "models"
DET_DIR = ASSETS_MODELS_DIR / "det"
CLS_DIR = ASSETS_MODELS_DIR / "cls"
REC_DIR = ASSETS_MODELS_DIR / "rec"
TMP_DIR = PROJECT_ROOT / "build" / "paddle_export_tmp"

HF_PADDLE = "https://huggingface.co/PaddlePaddle"
HF_RIVOK = "https://huggingface.co/Rivok/paddleocr-hebrew/resolve/main"

ONNX_MODELS: List[Dict[str, str]] = [
    {
        "name": "ppocrv6_tiny_det",
        "onnx_url": f"{HF_PADDLE}/PP-OCRv6_tiny_det_onnx/resolve/main/inference.onnx",
        "output_onnx": str(DET_DIR / "ppocrv6_tiny_det.onnx"),
    },
    {
        "name": "textline_ori",
        "onnx_url": f"{HF_PADDLE}/PP-LCNet_x0_25_textline_ori_onnx/resolve/main/inference.onnx",
        "output_onnx": str(CLS_DIR / "textline_ori.onnx"),
    },
    {
        "name": "ppocrv6_small_rec",
        "onnx_url": f"{HF_PADDLE}/PP-OCRv6_small_rec_onnx/resolve/main/inference.onnx",
        "yml_url": f"{HF_PADDLE}/PP-OCRv6_small_rec_onnx/resolve/main/inference.yml",
        "output_onnx": str(REC_DIR / "ppocrv6_small_rec.onnx"),
        "output_dict": str(REC_DIR / "ppocrv6_small_dict.txt"),
    },
    {
        "name": "eslav_ppocrv5_rec",
        "onnx_url": f"{HF_PADDLE}/eslav_PP-OCRv5_mobile_rec_onnx/resolve/main/inference.onnx",
        "yml_url": f"{HF_PADDLE}/eslav_PP-OCRv5_mobile_rec_onnx/resolve/main/inference.yml",
        "output_onnx": str(REC_DIR / "eslav_ppocrv5_rec.onnx"),
        "output_dict": str(REC_DIR / "eslav_ppocrv5_dict.txt"),
    },
    {
        "name": "latin_ppocrv5_rec",
        "onnx_url": f"{HF_PADDLE}/latin_PP-OCRv5_mobile_rec_onnx/resolve/main/inference.onnx",
        "yml_url": f"{HF_PADDLE}/latin_PP-OCRv5_mobile_rec_onnx/resolve/main/inference.yml",
        "output_onnx": str(REC_DIR / "latin_ppocrv5_rec.onnx"),
        "output_dict": str(REC_DIR / "latin_ppocrv5_dict.txt"),
    },
    {
        "name": "arabic_ppocrv5_rec",
        "onnx_url": f"{HF_PADDLE}/arabic_PP-OCRv5_mobile_rec_onnx/resolve/main/inference.onnx",
        "yml_url": f"{HF_PADDLE}/arabic_PP-OCRv5_mobile_rec_onnx/resolve/main/inference.yml",
        "output_onnx": str(REC_DIR / "arabic_ppocrv5_rec.onnx"),
        "output_dict": str(REC_DIR / "arabic_ppocrv5_dict.txt"),
    },
    {
        "name": "hebrew_ppocrv5_rec",
        "onnx_url": f"{HF_RIVOK}/mobile-word/rec.onnx",
        "dict_url": f"{HF_RIVOK}/charset_v2f.txt",
        "output_onnx": str(REC_DIR / "hebrew_ppocrv5_rec.onnx"),
        "output_dict": str(REC_DIR / "hebrew_ppocrv5_dict.txt"),
    },
    {
        "name": "korean_ppocrv5_rec",
        "onnx_url": f"{HF_PADDLE}/korean_PP-OCRv5_mobile_rec_onnx/resolve/main/inference.onnx",
        "yml_url": f"{HF_PADDLE}/korean_PP-OCRv5_mobile_rec_onnx/resolve/main/inference.yml",
        "output_onnx": str(REC_DIR / "korean_ppocrv5_rec.onnx"),
        "output_dict": str(REC_DIR / "korean_ppocrv5_dict.txt"),
    },
    {
        "name": "el_ppocrv5_rec",
        "onnx_url": f"{HF_PADDLE}/el_PP-OCRv5_mobile_rec_onnx/resolve/main/inference.onnx",
        "yml_url": f"{HF_PADDLE}/el_PP-OCRv5_mobile_rec_onnx/resolve/main/inference.yml",
        "output_onnx": str(REC_DIR / "el_ppocrv5_rec.onnx"),
        "output_dict": str(REC_DIR / "el_ppocrv5_dict.txt"),
    },
    {
        "name": "devanagari_ppocrv5_rec",
        "onnx_url": f"{HF_PADDLE}/devanagari_PP-OCRv5_mobile_rec_onnx/resolve/main/inference.onnx",
        "yml_url": f"{HF_PADDLE}/devanagari_PP-OCRv5_mobile_rec_onnx/resolve/main/inference.yml",
        "output_onnx": str(REC_DIR / "devanagari_ppocrv5_rec.onnx"),
        "output_dict": str(REC_DIR / "devanagari_ppocrv5_dict.txt"),
    },
    {
        "name": "th_ppocrv5_rec",
        "onnx_url": f"{HF_PADDLE}/th_PP-OCRv5_mobile_rec_onnx/resolve/main/inference.onnx",
        "yml_url": f"{HF_PADDLE}/th_PP-OCRv5_mobile_rec_onnx/resolve/main/inference.yml",
        "output_onnx": str(REC_DIR / "th_ppocrv5_rec.onnx"),
        "output_dict": str(REC_DIR / "th_ppocrv5_dict.txt"),
    },
]


def download_file(url: str, dest: Path) -> None:
    dest.parent.mkdir(parents=True, exist_ok=True)
    print(f"[Download] {url} -> {dest}")
    urllib.request.urlretrieve(url, str(dest))


def extract_dict_from_yml(yml_path: Path, output_dict: Path) -> None:
    import yaml

    config = yaml.safe_load(yml_path.read_text(encoding="utf-8"))
    chars = (config.get("PostProcess") or {}).get("character_dict")
    if not chars:
        raise ValueError(f"No PostProcess.character_dict in {yml_path}")
    output_dict.parent.mkdir(parents=True, exist_ok=True)
    output_dict.write_text("\n".join(str(ch) for ch in chars) + "\n", encoding="utf-8")
    print(f"[OK] Extracted {output_dict.name} ({len(chars)} keys)")


def optimize_onnx_weight_fp16(onnx_path: Path, min_elems: int = 128) -> None:
    """Prunes dead Constant/initializer nodes, strips legacy BatchNorm `spatial`, and stores
    eligible FP32 weight tensors as FP16 + Cast(to=FLOAT) (constant-folded once by ORT at load)."""
    import numpy as np
    import onnx
    from onnx import TensorProto, helper, numpy_helper

    def collect_consumed(graph: onnx.GraphProto) -> set:
        used = {o.name for o in graph.output if o.name}
        for node in graph.node:
            for inp in node.input:
                if inp:
                    used.add(inp)
            for attr in node.attribute:
                if attr.type == onnx.AttributeProto.GRAPH:
                    used |= collect_consumed(attr.g)
                elif attr.type == onnx.AttributeProto.GRAPHS:
                    for sg in attr.graphs:
                        used |= collect_consumed(sg)
        return used

    def can_compress(arr: "np.ndarray") -> bool:
        if arr.ndim < 2 or arr.size < min_elems or not np.all(np.isfinite(arr)):
            return False
        if float(np.max(np.abs(arr))) > 60000.0:
            return False
        fp16 = arr.astype(np.float16)
        if not np.all(np.isfinite(fp16)):
            return False
        diff = arr - fp16.astype(np.float32)
        rmse = float(np.sqrt(np.mean(diff * diff)))
        rms_orig = float(np.sqrt(np.mean(arr * arr))) + 1e-8
        return (rmse / rms_orig) <= 3e-3

    model = onnx.load(str(onnx_path))
    graph = model.graph
    while True:
        used = collect_consumed(graph)
        kept = [n for n in graph.node if not (n.op_type == "Constant" and all(o not in used for o in n.output))]
        if len(kept) == len(graph.node):
            break
        del graph.node[:]
        graph.node.extend(kept)

    used = collect_consumed(graph)
    kept_inits = [i for i in graph.initializer if i.name in used]
    del graph.initializer[:]
    graph.initializer.extend(kept_inits)

    init_names = {i.name for i in graph.initializer}
    kept_inputs = [inp for inp in graph.input if inp.name not in init_names]
    del graph.input[:]
    graph.input.extend(kept_inputs)

    sensitive = set()
    for node in graph.node:
        if node.op_type in ("BatchNormalization", "LayerNormalization", "InstanceNormalization", "Resize", "ConstantOfShape"):
            sensitive.update(inp for inp in node.input if inp)

    converted = 0
    new_inits = []
    prepended_casts = []
    for init in graph.initializer:
        if init.data_type == TensorProto.FLOAT and init.name not in sensitive:
            arr = numpy_helper.to_array(init)
            if can_compress(arr):
                fp16_name = init.name + "__w_fp16"
                new_inits.append(numpy_helper.from_array(arr.astype(np.float16), name=fp16_name))
                prepended_casts.append(
                    helper.make_node("Cast", inputs=[fp16_name], outputs=[init.name], name=f"cast_fp16_{converted}", to=TensorProto.FLOAT)
                )
                converted += 1
                continue
        new_inits.append(init)

    rewritten = []
    for node in graph.node:
        if node.op_type == "Constant" and len(node.output) == 1 and node.output[0] not in sensitive:
            val_attr = next((a for a in node.attribute if a.name == "value" and a.type == onnx.AttributeProto.TENSOR), None)
            if val_attr is not None and val_attr.t.data_type == TensorProto.FLOAT:
                arr = numpy_helper.to_array(val_attr.t)
                if can_compress(arr):
                    out_name = node.output[0]
                    fp16_name = out_name + "__w_fp16"
                    new_inits.append(numpy_helper.from_array(arr.astype(np.float16), name=fp16_name))
                    rewritten.append(
                        helper.make_node("Cast", inputs=[fp16_name], outputs=[out_name], name=f"cast_fp16_{converted}", to=TensorProto.FLOAT)
                    )
                    converted += 1
                    continue
        if node.op_type == "BatchNormalization":
            kept_attrs = [a for a in node.attribute if a.name != "spatial"]
            if len(kept_attrs) != len(node.attribute):
                del node.attribute[:]
                node.attribute.extend(kept_attrs)
        rewritten.append(node)

    del graph.initializer[:]
    graph.initializer.extend(new_inits)
    del graph.node[:]
    graph.node.extend(prepended_casts)
    graph.node.extend(rewritten)

    if model.ir_version < 4:
        model.ir_version = 4
    for opset in model.opset_import:
        if (opset.domain == "" or opset.domain == "ai.onnx") and opset.version < 9:
            opset.version = 9

    onnx.checker.check_model(model)
    onnx.save(model, str(onnx_path))
    print(f"[FP16] {onnx_path.name}: {converted} weight tensors stored as FP16 ({onnx_path.stat().st_size / 1048576:.2f} MB)")


def verify_onnx_session(onnx_path: Path) -> None:
    try:
        import onnxruntime as ort

        sess = ort.InferenceSession(str(onnx_path), providers=["CPUExecutionProvider"])
        inp = sess.get_inputs()[0]
        out = sess.get_outputs()[0]
        print(f"[Verify] {onnx_path.name}: {inp.name}{inp.shape} -> {out.name}{out.shape}")
    except ImportError:
        pass


def fetch_all(force: bool, skip_fp16: bool = False) -> None:
    for spec in ONNX_MODELS:
        out_onnx = Path(spec["output_onnx"])
        out_dict: Optional[Path] = Path(spec["output_dict"]) if "output_dict" in spec else None

        downloaded = False
        if force or not out_onnx.exists():
            download_file(spec["onnx_url"], out_onnx)
            downloaded = True
        else:
            print(f"[Skip] {out_onnx.name} already exists")

        if downloaded and not skip_fp16:
            optimize_onnx_weight_fp16(out_onnx)

        if out_dict is not None and (force or not out_dict.exists()):
            if "yml_url" in spec:
                yml_tmp = TMP_DIR / f"{spec['name']}.yml"
                download_file(spec["yml_url"], yml_tmp)
                extract_dict_from_yml(yml_tmp, out_dict)
            elif "dict_url" in spec:
                download_file(spec["dict_url"], out_dict)

        verify_onnx_session(out_onnx)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--force", action="store_true", help="re-download files that already exist")
    parser.add_argument("--no-fp16", action="store_true", help="keep downloaded weights in FP32 without FP16 compression")
    args = parser.parse_args()

    DET_DIR.mkdir(parents=True, exist_ok=True)
    CLS_DIR.mkdir(parents=True, exist_ok=True)
    REC_DIR.mkdir(parents=True, exist_ok=True)
    TMP_DIR.mkdir(parents=True, exist_ok=True)
    fetch_all(args.force, skip_fp16=args.no_fp16)


if __name__ == "__main__":
    main()
