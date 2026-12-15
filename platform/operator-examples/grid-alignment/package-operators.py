"""Build ordinary operator packages with their own manifests, schemas and configuration pages."""

from argparse import ArgumentParser
from hashlib import sha256
from html import escape
from io import BytesIO
from json import dumps
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

ROOT = Path(__file__).resolve().parent
TARGET = ROOT / "target"
NAMESPACE = "io.gewu.examples.grid"
CLASSES = NAMESPACE.replace(".", "/") + "/"
LIBRARY = {"GridDefinition", "GridMembership", "GridOperator", "GridPlanner", "GridRecords"}
ORIGIN = 1767225600000
GRID = {
    "gridId": {"title": "网格标识", "type": "string", "default": "grid-10s", "minLength": 1, "maxLength": 128},
    "originMillis": {"title": "网格原点（Unix 毫秒）", "type": "integer", "default": ORIGIN},
    "stepMillis": {"title": "网格步长（毫秒）", "type": "integer", "default": 10000, "minimum": 1, "maximum": 86400000},
    "startMillis": {"title": "分析起点（Unix 毫秒，含）", "type": "integer", "default": ORIGIN},
    "endMillis": {"title": "分析终点（Unix 毫秒，开）", "type": "integer", "default": ORIGIN + 40000},
    "relationId": {"title": "固定关系标识", "type": "string", "default": "rel-a", "minLength": 1, "maxLength": 128},
}
FILL = {**GRID, "maxAnchorAgeMillis": {"title": "原锚点有效期（毫秒，开）", "type": "integer",
                                      "default": 15000, "minimum": 1, "maximum": 86400000}}
METRIC = {"allowSynthetic": {"title": "允许前值保持参与指标", "type": "boolean", "default": True}}
PACKAGES = (
    ("grid-measurement-source", "GridMeasurementSource", "设备测量输入", "输出带事件时间和质量的设备摄氏温度测量。", {}, []),
    ("grid-sample", "GridSample", "设备网格采样", "已封闭的每个网格时刻产生一个槽。缺值和坏值保留原因。", GRID,
     ["KEYED_STATE_V1", "NAMESPACED_VALUE_STATE_V1", "WATERMARK_AWARE_V1", "BOUNDED_FINALIZE_BEFORE_TERMINAL"]),
    ("grid-gap-fill", "GapFill", "前值保持补齐", "仅使用未过期的原始有效槽。坏值保持显式缺失。", FILL, ["KEYED_STATE_V1"]),
    ("grid-relation", "GridRelation", "设备归属机组", "按计划中的固定成员关系产生机组分区键。", GRID, []),
    ("grid-aligned-join", "AlignedJoin", "机组同网格关联", "保留两个固定成员的同刻原值、合成值和缺失证据。", GRID,
     ["KEYED_STATE_V1", "NAMESPACED_VALUE_STATE_V1"]),
    ("grid-temperature-metric", "GridMetric", "机组网格均温", "成员齐备时计算均温，同时输出合成人数和固定分母。", METRIC, []),
    ("grid-metric-capture", "GridMetricCapture", "网格结果捕获", "捕获带网格时刻、计算结果和成员质量的输出。", {}, []),
)


def json_bytes(value):
    return (dumps(value, ensure_ascii=False, indent=2, sort_keys=True) + "\n").encode("utf-8")


def archive_write(stream, files):
    with ZipFile(stream, "w") as bundle:
        for name, content in sorted(files.items()):
            entry = ZipInfo(name, (2026, 1, 1, 0, 0, 0))
            entry.compress_type = ZIP_DEFLATED
            bundle.writestr(entry, content)


def plugin_jar(source, clazz):
    files = {"META-INF/MANIFEST.MF": b"Manifest-Version: 1.0\r\n\r\n"}
    for name in source.namelist():
        if name.startswith(CLASSES) and name.endswith(".class"):
            top_class = name[len(CLASSES):].removesuffix(".class").split("$", 1)[0]
            if top_class in LIBRARY or top_class == clazz:
                files[name] = source.read(name)

    for entry in ("Planner", "Factory"):
        if f"{CLASSES}{clazz}${entry}.class" not in files:
            raise ValueError(f"{clazz} {entry} missing from Maven build")

    stream = BytesIO()
    archive_write(stream, files)
    return stream.getvalue()


def input_html(name, spec):
    attributes = {"name": name, "id": name, "disabled": None}
    if spec["type"] == "boolean":
        attributes["type"] = "checkbox"
        if spec["default"]:
            attributes["checked"] = None
    elif spec["type"] == "integer":
        attributes.update(type="number", value=spec["default"], step="1", required=None,
                          min=spec.get("minimum", -9007199254740991), max=spec.get("maximum", 9007199254740991))
    else:
        attributes.update(type="text", value=spec["default"], minlength=spec["minLength"], maxlength=spec["maxLength"],
                          required=None)
    attrs = " ".join(key if value is None else f'{key}="{escape(str(value), quote=True)}"' for key, value in attributes.items())
    return f'<div class="field"><label for="{name}">{escape(spec["title"])}</label><input {attrs}></div>'


def build(root_jar, package):
    slug, clazz, title, summary, fields, capability = package
    operator_type = f"gewu.industrial.{slug}"
    entry = f"{NAMESPACE}.{clazz}"
    manifest = {
        "packageFormatVersion": "1.1-candidate", "packageId": f"gewu-{slug}", "packageVersion": "0.1.0",
        "operatorType": operator_type, "displayName": title, "definition": "definition.json",
        "configSchema": "schemas/config.schema.json",
        "compatibility": {"backendSdkMajor": 1, "frontendBridgeMajor": 1, "javaRelease": 17,
                          "contractProfile": "wp01-candidate-1"},
        "requiredCapabilities": ["GRID_ALIGNMENT_TIME_V1", *capability], "providedCapabilities": ["PORT_DISCOVERY_V1"],
        "backend": {"mode": "java-plugin", "entryJar": "backend/operator.jar",
                    "plannerClass": f"{entry}$Planner", "factoryClass": f"{entry}$Factory"},
        "frontend": {"mode": "iframe", "entry": "frontend/index.html", "previewContextProfile": "PACKAGE_PREVIEW_V1",
                     "requestedCapabilities": ["config.validate"]},
    }
    schema = {"$schema": "https://json-schema.org/draft/2020-12/schema",
              "type": "object", "properties": fields, "additionalProperties": False}
    frontend = ROOT / "frontend"
    page = (frontend / "index.html").read_text(encoding="utf-8").format(
        title=escape(title), summary=escape(summary), fields="\n".join(input_html(name, spec) for name, spec in fields.items()),
        apply='<button id="apply" type="button" disabled>应用到当前配置</button>' if fields else "")
    return {
        "manifest.json": json_bytes(manifest),
        "definition.json": json_bytes({"operatorType": operator_type, "displayName": title}),
        "schemas/config.schema.json": json_bytes(schema),
        "backend/operator.jar": plugin_jar(root_jar, clazz),
        "frontend/index.html": page.encode("utf-8"),
        "frontend/bridge.js": (frontend / "bridge.js").read_bytes(),
        "frontend/config.css": (frontend / "config.css").read_bytes(),
    }


def main():
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--output-dir", type=Path, default=TARGET / "packages")
    args = parser.parse_args()
    args.output_dir.mkdir(parents=True, exist_ok=True)
    with ZipFile(TARGET / "grid-alignment-operators-0.1.0-SNAPSHOT.jar") as source:
        for package in PACKAGES:
            output = args.output_dir / f"gewu-{package[0]}.zip"
            archive_write(output, build(source, package))
            print(f"{output} sha256:{sha256(output.read_bytes()).hexdigest()}")


if __name__ == "__main__":
    main()
