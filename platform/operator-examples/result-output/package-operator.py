"""将 Maven 生成的普通 JAR 和包声明打包，输出本轮精确 ZIP 摘要。"""
from hashlib import sha256
from pathlib import Path
from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED

root = Path(__file__).resolve().parent
package = root / "package"
target = root / "target"
archive = target / "result-output.zip"
files = {p.relative_to(package).as_posix(): p for p in package.rglob("*") if p.is_file()}
files["backend/operator.jar"] = target / "result-output-operator-0.1.0-SNAPSHOT.jar"
with ZipFile(archive, "w") as output:
    for name, path in sorted(files.items()):
        output.writestr(ZipInfo(name, (2026, 1, 1, 0, 0, 0)), path.read_bytes(), ZIP_DEFLATED)
print(f"{archive} sha256:{sha256(archive.read_bytes()).hexdigest()}")
