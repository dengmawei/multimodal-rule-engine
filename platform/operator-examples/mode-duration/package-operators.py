"""构建可分别安装的工况来源、三个计算算子与结果捕获包。"""

from argparse import ArgumentParser
from hashlib import sha256
from html import escape
from importlib.util import module_from_spec, spec_from_file_location
from io import BytesIO
from pathlib import Path
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parent
TARGET = ROOT / "target"
JAVA_PACKAGE = "io.gewu.examples.mode"
PACKAGE_PATH = JAVA_PACKAGE.replace(".", "/") + "/"
COMMON = {"ModeContracts", "ModeOperator", "ModePlanner", "ModeSettings"}


def package_helpers():
    # 复用表计包已验证的静态页面与归档格式。生成的包各自携带完整前端资源。
    spec = spec_from_file_location("industrial_package_helpers", ROOT.parent / "meter-shift" / "package-operators.py")
    module = module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def jar(source, entry, tools):
    files = {"META-INF/MANIFEST.MF": b"Manifest-Version: 1.0\r\n\r\n"}
    for path in source.namelist():
        if path.startswith(PACKAGE_PATH) and path.endswith(".class"):
            name = path.removeprefix(PACKAGE_PATH).split("$", 1)[0].removesuffix(".class")
            if name in COMMON or name == entry:
                files[path] = source.read(path)
    for nested in ("Planner", "Factory"):
        if f"{PACKAGE_PATH}{entry}${nested}.class" not in files:
            raise ValueError(f"{entry} {nested} is absent in the Maven artifact")
    output = BytesIO()
    tools.write_archive(output, files)
    return output.getvalue()


def packages(tools):
    calendar = {
        **tools.CALENDAR,
        "calendarId": tools.identity("固定日历标识", "mode-calendar"),
        "analysisStartMillis": tools.integer("分析起点（Unix 毫秒）", 0, -9007199254740991, 9007199254740991),
        "analysisEndMillis": tools.integer("分析终点（Unix 毫秒）", 60000, -9007199254740991, 9007199254740991),
        "coverageDomain": tools.identity("覆盖域", "equipment-mode"),
    }
    state = ["KEYED_STATE_V1", "WATERMARK_AWARE_V1", "BOUNDED_FINALIZE_BEFORE_TERMINAL"]
    return {
        "equipment-status-source": ("EquipmentStatusSource", "设备状态快照输入",
                                    "接收指定设备的完整状态修订和事件时间进度。",
                                    {"deviceId": tools.identity("设备标识", "E1")}, []),
        "mode-classifier": ("ModeClassifier", "工况识别", "故障优先。同刻按修订裁决，过期转未知。",
                            {**calendar, "validityMillis": tools.integer("数据有效期（毫秒）", 15000, 1, 86400000)},
                            state + ["NAMESPACED_VALUE_STATE_V1", "EVENT_TIME_TIMER_V1"]),
        "duration-ledger": ("DurationLedger", "工况时长台账",
                            "将状态变化切成不重叠的区间，记录已解释的业务时间。",
                            calendar, state + ["BUSINESS_COVERAGE_V1"]),
        "mode-duration-aggregate": ("ModeDurationAggregate", "周期工况汇总",
                                    "覆盖到达周期末端后汇总各工况的时长、有效占比及运行占比。",
                                    calendar, state + ["NAMESPACED_VALUE_STATE_V1", "BUSINESS_COVERAGE_V1"]),
        "mode-capture": ("ModeCapture", "工况报告输出", "将工况报告交给宿主捕获和查询。", {}, []),
    }


def contents(repo_jar, slug, descriptor, tools):
    entry, title, summary, fields, capabilities = descriptor
    operator_type = f"gewu.industrial.{slug}"
    qualified = f"{JAVA_PACKAGE}.{entry}"
    manifest = {
        "packageFormatVersion": "1.1-candidate", "packageId": f"gewu-{slug}", "packageVersion": "0.1.0",
        "operatorType": operator_type, "displayName": title,
        "definition": "definition.json", "configSchema": "schemas/config.schema.json",
        "compatibility": {"backendSdkMajor": 1, "frontendBridgeMajor": 1, "javaRelease": 17,
                          "contractProfile": "wp01-candidate-1"},
        "requiredCapabilities": ["MODE_COVERAGE_TIME_V1", *capabilities],
        "providedCapabilities": ["PORT_DISCOVERY_V1"],
        "backend": {"mode": "java-plugin", "entryJar": "backend/operator.jar",
                    "plannerClass": f"{qualified}$Planner", "factoryClass": f"{qualified}$Factory"},
        "frontend": {"mode": "iframe", "entry": "frontend/index.html",
                     "previewContextProfile": "PACKAGE_PREVIEW_V1", "requestedCapabilities": ["config.validate"]},
    }
    schema = {"$schema": "https://json-schema.org/draft/2020-12/schema", "type": "object",
              "additionalProperties": False, "properties": fields, "required": list(fields)}
    page = (tools.PREVIEW / "index.html").read_text(encoding="utf-8").format(
        title=escape(title), summary=escape(summary),
        fields="\n      ".join(tools.form_field(name, settings) for name, settings in fields.items()),
        apply='<button id="apply" type="button" disabled>应用到当前配置</button>' if fields else "",
    )
    return {
        "manifest.json": tools.json_bytes(manifest),
        "definition.json": tools.json_bytes({"operatorType": operator_type, "displayName": title}),
        "schemas/config.schema.json": tools.json_bytes(schema),
        "backend/operator.jar": jar(repo_jar, entry, tools),
        "frontend/index.html": page.encode("utf-8"),
        "frontend/bridge.js": (tools.PREVIEW / "bridge.js").read_bytes(),
        "frontend/config.css": (tools.PREVIEW / "config.css").read_bytes(),
    }


def main():
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--output-dir", type=Path, default=TARGET / "packages")
    output = parser.parse_args().output_dir
    output.mkdir(parents=True, exist_ok=True)
    tools = package_helpers()
    with ZipFile(TARGET / "mode-duration-operators-0.1.0-SNAPSHOT.jar") as repo_jar:
        for slug, descriptor in packages(tools).items():
            archive = output / f"gewu-{slug}.zip"
            tools.write_archive(archive, contents(repo_jar, slug, descriptor, tools))
            print(f"{archive.name} sha256:{sha256(archive.read_bytes()).hexdigest()}")


if __name__ == "__main__":
    main()
