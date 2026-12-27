"""复用上游 Surefire 类路径，服务与探针不进入算子归档。"""
import argparse
import os
from pathlib import Path
import subprocess
from xml.etree import ElementTree

parser = argparse.ArgumentParser()
parser.add_argument('--alarm', action='store_true', help='Run the sustained alarm handoff instead of the pump sample')
alarm = parser.parse_args().alarm
probe = 'AlarmHandoffProbe' if alarm else 'EventCountProbe'
root = Path(__file__).resolve().parents[3]
output = root / 'target/probes'
output.mkdir(parents=True, exist_ok=True)
entries = ['target/probes', 'target/test-classes']
if alarm:
    entries.append('../sustained-alarm/target/test-classes')
for service, name in [('package-service', 'ManagedPackageServiceTest'), ('worker-service', 'ManagedTimeHostTest')]:
    reports = root.parent.parent / service / 'target/surefire-reports'
    report, = reports.glob(f'TEST-*.{name}.xml')
    cp = ElementTree.parse(report).find(".//property[@name='java.class.path']").attrib['value']
    entries.extend(cp.split(os.pathsep))

classpath = os.pathsep.join(dict.fromkeys(entries)).replace(chr(92), '/')
args = root / 'target/probe.args'
args.write_text(f'-cp "{classpath}"', encoding='utf-8')
subprocess.run(['javac', '-encoding', 'UTF-8', '@target/probe.args', '-d', 'target/probes',
                f'src/test/probes/{probe}.java'], cwd=root, check=True)
subprocess.run(['java', '-Dfile.encoding=UTF-8', '@target/probe.args',
                f'io.gewu.platform.worker.ingress.{probe}'], cwd=root, check=True)
