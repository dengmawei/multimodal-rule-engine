"""用同轮 --serve 的真实身份、控制网关和页面生产包复跑，不接收已有数据库或外部服务地址。"""
import argparse
import json
from pathlib import Path
import subprocess
import sys
import tempfile

HERE = Path(__file__).resolve().parent
UI = HERE.parents[1]
PLATFORM = UI.parent
SCENARIO = PLATFORM / 'control-service/src/test/scenarios/metering-http/verify.py'
sys.path.insert(0, str(PLATFORM / 'build-support/local-integration'))
from fixture import Environment, HOST, check, port, write


def serve_ui(env, session):
    # 只读取本次隔离包服务的监听端口。资产经场景自带的控制网关，登录也必须由真实服务裁决。
    bootstrap = session.parent / 'package-service/bootstrap.properties'
    packages = next(int(line.split('=')[1]) for line in bootstrap.read_text('utf-8').splitlines()
                    if line.startswith('server.port='))
    control = json.loads(session.read_bytes())['origin']
    check(control.startswith('http://' + HOST + ':') and control.split(':')[-1].isdigit(), 'bad gateway')
    number, plugin = port(), port()
    check(number != plugin, 'port collision')
    root = env.root
    (root / 'logs').mkdir()
    (root / 'temp').mkdir()
    dist = UI / 'dist'
    check((dist / 'index.html').is_file(), 'run npm build first')
    # 计量场景未部署图服务。画布目录同样经过隔离网关，单独记录不可用响应。
    graph = f'location /api/workbench/ {{ proxy_pass {control}; }}' if env.tools.energy else ''
    config = write(root / 'nginx.conf', f"""
daemon off;
master_process off;
events {{ worker_connections 128; }}
http {{
    types {{ text/html html; text/css css; application/javascript js; image/svg+xml svg; }}
    log_format audit '$request_method $uri $status $upstream_status';
    access_log logs/ui.log audit;
    server {{
        listen {HOST}:{number};
        root "{dist.as_posix()}";
        location = /workbench-runtime.json {{
            default_type application/json;
            return 200 '{{"pluginOrigin":"http://localhost:{plugin}"}}';
        }}
        proxy_set_header X-Gewu-Service-Authorization "";
        proxy_next_upstream off;
        location /api/control/ {{ proxy_pass {control}; }}
        {graph}
        location /api/t05/ {{ proxy_pass http://{HOST}:{packages}; }}
        location /api/ {{ return 404; }}
    }}
    server {{ listen {HOST}:{plugin}; location / {{ return 404; }} }}
}}
""")
    command = [env.tools.nginx, '-p', root.as_posix() + '/', '-c', config.name]
    env.start('config-check', command + ['-t'])
    env.start('page', command, number)
    return f'http://{HOST}:{number}'


def run(env, output):
    with subprocess.Popen([sys.executable, '-u', SCENARIO, '--serve', '--mysql', env.tools.mysql,
                           '--nginx', env.tools.nginx], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                          encoding='utf-8') as server:
        try:
            for line in server.stdout:
                if line.startswith('READY '):
                    session = Path(line.strip().split(' ', 2)[2])
                    break
                print(line.strip(), flush=True)
            else:
                raise RuntimeError('scenario failed before READY')
            origin = serve_ui(env, session)
            output.mkdir(parents=True, exist_ok=False)
            script = 'energy_proxy.mjs' if env.tools.energy else 'metering_proxy.mjs'
            with subprocess.Popen(['node', HERE / script, origin, session, output],
                                  stdin=subprocess.PIPE, stdout=subprocess.PIPE, encoding='utf-8') as browser:
                for line in browser.stdout:
                    if line.strip() == 'revoke':
                        server.stdin.write('revoke\n')
                        server.stdin.flush()
                        check('REVOKED' in server.stdout.readline(), 'revocation failed')
                        browser.stdin.write('REVOKED\n')
                        browser.stdin.flush()
                    else:
                        print(line.strip(), flush=True)
                check(browser.wait() == 0, 'browser assertions failed')

            # 只保留接口相对路径与状态，排除登录令牌、临时路径及用户身份文件。
            audit = (env.root / 'logs/ui.log').read_text('utf-8').splitlines()
            api = [line for line in audit if ' /api/' in line]
            if env.tools.energy:
                for line in api:
                    if ' /api/workbench/' in line:
                        print('Graph endpoint', line.split()[1].split('/')[-1], *line.split()[-2:])
            check(all(line.split()[-1] == line.split()[-2] for line in api), 'proxy status changed')
            prefix = '/api/control/spaces/' + json.loads(session.read_bytes())['spaceId'] + '/assets'
            requests = [line.replace(prefix, '/assets') for line in api if prefix in line]
            writes = [line for line in requests if line.startswith('POST ')]
            check(len(writes) == json.loads((output / 'checks.json').read_bytes())['posts'], 'unexpected POST')
            write(output / 'proxy.txt', '\n'.join(requests) + '\n')
            print('Verified Nginx audit', len(requests), 'asset requests,', len(writes), 'POST')
        finally:
            if server.poll() is None:
                server.stdin.write('\n')
                server.stdin.flush()
            server.wait(timeout=90)
    check(server.returncode == 0 and not session.exists(), 'isolated service cleanup')


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--energy', action='store_true', help='从编排画布核对已发布资源')
    for option in ('mysql', 'nginx', 'output'):
        parser.add_argument('--' + option, type=Path, required=True)
    args = parser.parse_args()
    args.nginx = args.nginx.resolve(strict=True)
    args.mysql = args.mysql.resolve(strict=True)
    with tempfile.TemporaryDirectory(prefix='metering-page-') as folder:
        lab = Environment(Path(folder), args)
        try:
            run(lab, args.output.resolve())
        finally:
            lab.close()
