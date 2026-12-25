import numpy as np, onnx, onnxruntime, torch


def export(net, path, size, meta):
    """Writes a self-contained ONNX file with a free batch size and checks that it agrees with PyTorch."""
    net = net.eval()
    x = torch.rand(2, 3, size, size) * 2 - 1
    torch.onnx.export(net, (x,), path, input_names=["image"], output_names=["out"], dynamo=True, external_data=False,
                      dynamic_shapes=({0: torch.export.Dim("batch", min=1, max=256)},), opset_version=18, verbose=False)
    m = onnx.load(path)
    for k, v in {"input_size": size, **meta}.items():
        p = m.metadata_props.add()
        p.key, p.value = k, ",".join(f"{t:.5f}" for t in v) if isinstance(v, (list, tuple)) else str(v)
    onnx.save(m, path)
    x = torch.rand(5, 3, size, size) * 2 - 1
    got = onnxruntime.InferenceSession(path, providers=["CPUExecutionProvider"]).run(None, {"image": x.numpy()})[0]
    with torch.no_grad():
        worst = np.abs(got - net(x).numpy()).max()
    assert worst < 1e-3, worst
    print(f"wrote {path}; differs from PyTorch by at most {worst:.1e}")
