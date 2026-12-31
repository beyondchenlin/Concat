# SPDX-License-Identifier: AGPL-3.0-or-later
"""M0 one-shot local image worker. No hub requests or remote custom code."""
import json
import os
from pathlib import Path
import sys
import time


def offline(event, args):
    if event in {"socket.connect", "socket.getaddrinfo", "socket.sendto"}:
        raise PermissionError("M0 image worker has no network access via Python sockets")


def run(model, output, prompt):
    start = time.monotonic()
    os.environ.update(HF_HUB_OFFLINE="1", TRANSFORMERS_OFFLINE="1", HF_HUB_DISABLE_TELEMETRY="1")
    sys.addaudithook(offline)
    import torch
    from diffusers import StableDiffusionPipeline

    torch.cuda.reset_peak_memory_stats()
    pipe = StableDiffusionPipeline.from_pretrained(
        model, local_files_only=True, torch_dtype=torch.float16, variant="fp16",
        use_safetensors=True, low_cpu_mem_usage=True
    ).to("cuda")
    pipe.set_progress_bar_config(disable=True)
    torch.cuda.synchronize()
    ready = time.monotonic()
    result = pipe(prompt, width=768, height=512, num_inference_steps=25, guidance_scale=7.5,
                  generator=torch.Generator(device="cuda").manual_seed(42))
    torch.cuda.synchronize()
    if result.nsfw_content_detected != [False]:
        raise RuntimeError("image was not cleared for the test")
    image = result.images[0]
    if image.size != (768, 512) or image.convert("L").getextrema()[1] < 10:
        raise ValueError("invalid image")
    image.save(output)
    info = dict(device=torch.cuda.get_device_name(), torch=torch.__version__,
                startupS=round(ready-start, 3), generateAndSaveS=round(time.monotonic()-ready, 3),
                allocatedPeakMiB=round(torch.cuda.max_memory_allocated()/1048576, 1),
                reservedPeakMiB=round(torch.cuda.max_memory_reserved()/1048576, 1),
                workflow="SD 1.5 fp16 / 768x512 / 25 steps / CFG 7.5 / seed 42",
                revision=(model / "revision.txt").read_text().strip())
    output.with_suffix(".json").write_text(json.dumps(info, indent=2))


if __name__ == "__main__":
    run(Path(sys.argv[1]), Path(sys.argv[2]), sys.argv[3])
