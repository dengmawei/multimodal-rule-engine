"""Build a standalone uploadable archive for each temperature-alarm stage."""

from argparse import ArgumentParser
from hashlib import sha256
from html import escape
from io import BytesIO
from json import dumps, loads
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

ROOT = Path(__file__).resolve().parent
TARGET = ROOT / "target"
JAVA_PACKAGE = "io.gewu.examples.groupalarm"
COMMON_CLASSES = {
    "FixedRelation", "StatelessOperator", "TemperatureConfig", "TemperatureContracts",
    "TemperaturePlanner", "TemperatureRecords", "TimelineOperator",
}


def encode_json(value):
    return (dumps(value, ensure_ascii=False, indent=2, sort_keys=True) + "\n").encode("utf-8")


def write_archive(stream, entries):
    with ZipFile(stream, "w") as archive:
        for name, value in sorted(entries.items()):
            entry = ZipInfo(name, date_time=(2026, 1, 1, 0, 0, 0))
            entry.compress_type = ZIP_DEFLATED
            archive.writestr(entry, value)


def package_jar(repo_jar, operator_class):
    packages = JAVA_PACKAGE.replace(".", "/") + "/"
    classes = COMMON_CLASSES | {operator_class}
    entries = {"META-INF/MANIFEST.MF": b"Manifest-Version: 1.0\r\n\r\n"}
    for name in repo_jar.namelist():
        if name.startswith(packages) and name.endswith(".class"):
            base_class = name.removeprefix(packages).removesuffix(".class").split("$", 1)[0]
            if base_class in classes:
                entries[name] = repo_jar.read(name)
    for spi in ("Planner", "Factory"):
        if packages + operator_class + "$" + spi + ".class" not in entries:
            raise ValueError(f"{operator_class} {spi} missing from the Maven build")
    output = BytesIO()
    write_archive(output, entries)
    return output.getvalue()


def page_field(name, field):
    field_type = "text" if field["type"] == "string" else "number"
    attributes = {
        "id": name, "name": name, "type": field_type, "value": field["default"],
    }
    if field_type == "number":
        attributes.update(min=field["minimum"], max=field["maximum"], step=field.get("multipleOf", 1))
    else:
        attributes.update(minlength=field["minLength"], maxlength=field["maxLength"],
                          pattern=r"[A-Za-z0-9][A-Za-z0-9._:\-]{0,127}")
    encoded = " ".join(f'{key}="{escape(str(value), quote=True)}"' for key, value in attributes.items())
    label = escape(field["title"])
    return f'<div class="field"><label for="{name}">{label}</label><input {encoded} required disabled></div>'


def build(repo_jar, slug, package):
    operator = "gewu.industrial." + slug
    entry = JAVA_PACKAGE + "." + package["class"]
    title = package["title"]
    properties = package.get("fields", {})
    schema = {
        "$schema": "https://json-schema.org/draft/2020-12/schema",
        "type": "object", "properties": properties, "additionalProperties": False,
    }
    manifest = {
        "packageFormatVersion": "1.1-candidate", "packageId": "gewu-" + slug,
        "packageVersion": "0.1.0", "operatorType": operator, "displayName": title,
        "definition": "definition.json", "configSchema": "schemas/config.schema.json",
        "compatibility": {
            "backendSdkMajor": 1, "frontendBridgeMajor": 1, "javaRelease": 17,
            "contractProfile": "wp01-candidate-1",
        },
        "requiredCapabilities": ["STAGE_EXCHANGE_TIME_V1", *package.get("capabilities", [])],
        "providedCapabilities": ["PORT_DISCOVERY_V1"],
        "backend": {
            "mode": "java-plugin", "entryJar": "backend/operator.jar",
            "plannerClass": entry + "$Planner", "factoryClass": entry + "$Factory",
        },
        "frontend": {
            "mode": "iframe", "entry": "frontend/index.html",
            "previewContextProfile": "PACKAGE_PREVIEW_V1", "requestedCapabilities": ["config.validate"],
        },
    }
    frontend = ROOT / "frontend"
    page = (frontend / "index.html").read_text(encoding="utf-8").format(
        title=escape(title),
        summary=escape(package["summary"]),
        fields="\n      ".join(page_field(name, field) for name, field in properties.items()),
        apply='<button id="apply" type="button" disabled>应用到当前配置</button>' if properties else "",
    )
    entries = {
        "manifest.json": encode_json(manifest),
        "definition.json": encode_json({"operatorType": operator, "displayName": title}),
        "schemas/config.schema.json": encode_json(schema),
        "backend/operator.jar": package_jar(repo_jar, package["class"]),
        "frontend/index.html": page.encode("utf-8"),
        "frontend/bridge.js": (frontend / "bridge.js").read_bytes(),
        "frontend/config.css": (frontend / "config.css").read_bytes(),
    }
    return entries


def main():
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--output-dir", type=Path, default=TARGET / "packages")
    output = parser.parse_args().output_dir
    output.mkdir(parents=True, exist_ok=True)
    catalog = loads((ROOT / "package-catalog.json").read_text(encoding="utf-8"))
    jar = TARGET / "group-temperature-alarm-operators-0.1.0-SNAPSHOT.jar"
    with ZipFile(jar) as repo_jar:
        for slug, package in catalog.items():
            archive = output / ("gewu-" + slug + ".zip")
            write_archive(archive, build(repo_jar, slug, package))
            print(f"{archive} sha256:{sha256(archive.read_bytes()).hexdigest()}")


if __name__ == "__main__":
    main()
