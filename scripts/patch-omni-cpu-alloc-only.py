#!/usr/bin/env python3
"""Build-layer patch: make MoE-SSD expert slots work on the CPU backend.

Why: llama.cpp-omni's MoE-SSD path (LES) needs an "alloc-only" buffer type for the
stripped expert tensors. Upstream only exposes `ggml_backend_dev_buffer_type_alloc_only`
on Metal. A plain `ggml_backend_cpu_buffer_type()` fallback is not enough: the CPU buft
is the device default, so `llama_model::load_tensors` wraps it into the read-only mmap
window (`is_default_buft`), and `llama_moe_slot` then rejects the slot as not
CPU-addressable.

The patch copies the pristine snapshot into a build directory (never touching
third_party/llama.cpp-omni) and:
  1. registers a CPU alloc-only buft that reuses the CPU allocation iface but has a
     distinct buffer-type identity (so it is not mmap-wrapped) and stays host;
  2. resolves that buft explicitly for expert-tensor synthesis when the backend's
     device list has no alloc-only entry (CPU-only devices).

Usage:
  python scripts/patch-omni-cpu-alloc-only.py [dst]

Default dst: build/llama-omni-alloc
"""

import os
import shutil
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, "third_party", "llama.cpp-omni")
DST = os.path.abspath(sys.argv[1]) if len(sys.argv) > 1 else os.path.join(ROOT, "build", "llama-omni-alloc")
MARKER = ".aih-alloc-only-patch"

CPU_REL = os.path.join("ggml", "src", "ggml-cpu", "ggml-cpu.cpp")
MODEL_REL = os.path.join("src", "llama-model.cpp")

IGNORE = shutil.ignore_patterns(".git", ".cxx", "build", "cmake-build-*")


def copy_snapshot():
    if os.path.isdir(os.path.join(DST, "ggml")):
        return
    print(f"[patch] copying snapshot -> {DST}")
    shutil.copytree(SRC, DST, ignore=IGNORE)


def pristine_text(rel):
    """Return pristine text, restoring from the snapshot if this file was patched before."""
    path = os.path.join(DST, rel)
    with open(path, "r", encoding="utf-8") as f:
        text = f.read()
    if "AIH build-layer patch" in text:
        shutil.copy2(os.path.join(SRC, rel), path)
        with open(path, "r", encoding="utf-8") as f:
            text = f.read()
    return path, text


def patch_cpu_backend():
    path, text = pristine_text(CPU_REL)
    if MARKER in text:
        raise SystemExit("failed to restore pristine cpu backend source")
    if ".aih-alloc-only-patch" in text:
        print("[patch] cpu backend already patched")
        return

    anchor_wrapper = "static void * ggml_backend_cpu_get_proc_address"
    if anchor_wrapper not in text:
        raise SystemExit("anchor for proc function not found")

    wrapper = (
        "// AIH build-layer patch: MoE-SSD expert tensors must live in heap memory, not in\n"
        "// the read-only mmap window. Returning the default CPU buft would be mmap-wrapped\n"
        "// by llama_model::load_tensors (is_default_buft), so return a distinct buft that\n"
        "// reuses the CPU allocation iface but keeps its own identity.\n"
        "static ggml_backend_buffer_type_t ggml_backend_cpu_buffer_type_alloc_only(size_t device) {\n"
        "    GGML_UNUSED(device);\n"
        "    static struct ggml_backend_buffer_type buft = [] {\n"
        "        struct ggml_backend_buffer_type b = *ggml_backend_cpu_buffer_type();\n"
        "        b.iface.get_name = [](ggml_backend_buffer_type_t) -> const char * {\n"
        "            return \"CPU_alloc_only\";\n"
        "        };\n"
        "        return b;\n"
        "    }();\n"
        "    return &buft;\n"
        "}\n\n"
    )
    text = text.replace(anchor_wrapper, wrapper + anchor_wrapper, 1)

    anchor_case = "        return (void *)ggml_backend_cpu_set_threadpool;\n    }"
    patched_case = (
        "        return (void *)ggml_backend_cpu_set_threadpool;\n"
        "    }\n"
        "    if (strcmp(name, \"ggml_backend_dev_buffer_type_alloc_only\") == 0) { // .aih-alloc-only-patch\n"
        "        return (void *) ggml_backend_cpu_buffer_type_alloc_only;\n"
        "    }"
    )
    if anchor_case not in text:
        raise SystemExit("anchor for proc cases not found")
    text = text.replace(anchor_case, patched_case, 1)

    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write(text)
    print(f"[patch] patched {path}")


def patch_llama_model():
    path, text = pristine_text(MODEL_REL)
    anchor = (
        "    const auto it = dev ? pimpl->alloc_only_buft.find(dev) : pimpl->alloc_only_buft.end();\n"
        "    if (it == pimpl->alloc_only_buft.end()) {\n"
        "        throw std::runtime_error(format(\n"
        "            \"%s: backend has no alloc-only buft, cannot synthesize stripped expert tensor '%s'\",\n"
        "            __func__, tn.str().c_str()));\n"
        "    }\n\n"
        "    return ml.create_tensor_alloc(hparams, it->second, tn.str(), ne, type);"
    )
    replacement = (
        "    const auto it = dev ? pimpl->alloc_only_buft.find(dev) : pimpl->alloc_only_buft.end();\n"
        "    ggml_backend_buffer_type_t buft = it != pimpl->alloc_only_buft.end() ? it->second : nullptr;\n"
        "    if (!buft) {\n"
        "        // AIH build-layer patch: CPU-only backends have no alloc-only entry because\n"
        "        // load_tensors only iterates offload devices. Resolve the CPU device's buft\n"
        "        // explicitly; it is host-addressable and not the mmap-wrapped default.\n"
        "        ggml_backend_dev_t cpu_dev = ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU);\n"
        "        buft = cpu_dev ? make_alloc_only_buft(cpu_dev) : nullptr;\n"
        "    }\n"
        "    if (!buft) {\n"
        "        throw std::runtime_error(format(\n"
        "            \"%s: backend has no alloc-only buft, cannot synthesize stripped expert tensor '%s'\",\n"
        "            __func__, tn.str().c_str()));\n"
        "    }\n\n"
        "    return ml.create_tensor_alloc(hparams, buft, tn.str(), ne, type);"
    )
    if anchor not in text:
        raise SystemExit("anchor for create_expert_tensor_from_manifest not found")
    text = text.replace(anchor, replacement, 1)
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write(text)
    print(f"[patch] patched {path}")


if __name__ == "__main__":
    copy_snapshot()
    patch_cpu_backend()
    patch_llama_model()
    print(DST)
