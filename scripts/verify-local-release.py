"""Validate a staged executable JAR against the current resources and a previous JAR, if supplied."""

import argparse
import hashlib
import json
from pathlib import Path
import zipfile


ROOT = Path(__file__).resolve().parents[1]
CLASSES = 'BOOT-INF/classes/'
MIGRATIONS = CLASSES + 'db/migration/'
MAIN_CLASS = 'com.citymate.CityMateApplication'
JAVA_8_MAJOR = 52


def migrations(bundle):
    return {
        entry.filename: bundle.read(entry)
        for entry in bundle.infolist()
        if entry.filename.startswith(MIGRATIONS) and not entry.is_dir()
    }


def verify_release(folder):
    jar = folder / 'release.jar'
    with zipfile.ZipFile(jar) as bundle:
        entries = bundle.namelist()
        names = set(entries)
        if len(entries) != len(names):
            raise ValueError('Duplicate archive entries')
        if any(Path(name).name == '.env' for name in names):
            raise ValueError('JAR contains a local .env file')
        if any('RequestStageProbe' in name or name.endswith('IntegrationTest.class') for name in names):
            raise ValueError('JAR contains a test probe or integration test')
        if any(name.startswith(CLASSES + 'com/hmdp/') and name.endswith('.class') for name in names):
            raise ValueError('JAR still contains legacy application classes; rebuild from clean output')

        manifest = bundle.read('META-INF/MANIFEST.MF').decode().splitlines()
        main_entry = CLASSES + MAIN_CLASS.replace('.', '/') + '.class'
        if ('Main-Class: org.springframework.boot.loader.JarLauncher' not in manifest
                or f'Start-Class: {MAIN_CLASS}' not in manifest or main_entry not in names):
            raise ValueError('JAR is missing the CityMate executable entry point')

        classes = sorted(name for name in names if name.startswith(CLASSES) and name.endswith('.class'))
        for name in classes:
            with bundle.open(name) as entry:
                header = entry.read(8)
            if (len(header) != 8 or header[:4] != bytes.fromhex('cafebabe')
                    or int.from_bytes(header[6:8], 'big') != JAVA_8_MAJOR):
                raise ValueError(f'Expected a Java 8 class: {name}')

        resource_root = ROOT / 'src/main/resources'
        resources = {}
        for source in sorted(path for path in resource_root.rglob('*') if path.is_file()):
            relative = source.relative_to(resource_root).as_posix()
            body = bundle.read(CLASSES + relative)
            if body != source.read_bytes():
                raise ValueError(f'Packaged resource differs from current source: {relative}')
            resources[relative] = hashlib.sha256(body).hexdigest()

        current = migrations(bundle)
        baseline_jar = folder / 'previous.jar'
        existing_migrations = {}
        if baseline_jar.exists():
            with zipfile.ZipFile(baseline_jar) as previous:
                existing_migrations = migrations(previous)
            if not existing_migrations:
                raise ValueError('Previous JAR has no Flyway migrations to compare')
            for name, contents in existing_migrations.items():
                if name not in current:
                    raise ValueError(f'Previously packaged migration is missing: {name}')
                if contents != current[name]:
                    raise ValueError(f'Previously packaged migration has changed: {name}')

    metadata = dict(
        jarSha256=hashlib.sha256(jar.read_bytes()).hexdigest(),
        jarSizeBytes=jar.stat().st_size,
        applicationClassCount=len(classes),
        javaClassMajorVersion=JAVA_8_MAJOR,
        resources=resources,
        envFileAbsent=True,
        testProbeAbsent=True,
        migrationsUnchangedFromPrevious=baseline_jar.exists(),
        previousMigrationCount=len(existing_migrations),
        addedMigrations=(
            sorted(name.removeprefix(MIGRATIONS) for name in current.keys() - existing_migrations.keys())
            if existing_migrations else []
        ),
    )
    (folder / 'artifact.json').write_text(json.dumps(metadata, indent=2) + '\n', encoding='utf-8')
    print('CityMate JAR verified: executable entry point, Java 8 classes and current resources.')
    if existing_migrations:
        print('Previous migrations verified. New migrations:', len(metadata['addedMigrations']))
    else:
        print('Previous migration comparison skipped: no previous JAR supplied.')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('folder', type=Path, help='Staging directory under target/local-releases')
    folder = parser.parse_args().folder.resolve()
    staging = ROOT / 'target/local-releases'
    if staging not in folder.parents:
        parser.error('Staging directory must be under target/local-releases')
    try:
        verify_release(folder)
    except (OSError, KeyError, ValueError, zipfile.BadZipFile) as error:
        parser.exit(1, f'JAR verification failed: {error}\n')


if __name__ == '__main__':
    main()
