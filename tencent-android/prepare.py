"""Prepare the two pinned Android dependencies without committing binaries."""
import argparse
from hashlib import sha256
from io import BytesIO
from pathlib import Path
from urllib.request import urlopen
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parent
AAR = Path('android/app/libs/onnxruntime-android-1.20.0.aar')
REC = Path('android/app/src/main/assets/rec.onnx')
AAR_URL = ('https://repo.maven.apache.org/maven2/com/microsoft/onnxruntime/'
           'onnxruntime-android/1.20.0/onnxruntime-android-1.20.0.aar')
WHEEL_URL = ('https://files.pythonhosted.org/packages/ba/12/'
             '1e5497183bdbe782dbb91bad1d0d2297dba4d2831b2652657f7517bfc6df/'
             'rapidocr_onnxruntime-1.4.4-py3-none-any.whl')
WHEEL_HASH = '971d7d5f223a7a808662229df1ef69893809d8457d834e6373d3854bc1782cbf'
HASHES = {
    AAR: '07a8f71ef890afed8c6087a56220e6d558a492804276ee2dd7cb7f6262242027',
    REC: '48fc40f24f6d2a207a2b1091d3437eb3cc3eb6b676dc3ef9c37384005483683b',
}


def verify(name, data, expected):
    if sha256(data).hexdigest() != expected:
        raise SystemExit(f'Unexpected SHA-256: {name}; no replacement written')
    return data


def fetch(path):
    with urlopen(AAR_URL if path == AAR else WHEEL_URL, timeout=90) as response:
        data = response.read()
    if path == AAR:
        return data
    with ZipFile(BytesIO(verify('RapidOCR wheel', data, WHEEL_HASH))) as archive:
        model, = [name for name in archive.namelist() if name.endswith('/ch_PP-OCRv4_rec_infer.onnx')]
        return archive.read(model)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--from-local', type=Path, help='Offline project root containing android/app/...')
    args = parser.parse_args()
    for path, digest in HASHES.items():
        target = ROOT / path
        if target.exists():
            verify(path, target.read_bytes(), digest)
        else:
            data = (args.from_local / path).read_bytes() if args.from_local else fetch(path)
            verify(path, data, digest)
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
        print(f'OK  {path}')


if __name__ == '__main__':
    main()
