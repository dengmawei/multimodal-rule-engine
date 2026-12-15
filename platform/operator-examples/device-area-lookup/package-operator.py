"""打包 Maven 生成的普通 JAR、配置契约与完整离线页面，输出供正式上传的摘要。"""
from argparse import ArgumentParser
from hashlib import sha256
import json
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo


def write_package(path, entries):
    with ZipFile(path, "w") as output:
        for name, data in sorted(entries.items()):
            info = ZipInfo(name, date_time=(2026, 1, 1, 0, 0, 0))
            info.compress_type = ZIP_DEFLATED
            output.writestr(info, data)
    print(f"{path} sha256:{sha256(path.read_bytes()).hexdigest()}")


def json_bytes(data):
    return json.dumps(data, ensure_ascii=False, indent=2).encode("utf-8")


def main():
    root = Path(__file__).resolve().parent
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=root / "target/device-area-lookup.zip")
    parser.add_argument("--jar", type=Path, default=root / "target/device-area-lookup-operator-0.1.0-SNAPSHOT.jar")
    args = parser.parse_args()
    package = root / "package"
    entries = {p.relative_to(package).as_posix(): p for p in package.rglob("*") if p.is_file()}
    # 配置控件沿用已经在工作台使用的同一套宿主桥接。ZIP 自包含，部署无跨包依赖。
    for name in ("bridge.js", "config.css"):
        entries["frontend/" + name] = root.parent / "grid-alignment/frontend" / name
    entries["backend/operator.jar"] = args.jar
    materials = {name: path.read_bytes() for name, path in entries.items()}
    write_package(args.output, materials)
    for name, planner, title in [
        ("lookup-measurement-source", "MeasurementSourcePlanner", "设备测量样本入口"),
        ("lookup-area-capture", "AreaCapturePlanner", "设备区域结果捕获"),
    ]:
        manifest = json.loads(materials["manifest.json"])
        manifest["packageId"] = "gewu-" + name
        manifest["operatorType"] = "gewu.industrial." + name
        manifest["requiredCapabilities"] = []
        backend = manifest["backend"]
        del backend["asyncOperations"]
        backend["plannerClass"] = "io.gewu.examples.devicearea." + planner
        backend["factoryClass"] = "io.gewu.examples.devicearea.EndpointFactory"
        page = (root / "endpoint.html").read_text(encoding="utf-8").replace("{title}", title)
        endpoint = {key: materials[key] for key in ("backend/operator.jar", "frontend/bridge.js", "frontend/config.css")}
        endpoint.update({
            "manifest.json": json_bytes(manifest),
            "definition.json": json_bytes({"operatorType": manifest["operatorType"], "displayName": title}),
            "schemas/config.schema.json": json_bytes({"$schema": "https://json-schema.org/draft/2020-12/schema",
                                                     "type": "object", "properties": {}, "additionalProperties": False}),
            "frontend/index.html": page.encode("utf-8"),
        })
        write_package(args.output.parent / (name + ".zip"), endpoint)


if __name__ == "__main__":
    main()
