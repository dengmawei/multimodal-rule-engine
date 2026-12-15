"""Build the uploadable archive from the plain Maven JAR and packaged UI."""
from hashlib import sha256
from argparse import ArgumentParser
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo


root = Path(__file__).resolve().parent
target = root / "target"
jar = target / "period-aggregate-operator-0.1.0-SNAPSHOT.jar"
parser = ArgumentParser(description=__doc__)
parser.add_argument("--output", type=Path, default=target / "period-aggregate-operator.zip")
archive = parser.parse_args().output
package = root / "package"
entries = {
    file.relative_to(package).as_posix(): file.read_bytes()
    for file in package.rglob("*")
    if file.is_file()
}
entries["backend/operator.jar"] = jar.read_bytes()
with ZipFile(archive, "w") as output:
    for name, data in sorted(entries.items()):
        entry = ZipInfo(name, date_time=(2026, 1, 1, 0, 0, 0))
        entry.compress_type = ZIP_DEFLATED
        output.writestr(entry, data)
print(f"{archive} sha256:{sha256(archive.read_bytes()).hexdigest()}")
