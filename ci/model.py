"""Generate calibration samples and QNN backend settings for the selected HTP targets."""
import json
import os
from pathlib import Path
import subprocess

GROUPS = {
    "elite": {"SM8750": ("V79", 69), "SM8850": ("V81", 87)},
    "gen6": {"SM8950": ("V85", 113), "SM8975": ("V85", 103)},
}
TARGETS = GROUPS[os.getenv("FRAMEGEN_GROUP", "elite")]
GRAPH = "D_unet_v3bs_nomv_1080p"


def config(folder, arch, soc):
    folder.mkdir(parents=True, exist_ok=True)
    backend = folder / "htp_backend.json"
    backend.write_text(json.dumps({
        "graphs": [{"graph_names": [GRAPH], "vtcm_mb": 0, "O": 3}],
        "devices": [{"dsp_arch": arch.lower(), "soc_id": soc,
                     "pd_session": "unsigned", "device_id": 0}]
    }))
    (folder / "convert.json").write_text(json.dumps({"backend_extensions": {
        "shared_library_path": "libQnnHtpNetRunExtensions.so",
        "config_file_path": str(backend.absolute())}}))


def calibrate():
    import numpy as np
    import onnx
    model = onnx.load(GRAPH + ".onnx")
    onnx.checker.check_model(model)
    tensor, = model.graph.input
    assert tensor.name == "input"
    assert [d.dim_value for d in tensor.type.tensor_type.shape.dim] == [1, 6, 1080, 1920]
    # Bootstrap calibration, not the original paper's Vimeo training distribution.
    # Use adjacent pairs sampled throughout each shot. Never use these clips for scoring.
    samples = []
    for clip in ("crowd_run.mp4", "old_town_cross.mp4"):
        for frame in (0, 16, 32, 48, 64, 80):
            raw = subprocess.check_output([
                "ffmpeg", "-v", "error", "-i", clip, "-vf", f"select=gte(n\\,{frame})",
                "-vsync", "0", "-frames:v", "2", "-pix_fmt", "rgb24",
                "-f", "rawvideo", "pipe:1"])
            if not raw:
                continue
            pixels = np.frombuffer(raw, dtype=np.uint8)
            if pixels.size != 2 * 1080 * 1920 * 3:
                continue
            image = pixels.reshape(2, 1080, 1920, 3).transpose(0, 3, 1, 2)
            name = Path(f"pair{len(samples)}.raw").absolute()
            (image.astype(np.float32) / 255).tofile(name)
            samples.append(str(name))
    if len(samples) < 4:
        raise RuntimeError("Insufficient calibration samples")
    Path("input_list.txt").write_text("\n".join(samples) + "\n")


if __name__ == "__main__":
    calibrate()
    with open("targets.txt", "w") as out:
        for model, (arch, soc) in TARGETS.items():
            config(Path(model), arch, soc)
            print(model, arch, file=out)
