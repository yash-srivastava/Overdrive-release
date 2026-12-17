"""Reproducible YOLO26 -> LiteRT export in the shipped asset's format.

The shipped models/yolo26n.tflite is an onnx2tf conversion: float32 NHWC input,
end-to-end [1, 300, 6] output, dynamic-range quantization (INT8 weights, float
activations). This script rebuilds that recipe for any input size:

    Ultralytics weights -> ONNX (NMS-free end-to-end head) -> onnx2tf -odrqt

python3 -I export.py --weights yolo26n.pt --imgsz 320 --out-dir OUT --sample-images DIR
python3 -I export.py ... --imgsz 480x640     (height x width, a rectangular input)

onnx2tf runs a dummy inference on 20 sample images during conversion. The images
it used to download are gone, so they come from --sample-images (any JPEG/PNG,
first 20 in name order). Writes OUT/yolo26n_<imgsz>.tflite plus a manifest with
tool versions and SHA-256.

This is the only tool kept in-repo: it reproduces the shipped detector asset
and nothing else depends on it. The offline evaluation and on-car benchmark
harness built around it lives in the fork branch `tools/yolo-eval`.
"""
import argparse
import glob
import hashlib
import importlib.metadata
import json
import os
import shutil
import sys

import cv2
import numpy as np

ONNX2TF_SAMPLE = 'calibration_image_sample_data_20x128x128x3_float32.npy'
SAMPLE_COUNT, SAMPLE_SIDE = 20, 128


def sha256(path):
    digest = hashlib.sha256()
    with open(path, 'rb') as f:
        for chunk in iter(lambda: f.read(1 << 20), b''):
            digest.update(chunk)
    return digest.hexdigest()


def write_sample_npy(image_dir, dest):
    paths = sorted(glob.glob(os.path.join(image_dir, '*.jpg')) + glob.glob(os.path.join(image_dir, '*.png')))
    if len(paths) < SAMPLE_COUNT:
        raise SystemExit(f'need at least {SAMPLE_COUNT} images in {image_dir}, found {len(paths)}')
    images = []
    for path in paths[:SAMPLE_COUNT]:
        bgr = cv2.imread(path, cv2.IMREAD_COLOR)
        if bgr is None:
            raise SystemExit(f'cannot read {path}')
        rgb = cv2.cvtColor(cv2.resize(bgr, (SAMPLE_SIDE, SAMPLE_SIDE), interpolation=cv2.INTER_AREA), cv2.COLOR_BGR2RGB)
        images.append(rgb.astype(np.float32) / np.float32(255))
    np.save(dest, np.stack(images))
    return [os.path.basename(p) for p in paths[:SAMPLE_COUNT]]


def parse_imgsz(text):
    """'320' -> 320; '480x640' -> [480, 640] (height, width), as Ultralytics takes it."""
    parts = [int(p) for p in text.lower().split('x')]
    if len(parts) == 1:
        return parts[0]
    if len(parts) == 2:
        return parts
    raise argparse.ArgumentTypeError(f'imgsz must be N or HxW, got {text}')


def export_onnx(weights, imgsz, dest):
    from ultralytics import YOLO
    produced = YOLO(weights).export(format='onnx', imgsz=imgsz, nms=False, opset=17, simplify=True)
    shutil.move(produced, dest)


def convert_drq(onnx_path, work_dir):
    import onnx2tf
    onnx2tf.convert(input_onnx_file_path=onnx_path, output_folder_path=work_dir,
                    output_dynamic_range_quantized_tflite=True, output_signaturedefs=True,
                    non_verbose=True)
    matches = glob.glob(os.path.join(work_dir, '*_dynamic_range_quant.tflite'))
    if len(matches) != 1:
        raise SystemExit(f'expected one dynamic-range model in {work_dir}, found {matches}')
    return matches[0]


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--weights', required=True)
    parser.add_argument('--imgsz', type=parse_imgsz, required=True)
    parser.add_argument('--out-dir', required=True)
    parser.add_argument('--sample-images', required=True)
    args = parser.parse_args()

    args.weights = os.path.abspath(args.weights)  # the conversion below changes directory
    out_dir = os.path.abspath(args.out_dir)
    tag = 'x'.join(map(str, args.imgsz)) if isinstance(args.imgsz, list) else str(args.imgsz)
    work_dir = os.path.join(out_dir, f'work_{tag}')
    os.makedirs(work_dir, exist_ok=True)
    samples = write_sample_npy(args.sample_images, os.path.join(work_dir, ONNX2TF_SAMPLE))

    onnx_path = os.path.join(work_dir, f'yolo26n_{tag}.onnx')
    export_onnx(os.path.abspath(args.weights), args.imgsz, onnx_path)
    os.chdir(work_dir)  # onnx2tf reads its sample file from the working directory
    tflite = convert_drq(onnx_path, os.path.join(work_dir, 'tf'))

    final = os.path.join(out_dir, f'yolo26n_{tag}.tflite')
    shutil.copyfile(tflite, final)
    versions = {name: importlib.metadata.version(name)
                for name in ('ultralytics', 'torch', 'onnx', 'onnxslim', 'onnx2tf', 'tensorflow', 'numpy')}
    manifest = {
        'model': os.path.basename(final), 'bytes': os.path.getsize(final), 'sha256': sha256(final),
        'imgsz': args.imgsz, 'weights': os.path.basename(args.weights), 'weights_sha256': sha256(args.weights),
        'recipe': 'ultralytics onnx(nms=False, opset=17, simplify) -> onnx2tf dynamic_range_quant',
        'sample_images': samples, 'python': sys.version.split()[0], 'versions': versions,
    }
    with open(os.path.join(out_dir, f'yolo26n_{tag}.json'), 'w') as f:
        json.dump(manifest, f, indent=2)
    print(json.dumps(manifest, indent=2))


if __name__ == '__main__':
    main()
