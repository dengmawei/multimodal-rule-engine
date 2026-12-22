"""把受控的本地 CSV / Excel 目录转为 v1 分页 JSONL，供公共契约校验。"""

import argparse
import csv
import json
import sys
from pathlib import Path

COLUMNS = ("formatVersion spaceId sourceInstanceId snapshotVersion deviceId deviceName "
           "pointCode pointName fieldPath type unit").split()


def read_rows(path):
    if path.suffix == ".csv":
        with path.open(encoding="utf-8-sig", newline="") as file:
            return list(csv.reader(file, strict=True))
    if path.suffix != ".xlsx":
        raise ValueError("仅支持 .csv 或 .xlsx")

    import openpyxl

    book = openpyxl.load_workbook(path, read_only=True, keep_links=False)
    try:
        if book.sheetnames != ["catalog"]:
            raise ValueError("目录必须只有 catalog 工作表")
        rows = []
        for row in book.active.rows:
            if any(cell.data_type != "s" for cell in row):
                raise ValueError("目录仅接受文本单元格")
            rows.append([cell.value for cell in row])
        return rows
    finally:
        book.close()


def catalog_pages(rows, space, instance, page_size=2):
    if len(rows) < 2 or rows[0] != COLUMNS:
        raise ValueError("请提供含测点的来源目录，业务配对清单不能导入")
    if not 1 <= page_size <= 100:
        raise ValueError("分页大小超出范围")

    # 只做文件到传输格式的转换。预期来源由调用方指定，后续仍须通过公共契约校验。
    items = []
    version = None
    for line, values in enumerate(rows[1:], 2):
        if len(values) != len(COLUMNS) or any(not value.strip() for value in values):
            raise ValueError(f"第 {line} 行字段不完整")
        if version is None:
            version = values[3]
        if values[:4] != ["1", space, instance, version]:
            raise ValueError(f"第 {line} 行来源或版本不符")
        _, _, _, _, device, name, code, point, path, kind, unit = values
        items.append({"deviceId": device, "deviceName": name, "pointName": point,
                      "field": {"pointCode": code, "fieldPath": path, "unit": unit,
                                "type": {"kind": "primitive", "data": kind}}})

    return [{"formatVersion": 1, "source": {"spaceId": space, "sourceInstanceId": instance},
             "snapshotVersion": version, "pageNumber": start // page_size + 1,
             "pageSize": page_size, "totalPoints": len(items), "items": items[start:start + page_size]}
            for start in range(0, len(items), page_size)]


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("file", type=Path)
    parser.add_argument("--space", required=True)
    parser.add_argument("--instance", required=True)
    args = parser.parse_args()
    for page in catalog_pages(read_rows(args.file), args.space, args.instance):
        sys.stdout.buffer.write((json.dumps(page, ensure_ascii=False) + "\n").encode("utf-8"))
