"""从 platform 执行。只使用本次构建、全新临时 MySQL 与独占回环 Kafka。"""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile
import xml.etree.ElementTree as ET

from fixture import Environment, PLATFORM, properties
from storage import mysql


def compile_probe(root):
    paths = [str(root), str(PLATFORM / "execution-plan/target/classes")]
    for module, case in [('worker', 'HttpDeliveryTest'), ('control', 'SamplingGateTest'),
                         ('workbench', 'SamplingCompilationTest')]:
        target = PLATFORM / (module + '-service') / 'target'
        paths.extend(str(target / name) for name in ('test-classes', 'classes'))
        report, = (target / 'surefire-reports').glob('TEST-*.' + case + '.xml')
        suite = ET.parse(report)
        if int(suite.getroot().get('tests')) < 1 or any(suite.findall('.//' + tag)
                                                       for tag in ('failure', 'error', 'skipped')):
            raise RuntimeError('需先通过 ' + case)
        paths.extend(suite.find(".//property[@name='java.class.path']").get('value').split(os.pathsep))
    cp = os.pathsep.join(dict.fromkeys(paths)).replace('\\', '/')
    args = root / 'classpath.args'
    args.write_text(f'-cp "{cp}"\n', encoding='utf-8')
    sources = [Path(__file__).with_name(name + '.java') for name in
               ('PressureRelease', 'ReleasePartitions', 'ReleaseTrial', 'TransferChannels')]
    subprocess.run(['javac', '--release', '17', '-encoding', 'UTF-8', '@' + str(args), '-d', root,
                    *sources], cwd=PLATFORM, check=True)
    return '@' + str(args)


def run(args):
    args.output.mkdir(parents=True, exist_ok=False)
    with tempfile.TemporaryDirectory(prefix='pressure-release-') as tmp:
        root = Path(tmp)
        cp = compile_probe(root)
        env = Environment(root, args)
        try:
            settings, _ = mysql(env, acquisition=True)
            for role in ('control', 'asset', 'workbench'):
                properties(root / (role + '.properties'), settings[role])
            subprocess.run(['java', '-ea', cp, 'io.gewu.platform.control.application.PressureRelease',
                            root, args.output, *(["transfer"] if args.transfer else [])], cwd=PLATFORM, check=True,
                           env=dict(os.environ, GEWU_JOURNAL_KAFKA_LIBS=str(args.kafka)))
        finally:
            env.close()


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--transfer', action='store_true')
    for option in ('mysql', 'kafka', 'output'):
        parser.add_argument('--' + option, type=lambda value: Path(value).resolve(), required=True)
    run(parser.parse_args())
