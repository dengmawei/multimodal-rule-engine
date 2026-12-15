"""从本模块制品生成可独立上传的五个表计班次算子包。"""

from argparse import ArgumentParser
from hashlib import sha256
from html import escape
from io import BytesIO
from json import dumps
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

ROOT = Path(__file__).resolve().parent
TARGET = ROOT / "target"
JAVA_PACKAGE = "io.gewu.examples.metershift"
PACKAGE_PATH = JAVA_PACKAGE.replace(".", "/") + "/"
PREVIEW = ROOT.parent / "group-temperature-alarm" / "frontend"
PROFILE = "INTERVAL_COVERAGE_TIME_V1"
STATE = [
    "KEYED_STATE_V1", "NAMESPACED_VALUE_STATE_V1", "WATERMARK_AWARE_V1",
    "BOUNDED_FINALIZE_BEFORE_TERMINAL", "BUSINESS_COVERAGE_V1",
]


def identity(label, default):
    return {"type": "string", "title": label, "default": default, "minLength": 1, "maxLength": 128}


def integer(label, default, minimum, maximum):
    return {"type": "integer", "title": label, "default": default, "minimum": minimum, "maximum": maximum}


CALENDAR = {
    "calendarId": identity("固定日历标识", "shift-calendar"),
    "analysisStartMillis": integer("报告起点（Unix 毫秒）", 1767225000000, -9007199254740991, 9007199254740991),
    "analysisEndMillis": integer("报告终点（Unix 毫秒）", 1767254400000, -9007199254740991, 9007199254740991),
    "coverageDomain": identity("覆盖域", "meter-energy"),
}

OPERATORS = {
    "meter-reading-source": (
        "MeterReadingSource", "累计表计输入",
        "接收指定设备的 kWh 读数。报告终点的读数可用于计算最后一段用量。",
        {"meterId": identity("电表设备标识", "M1")}, [],
    ),
    "meter-quality": (
        "MeterQuality", "表计读数检查",
        "坏值保留在质量审计里，并将对应区间标记为未知。回绕次数须随读数提供。",
        {}, [],
    ),
    "counter-delta": (
        "CounterDelta", "累计表计差值",
        "为相邻读数计算区间用量。复位、缺读数或未经证实的回绕记为未知。",
        {
            **CALENDAR,
            "modulus": {
                "type": "number", "title": "回绕模数（kWh）", "default": 1000,
                "minimum": 0.000001, "maximum": 900719925474, "multipleOf": 0.000001,
            },
            "maxGapMillis": integer("最大采样间隔（毫秒）", 1800000, 1, 86400000),
        }, STATE + ["EVENT_TIME_TIMER_V1"],
    ),
    "interval-aggregate": (
        "IntervalAggregate", "班次用量汇总",
        "覆盖到达班次末端后生成报告。分别显示可确认用量、未知时段和跨班次未分配量。",
        {**CALENDAR, "intervalUnit": identity("区间用量单位", "kWh")}, STATE,
    ),
    "shift-capture": (
        "ShiftCapture", "班次报告输出",
        "接收班次报告。交付状态由目标连接器记录。",
        {}, [],
    ),
}

COMMON = {"MeterPlanner", "MeterConfiguration", "MeterContracts", "MeterRecords", "MeterOperator"}
LOCAL_DEPENDENCIES = {"CounterDelta": {"MeterCalculation"}, "IntervalAggregate": {"PeriodAmounts"}}


def json_bytes(value):
    return (dumps(value, ensure_ascii=False, indent=2, sort_keys=True) + "\n").encode("utf-8")


def write_archive(destination, entries):
    with ZipFile(destination, "w") as archive:
        for name, value in sorted(entries.items()):
            entry = ZipInfo(name, date_time=(2026, 1, 1, 0, 0, 0))
            entry.compress_type = ZIP_DEFLATED
            archive.writestr(entry, value)


def operator_jar(repo_jar, class_name):
    types = COMMON | {class_name} | LOCAL_DEPENDENCIES.get(class_name, set())
    entries = {"META-INF/MANIFEST.MF": b"Manifest-Version: 1.0\r\n\r\n"}
    for name in repo_jar.namelist():
        base = name.removeprefix(PACKAGE_PATH).removesuffix(".class").split("$", 1)[0]
        if name.startswith(PACKAGE_PATH) and name.endswith(".class") and base in types:
            entries[name] = repo_jar.read(name)
    for role in ("Planner", "Factory"):
        if PACKAGE_PATH + class_name + "$" + role + ".class" not in entries:
            raise ValueError(f"{class_name} {role} is absent in the Maven artifact")
    output = BytesIO()
    write_archive(output, entries)
    return output.getvalue()


def form_field(name, settings):
    label = escape(settings["title"])
    default = escape(str(settings["default"]), quote=True)
    if settings["type"] == "string":
        attributes = 'type="text" maxlength="128"'
    else:
        minimum, maximum = settings["minimum"], settings["maximum"]
        step = settings.get("multipleOf", 1)
        attributes = f'type="number" min="{minimum}" max="{maximum}" step="{step}"'
    return (
        f'<div class="field"><label for="{name}">{label}</label>'
        f'<input id="{name}" name="{name}" value="{default}" {attributes} required disabled></div>'
    )


def package_contents(repo_jar, slug, operator):
    class_name, title, description, fields, capabilities = operator
    java_entry = JAVA_PACKAGE + "." + class_name
    operator_type = "gewu.industrial." + slug
    manifest = {
        "packageFormatVersion": "1.1-candidate", "packageId": "gewu-" + slug,
        "packageVersion": "0.1.0", "operatorType": operator_type, "displayName": title,
        "definition": "definition.json", "configSchema": "schemas/config.schema.json",
        "compatibility": {
            "backendSdkMajor": 1, "frontendBridgeMajor": 1, "javaRelease": 17,
            "contractProfile": "wp01-candidate-1",
        },
        "requiredCapabilities": [PROFILE, *capabilities],
        "providedCapabilities": ["PORT_DISCOVERY_V1"],
        "backend": {
            "mode": "java-plugin", "entryJar": "backend/operator.jar",
            "plannerClass": java_entry + "$Planner", "factoryClass": java_entry + "$Factory",
        },
        "frontend": {
            "mode": "iframe", "entry": "frontend/index.html",
            "previewContextProfile": "PACKAGE_PREVIEW_V1", "requestedCapabilities": ["config.validate"],
        },
    }
    schema = {
        "$schema": "https://json-schema.org/draft/2020-12/schema", "type": "object",
        "properties": fields, "additionalProperties": False, "required": list(fields),
    }
    # 复用已验的随包页面桥接模板。各包携带独立页面、字段、桥接和样式资源，无运行时跨包请求。
    page = (PREVIEW / "index.html").read_text(encoding="utf-8").format(
        title=escape(title), summary=escape(description),
        fields="\n      ".join(form_field(name, settings) for name, settings in fields.items()),
        apply='<button id="apply" type="button" disabled>应用到当前配置</button>' if fields else "",
    )
    return {
        "manifest.json": json_bytes(manifest),
        "definition.json": json_bytes({"operatorType": operator_type, "displayName": title}),
        "schemas/config.schema.json": json_bytes(schema),
        "backend/operator.jar": operator_jar(repo_jar, class_name),
        "frontend/index.html": page.encode("utf-8"),
        "frontend/bridge.js": (PREVIEW / "bridge.js").read_bytes(),
        "frontend/config.css": (PREVIEW / "config.css").read_bytes(),
    }


def main():
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--output-dir", type=Path, default=TARGET / "packages")
    output = parser.parse_args().output_dir
    output.mkdir(parents=True, exist_ok=True)
    with ZipFile(TARGET / "meter-shift-operators-0.1.0-SNAPSHOT.jar") as repo_jar:
        for slug, operator in OPERATORS.items():
            archive = output / ("gewu-" + slug + ".zip")
            write_archive(archive, package_contents(repo_jar, slug, operator))
            print(f"{archive} sha256:{sha256(archive.read_bytes()).hexdigest()}")


if __name__ == "__main__":
    main()
