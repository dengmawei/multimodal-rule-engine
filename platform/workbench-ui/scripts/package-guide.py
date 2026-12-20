"""从指定构建的 ZIP 读取目录说明，永不解包或执行插件。输出只用于展示，不能决定上架或连线。"""
from hashlib import sha256
import json
from pathlib import Path
import sys
from zipfile import ZipFile

UI = Path(__file__).resolve().parents[1]
PLAN = UI.parent / "workbench-service/src/test/resources/group-temperature-plan/v1/plan.json"
OUTPUT = UI / "src/catalog/group-temperature-guide.json"
# 帮助文案来自业务契约。类型、端口、版本与摘要必须从同一份构建材料取得。
HELP = {
    "input": ("按模板测点读取设备温度。", "需要数据流、解析修订和已授权的测点快照。"),
    "associate": ("为每台泵保留最近读数，成员到齐后发出集合。", "同一机组内的成员必须全部有效。"),
    "mean": ("按成员等权计算温度均值。", "只接收成员集合，每台泵计一次。"),
    "output": ("把每个计算结果发送至指定目标。", "需要目标绑定修订和写入授权。"),
}


def project(path, plan):
    digest = "sha256:" + sha256(path.read_bytes()).hexdigest()
    if digest != path.with_suffix(".zip.digest").read_text().strip():
        raise ValueError(f"{path.name} 摘要不符")
    with ZipFile(path) as archive:
        manifest = json.loads(archive.read("manifest.json"))
        definition = json.loads(archive.read(manifest["definition"]))
        schema = json.loads(archive.read(manifest["configSchema"]))
    role, = [role for role, node in plan["nodes"].items()
             if node["packageId"] == manifest["packageId"] and node["operatorType"] == manifest["operatorType"]]
    if definition["operatorType"] != manifest["operatorType"]:
        raise ValueError("定义与清单不符")
    ports = [{key: port[key] for key in ("portId", "direction")}
             for port in definition["inputPorts"] + definition["outputPorts"]]
    example = dict(plan["nodes"][role]["config"])
    if "snapshot" in schema["properties"]:
        example["snapshot"] = plan["snapshot"]
    if set(example) != set(schema["required"]) or any(
            "const" in rule and example[key] != rule["const"] for key, rule in schema["properties"].items()):
        raise ValueError("示例与必填项或固定值不符")
    description, condition = HELP[role]
    return digest, {key: manifest[key] for key in ("packageId", "packageVersion", "operatorType")} | {
        "description": description, "condition": condition, "ports": ports, "example": example}


if __name__ == "__main__":
    baseline = json.loads(PLAN.read_text(encoding="utf-8"))
    result = dict(project(path, baseline) for path in sorted(Path(sys.argv[1]).glob("*.zip")))
    if {row["packageId"] for row in result.values()} != {n["packageId"] for n in baseline["nodes"].values()}:
        raise ValueError("缺少算子包")
    OUTPUT.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8", newline="\n")
