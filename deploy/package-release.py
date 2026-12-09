#!/usr/bin/env python3
"""Package the current runnable JAR and web assets; never include local credentials."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import tarfile
import tempfile

ROOT = Path(__file__).resolve().parents[1]
CONFIG_FILES = (
    'Dockerfile', '.dockerignore', '.env.example', 'compose.yml',
    'nginx.conf', 'demo-images.conf', 'trusted-proxy.default.conf',
    'init-env.sh', 'init-images.sh', 'README.md',
)
IMAGE_SUFFIXES = {'.png', '.jpg', '.jpeg', '.gif', '.webp', '.svg', '.ico', '.avif'}
FRONTEND_NOTICE_FILES = {'vendor/licenses/vue-2.5.16.txt', 'vendor/licenses/element-ui.txt'}


def copy_tree(source, destination, images_only=False):
    for file in sorted(source.rglob('*')):
        if not file.is_file() or file.is_symlink():
            continue
        relative = file.relative_to(source)
        if any(part.startswith('.') or part in {'node_modules', 'tests'} for part in relative.parts):
            continue
        if images_only and file.suffix.lower() not in IMAGE_SUFFIXES:
            continue
        if not images_only and file.suffix.lower() not in {
            '.html', '.js', '.css', '.json', '.woff', '.woff2', '.ttf', *IMAGE_SUFFIXES
        } and relative.as_posix() not in FRONTEND_NOTICE_FILES:
            continue
        target = destination / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(file, target)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, default=ROOT / 'target/citymate-cloud-release.tar.gz')
    parser.add_argument('--images-dir', type=Path, help='Optional licensed seed images directory.')
    args = parser.parse_args()
    jar = ROOT / 'target/citymate-0.0.1-SNAPSHOT.jar'
    if not jar.is_file():
        parser.error('Build the current Java project with Maven package first.')
    inputs = [ROOT / 'pom.xml', *ROOT.glob('src/main/**/*')]
    if any(p.is_file() and p.stat().st_mtime > jar.stat().st_mtime for p in inputs):
        parser.error('JAR predates current source/configuration. Rebuild before packaging.')
    if args.images_dir is not None and not args.images_dir.is_dir():
        parser.error(f'Initial image directory is missing: {args.images_dir}')
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='citymate-cloud-package-') as temporary:
        bundle = Path(temporary) / 'citymate-cloud'
        bundle.mkdir()
        for name in CONFIG_FILES:
            source = ROOT / 'deploy' / name
            target = bundle / name
            if source.suffix == '.sh':
                target.write_bytes(source.read_bytes().replace(b'\r\n', b'\n'))
                shutil.copymode(source, target)
            else:
                shutil.copy2(source, target)
        shutil.copy2(jar, bundle / 'app.jar')
        shutil.copy2(ROOT / 'src/main/resources/db/hmdp.sql', bundle / 'hmdp.sql')
        (bundle / 'frontend').mkdir()
        (bundle / 'images').mkdir()
        copy_tree(ROOT / 'frontend', bundle / 'frontend')
        if args.images_dir is not None:
            copy_tree(args.images_dir, bundle / 'images', images_only=True)
        manifest = {
            p.relative_to(bundle).as_posix(): hashlib.sha256(p.read_bytes()).hexdigest()
            for p in sorted(bundle.rglob('*')) if p.is_file()
        }
        (bundle / 'manifest.json').write_text(
            json.dumps(manifest, ensure_ascii=False, indent=2) + '\n', encoding='utf-8'
        )
        # Explicit config whitelist and tree filter exclude .env, private keys and dev logs.
        with tarfile.open(args.output, 'w:gz') as archive:
            archive.add(bundle, arcname='citymate-cloud', recursive=True)
    print(args.output.resolve())
    print('SHA256:', hashlib.sha256(args.output.read_bytes()).hexdigest())
    print('Bytes:', args.output.stat().st_size)


if __name__ == '__main__':
    main()
