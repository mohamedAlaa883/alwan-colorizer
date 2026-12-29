"""Build step: turn the published SIGGRAPH17 colourisation network into app/src/main/assets/model.onnx.

Model and code: https://github.com/richzhang/colorization (BSD-2-Clause),
Zhang et al., "Real-Time User-Guided Image Colorization with Learned Deep Priors", 2017.
"""
import os
import shutil
import sys

import numpy as np
import onnx
import onnxruntime as ort
import torch
from onnx import TensorProto, helper, numpy_helper

ROOT = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(ROOT, "colorization"))
from colorizers.siggraph17 import SIGGRAPHGenerator  # noqa: E402

WEIGHT_URLS = [
    "https://colorizers.s3.us-east-2.amazonaws.com/siggraph17-df00044c.pth",
    "https://huggingface.co/ckpt/colorization/resolve/main/siggraph17-df00044c.pth",
]
OUTPUT = os.path.join(ROOT, "app", "src", "main", "assets", "model.onnx")


def download(path):
    for url in WEIGHT_URLS:
        try:
            torch.hub.download_url_to_file(url, path, hash_prefix="df00044c")
            return
        except Exception as error:  # try the mirror
            print(f"download failed from {url}: {error}")
    sys.exit("could not download the model weights")


class Wrapped(torch.nn.Module):
    """Fixes the meaning of the three inputs, so the app only deals with L, hints and a 0/1 mask."""

    def __init__(self, network, mask_value):
        super().__init__()
        self.network = network
        self.mask_value = mask_value

    def forward(self, L, ab_hint, mask):
        return self.network(L, ab_hint, mask * self.mask_value)


def hint_gain(network, mask_value):
    """How much closer to a red hint the colour gets (bigger is better)."""
    lightness = torch.full((1, 1, 256, 256), 50.0)
    hint = torch.zeros(1, 2, 256, 256)
    mask = torch.zeros(1, 1, 256, 256)
    hint[:, 0, 124:132, 124:132] = 60.0
    hint[:, 1, 124:132, 124:132] = 40.0
    mask[:, :, 124:132, 124:132] = 1.0
    target = torch.tensor([60.0, 40.0])
    with torch.no_grad():
        plain = network(lightness, hint * 0, mask * 0)
        hinted = network(lightness, hint, mask * mask_value)
    before = torch.dist(plain[0, :, 120:136, 120:136].mean(dim=(1, 2)), target)
    after = torch.dist(hinted[0, :, 120:136, 120:136].mean(dim=(1, 2)), target)
    return float(before - after)


def run(path, lightness, hint, mask):
    session = ort.InferenceSession(path, providers=["CPUExecutionProvider"])
    return session.run(["ab"], {"L": lightness, "ab_hint": hint, "mask": mask})[0]


def store_as_float16(source, target):
    """Keep big weights as float16 (half the size); they are cast back to float32 when loading."""
    model = onnx.load(source)
    graph = model.graph
    weights, casts = [], []
    for initializer in graph.initializer:
        if initializer.data_type == TensorProto.FLOAT and int(np.prod(initializer.dims)) >= 1024:
            array = numpy_helper.to_array(initializer).astype(np.float16)
            half = numpy_helper.from_array(array, initializer.name + "__half")
            weights.append(half)
            casts.append(helper.make_node("Cast", [half.name], [initializer.name],
                                          to=TensorProto.FLOAT, name=initializer.name + "__cast"))
        else:
            copy = TensorProto()
            copy.CopyFrom(initializer)
            weights.append(copy)
    del graph.initializer[:]
    graph.initializer.extend(weights)
    nodes = casts + list(graph.node)
    del graph.node[:]
    graph.node.extend(nodes)
    onnx.save(model, target)


def main():
    weights = os.path.join(ROOT, "siggraph17.pth")
    download(weights)
    network = SIGGRAPHGenerator()
    network.load_state_dict(torch.load(weights, map_location="cpu"))
    network.eval()

    gains = {value: hint_gain(network, value) for value in (1.0, 110.0)}
    mask_value = max(gains, key=gains.get)
    print(f"hint response per mask value: {gains} -> using {mask_value}")
    if gains[mask_value] < 10:
        print("::warning::colour hints have a weak effect with this model")

    wrapped = Wrapped(network, mask_value).eval()
    example = (torch.rand(1, 1, 256, 256) * 100, torch.zeros(1, 2, 256, 256), torch.zeros(1, 1, 256, 256))
    full = os.path.join(ROOT, "model_float32.onnx")
    dynamic = {name: {2: "height", 3: "width"} for name in ("L", "ab_hint", "mask", "ab")}
    torch.onnx.export(wrapped, example, full, input_names=["L", "ab_hint", "mask"], output_names=["ab"],
                      dynamic_axes=dynamic, opset_version=13)

    # The app runs the model at 176 and 256, so check both against PyTorch.
    for size in (176, 256):
        lightness = torch.rand(1, 1, size, size) * 100
        hint = torch.zeros(1, 2, size, size)
        mask = torch.zeros(1, 1, size, size)
        hint[:, :, 40:47, 40:47] = 30.0
        mask[:, :, 40:47, 40:47] = 1.0
        with torch.no_grad():
            expected = wrapped(lightness, hint, mask).numpy()
        actual = run(full, lightness.numpy(), hint.numpy(), mask.numpy())
        worst = float(np.abs(actual - expected).max())
        print(f"size {size}: largest ONNX/PyTorch difference {worst:.4f}")
        assert actual.shape == (1, 2, size, size), actual.shape
        assert worst < 1.0, "ONNX export does not match PyTorch"

    os.makedirs(os.path.dirname(OUTPUT), exist_ok=True)
    half = os.path.join(ROOT, "model_float16.onnx")
    chosen = full
    try:
        store_as_float16(full, half)
        inputs = (lightness.numpy(), hint.numpy(), mask.numpy())
        worst = float(np.abs(run(half, *inputs) - run(full, *inputs)).max())
        print(f"float16 weights: largest difference {worst:.4f}")
        if worst < 4.0:
            chosen = half
    except Exception as error:
        print(f"::warning::could not shrink the model, keeping float32: {error}")
    shutil.copyfile(chosen, OUTPUT)
    print(f"model written: {OUTPUT} ({os.path.getsize(OUTPUT) / 1e6:.0f} MB)")


if __name__ == "__main__":
    main()
