"""Opt-in local two-process smoke check; secrets stay in an external restricted directory.

Requires built jars and previously applied T02 DDL. Does not install/start middleware.
Retains admitted material and database audit evidence; terminates only its own child processes.
"""
import argparse
import datetime
import hashlib
import io
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import time
import urllib.request
import urllib.error
import uuid
import zipfile


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--java', required=True)
    parser.add_argument('--external-directory', required=True)
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[1]
    external = Path(args.external_directory).resolve()
    connections = external / 'connections.properties'
    if not connections.is_file():
        raise RuntimeError('external connections file required')
    run = uuid.uuid4().hex
    private = external / ('smoke-' + run)
    private.mkdir()  # inherits the external directory's restricted ACL
    evidence = root / 'evidence' / 't02'
    evidence.mkdir(parents=True, exist_ok=True)
    expires = (datetime.datetime.now(datetime.timezone.utc) + datetime.timedelta(hours=1)).isoformat()
    scopes = {'writer': ('t02-test-tenant-a', 't02-test-org-a1'),
              'reader': ('t02-test-tenant-a', 't02-test-org-a1'),
              'other': ('t02-test-tenant-b', 't02-test-org-b1'),
              'proxy': ('t02-test-tenant-a', 't02-test-org-a1')}
    tokens = {name: secrets.token_urlsafe(36) for name in scopes}
    identity = ['mode=ISOLATED_TEST', 'accounts=' + ','.join(scopes)]
    for name, (tenant, org) in scopes.items():
        prefix = 'account.' + name + '.'
        values = {'service': str(name == 'proxy').lower(),
                  'tokenHash': hashlib.sha256(tokens[name].encode()).hexdigest(),
                  'expiresAt': expires, 'grantCount': '1', 'grant.0.tenant': tenant,
                  'grant.0.org': org,
                  'grant.0.permissions': 'DELEGATE' if name == 'proxy' else
                      ('UPLOAD,READ,MANAGE' if name == 'writer' else 'READ')}
        identity.extend(prefix + key + '=' + value for key, value in values.items())
    realm = private / 'identity.properties'
    realm.write_text('\n'.join(identity) + '\n', encoding='utf-8')
    processes, logs = [], []

    def start(module, extra):
        log = evidence / (module + '-' + str(len(processes)) + '-' + run + '.log')
        handle = log.open('wb')
        logs.append(handle)
        command = [args.java, '-Dfile.encoding=UTF-8', '-jar',
                   str(root / module / 'target' / (module + '-0.1.0-SNAPSHOT.jar')),
                   '--spring.profiles.active=t02-isolated-test', '--server.address=127.0.0.1',
                   '--server.port=0', '--spring.main.banner-mode=off'] + extra
        child = subprocess.Popen(command, stdout=handle, stderr=subprocess.STDOUT,
                                 creationflags=subprocess.CREATE_NO_WINDOW if os.name == 'nt' else 0)
        processes.append(child)
        for _ in range(450):
            if child.poll() is not None:
                raise RuntimeError(module + ' failed to start; inspect sanitized service log')
            text = log.read_text(encoding='utf-8', errors='replace')
            match = re.search(r'Tomcat started on port (\d+)', text)
            if match:
                return 'http://127.0.0.1:' + match.group(1)
            time.sleep(.1)
        raise RuntimeError(module + ' startup timed out')

    def call(base, method, path, actor=None, body=None):
        headers = {'Content-Type': 'application/json'}
        if actor:
            headers['Authorization'] = 'Bearer ' + tokens[actor]
        if isinstance(body, dict):
            body = json.dumps(body).encode()
        request = urllib.request.Request(base + path, data=body, headers=headers, method=method)
        try:
            with urllib.request.urlopen(request, timeout=60) as response:
                return response.status, response.read()
        except urllib.error.HTTPError as e:
            return e.code, e.read()

    try:
        package = start('package-service', ['--gewu.t02.enabled=true',
                        '--gewu.t02.connections-file=' + connections.as_posix(),
                        '--gewu.t02.identity-file=' + realm.as_posix(),
                        '--gewu.t02.temp-directory=' + (private / 'materials').as_posix()])
        proxy_config = private / 'proxy.properties'
        proxy_config.write_text('package-service-url=' + package + '\nservice-bearer=' + tokens['proxy'] + '\n', encoding='utf-8')
        workbench = start('workbench-service', ['--gewu.t02.proxy-enabled=true',
                         '--gewu.t02.proxy-file=' + proxy_config.as_posix()])
        tenant, org = scopes['writer']
        space = 'space-' + hashlib.sha256(f'{len(tenant)}:{tenant}{len(org)}:{org}'.encode()).hexdigest()
        buffer = io.BytesIO()
        with zipfile.ZipFile(buffer, 'w') as archive:
            archive.writestr('raw-admission-fixture.txt', 'T02 raw material; not a valid operator package')
        raw = buffer.getvalue()
        request = {'identity': {'spaceId': space, 'actorId': 'writer', 'action': 'PACKAGE_UPLOAD', 'requestId': 'smoke-' + run},
                   'expectedDigest': 'sha256:' + hashlib.sha256(raw).hexdigest(), 'expectedSize': str(len(raw))}
        assert call(package, 'POST', '/api/t02/uploads', body=request)[0] == 401
        assert call(workbench, 'POST', '/api/t02/uploads', 'reader', request)[0] == 403
        status, response = call(workbench, 'POST', '/api/t02/uploads', 'writer', request)
        assert status == 202, 'verified upload intent required'
        accepted = json.loads(response)
        operation = accepted['operationId']
        assert call(workbench, 'POST', '/api/t02/uploads', 'writer', request)[1] == response
        path = '/api/t02/spaces/' + space + '/operations/' + operation
        status, completed = call(workbench, 'PUT', path + '/content', 'writer', raw)
        fact = json.loads(completed)
        assert status == 200 and fact['status'] == 'SUCCEEDED' and fact.get('packageState') is None
        assert call(workbench, 'GET', path + '/material', 'reader')[1] == raw
        assert call(package, 'GET', path + '/material', 'other')[0] == 403
        assert call(workbench, 'POST', path + '/cleanup', 'writer')[0] == 409
        active = json.loads(call(workbench, 'GET', path + '/uses', 'writer')[1])
        assert active['items'] == [] and active['truncated'] is False
        # Actual package-service process restart: persisted operation remains queryable.
        processes[0].terminate()
        processes[0].wait(timeout=15)
        package = start('package-service', ['--gewu.t02.enabled=true',
                        '--gewu.t02.connections-file=' + connections.as_posix(),
                        '--gewu.t02.identity-file=' + realm.as_posix(),
                        '--gewu.t02.temp-directory=' + (private / 'materials').as_posix()])
        status, restarted = call(package, 'GET', path, 'writer')
        assert status == 200 and json.loads(restarted)['status'] == 'SUCCEEDED'
        uses = json.loads(call(package, 'GET', path + '/uses', 'writer')[1])
        assert uses['items'] == [] and uses['truncated'] is False
        report = {'run': run, 'scope': space, 'operationId': operation, 'rawBytes': len(raw),
                  'checks': ['real two-service delegation', 'unauthenticated and readonly denial',
                             'idempotent begin', 'durable MySQL+MinIO admission',
                             'organization read sharing', 'cross-tenant denial',
                             'protected material cleanup refusal', 'real service restart query',
                             'durable material use released'],
                  'limits': ['isolated test identity only', 'not operator installation',
                             'admitted responsibility retained; no broad cleanup']}
        (evidence / 'http-smoke-result.json').write_text(json.dumps(report, indent=2), encoding='utf-8')
        print('T02_HTTP_SMOKE_PASS: 9 checks; admitted operation=' + operation)
    finally:
        for child in reversed(processes):
            if child.poll() is None:
                child.terminate()
                try:
                    child.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    child.kill()
                    child.wait(timeout=10)
        for handle in logs:
            handle.close()


if __name__ == '__main__':
    main()
