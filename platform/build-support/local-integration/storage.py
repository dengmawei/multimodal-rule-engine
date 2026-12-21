"""空实例迁移、最小读写与租户边界检查。SQL 仅用于本机一次性建库和探针。"""
import io
import time

from minio import Minio
from minio.credentials import StaticProvider
from minio.error import MinioAdminException, S3Error
from minio.minioadmin import MinioAdmin
import pymysql
import redis
from redis.backoff import NoBackoff
from redis.retry import Retry

from fixture import HOST, PLATFORM, check, port, secret, write


def start_mysql(env):
    """只初始化临时卷。管理连接仅供本轮建库、升级与恢复探针使用。"""
    number, password = port(), secret()
    data = env.root / "mysql"
    base = env.tools.mysql.resolve().parents[1]
    command = [env.tools.mysql, "--no-defaults", "--no-monitor", f"--basedir={base}", f"--datadir={data}",
               "--console", "--mysqlx=OFF", "--innodb-buffer-pool-size=64M"]
    env.start("initialize", command + ["--initialize-insecure"])
    init = write(env.root / "init.sql", f"ALTER USER 'root'@'localhost' IDENTIFIED BY '{password}';\n")
    env.start("mysql", command + [f"--bind-address={HOST}", f"--port={number}",
                                  f"--init-file={init}"], number)

    def connect(user, auth, database=None):
        return pymysql.connect(host=HOST, port=number, user=user, password=auth,
                               database=database, charset="utf8mb4", autocommit=True,
                               client_flag=pymysql.constants.CLIENT.MULTI_STATEMENTS,
                               connect_timeout=5, read_timeout=30)

    return number, password, connect


def mysql(env, *, acquisition=False):
    number, password, connect = start_mysql(env)
    roles = ("package", "control", "workbench") + (("asset",) if acquisition else ())
    names = {role: "gewu" + role for role in roles}
    passwords = {role: secret() for role in roles}
    counts = {}
    with connect("root", password) as admin, admin.cursor() as cursor:
        cursor.execute("SELECT VERSION()")
        version = cursor.fetchone()[0]
        check(version.startswith("8.0."), "MySQL 8.0 required")
        for role, schema in names.items():
            cursor.execute(f"CREATE DATABASE {schema} CHARACTER SET utf8mb4")
            cursor.execute(f"USE {schema}")
            folder = PLATFORM / (role + "-service") / "src/main/resources/db/migration"
            files = sorted(folder.glob("V*.sql"))
            check(files and all(path.name.startswith(f"V{i:03}__")
                                for i, path in enumerate(files, 1)), "migration sequence")
            applied = 0
            for path in files:
                # 包库 V002 仅补早期实验表。当前空库 V001 已含两列，须核对，不能吞掉任意重复列异常。
                if path.name == "V002__wp01_t02_use_holder.sql":
                    cursor.execute("SELECT COUNT(*) FROM information_schema.columns "
                                   "WHERE table_schema=DATABASE() AND table_name='package_material_reference' "
                                   "AND column_name IN ('holder_id','purpose')")
                    check(cursor.fetchone()[0] == 2, "incomplete package baseline")
                    continue
                cursor.execute(path.read_text(encoding="utf-8-sig"))
                while cursor.nextset():
                    pass
                applied += 1
            cursor.execute("SELECT COUNT(*), SUM(engine='InnoDB') FROM information_schema.tables "
                           "WHERE table_schema=DATABASE()")
            total, innodb = cursor.fetchone()
            check(total > 0 and total == innodb, "expected InnoDB")
            counts[role] = {"migrations": applied, "tables": total}
            cursor.execute("CREATE TABLE isolation_probe (id INT PRIMARY KEY) ENGINE=InnoDB")
            cursor.execute(f"CREATE USER '{role}'@'{HOST}' IDENTIFIED BY %s", (passwords[role],))
            cursor.execute(f"GRANT SELECT,INSERT,UPDATE,DELETE ON {schema}.* TO '{role}'@'{HOST}'")

    # 在已存在的同名表上拒绝跨库读写。只有 MySQL 明确报告命令被拒绝才算通过。
    denied = 0
    for role, schema in names.items():
        with connect(role, passwords[role], schema) as db, db.cursor() as cursor:
            cursor.execute("INSERT INTO isolation_probe VALUES (1)")
            cursor.execute("UPDATE isolation_probe SET id=2 WHERE id=1")
            cursor.execute("SELECT id FROM isolation_probe")
            check(cursor.fetchall() == ((2,),), "service readback")
            cursor.execute("DELETE FROM isolation_probe WHERE id=2")
            check(cursor.rowcount == 1, "service delete")
            for other in set(names.values()) - {schema}:
                for sql in (f"SELECT id FROM {other}.isolation_probe",
                            f"INSERT INTO {other}.isolation_probe VALUES (3)"):
                    try:
                        cursor.execute(sql)
                    except pymysql.MySQLError as exc:
                        check(exc.args[0] == 1142, "unexpected MySQL error")
                        denied += 1
                    else:
                        raise AssertionError("cross-schema access allowed")
    env.record("mysql", version=version, schemas=counts, denied1142=denied)
    def jdbc(role):
        return {"jdbc.url": f"jdbc:mysql://{HOST}:{number}/{names[role]}?serverTimezone=UTC"
                            "&characterEncoding=UTF-8&allowPublicKeyRetrieval=true",
                "jdbc.username": role, "jdbc.password": passwords[role]}

    if acquisition:
        return {role: jdbc(role) for role in roles}, lambda: connect("asset", passwords["asset"], names["asset"])
    return jdbc("package")


def storage(env):
    number = port()
    endpoint = f"{HOST}:{number}"
    owner, password = "owner" + env.id, secret()
    env.start("minio", [env.tools.minio, "server", "--address", endpoint, str(env.root / "objects")],
              number, {"MINIO_ROOT_USER": owner, "MINIO_ROOT_PASSWORD": password, "MINIO_BROWSER": "off"})
    root = Minio(endpoint, owner, password, secure=False)
    admin = MinioAdmin(endpoint=endpoint, credentials=StaticProvider(owner, password), secure=False)
    # 监听成功时 IAM 可能尚在初始化。只重试只读就绪探针，不重放建桶、授权或上传。
    deadline = time.monotonic() + 30
    while True:
        try:
            admin.user_list()
            break
        except MinioAdminException as error:
            if "Status: 503," not in str(error) or time.monotonic() >= deadline:
                raise
            time.sleep(.5)
    bucket, prefix = "gewu-" + env.id, "packages-" + env.id + "/"
    root.make_bucket(bucket)
    user, key = "pkg" + env.id, secret()
    arn = "arn:aws:s3:::" + bucket
    admin.user_add(user, key)
    # 包服务打开无版本号的材料前仍需核对桶版本策略。该只读权限不授予枚举或修改策略能力。
    admin.policy_add(user, policy={"Version": "2012-10-17", "Statement": [
        {"Effect": "Allow", "Action": ["s3:GetBucketLocation", "s3:GetBucketVersioning"],
         "Resource": [arn]},
        {"Effect": "Allow", "Action": ["s3:GetObject", "s3:PutObject", "s3:DeleteObject"],
         "Resource": [arn + "/" + prefix + "*"]}]})
    admin.policy_set(user, user=user)
    client = Minio(endpoint, user, key, secure=False)
    check(client.get_bucket_versioning(bucket).status is None, "expected new unversioned bucket")
    probe = prefix + "probe"
    client.put_object(bucket, probe, io.BytesIO(b"ok"), 2)
    with client.get_object(bucket, probe) as response:
        check(response.read() == b"ok", "object readback")
    client.remove_object(bucket, probe)
    # 兄弟前缀也归本轮空实例所有，放入真实对象，避免把对象不存在误判为权限隔离。
    root.put_object(bucket, "other/probe", io.BytesIO(b"x"), 1)
    for operation in (lambda: client.get_object(bucket, "other/probe"),
                      lambda: client.put_object(bucket, "other/probe", io.BytesIO(b"y"), 1)):
        try:
            operation()
        except S3Error as error:
            check(error.code == "AccessDenied", "unexpected S3 response")
        else:
            raise AssertionError("cross-prefix access allowed")
    env.record("minio", prefix=prefix, readback=True, accessDenied=2)
    return {"s3.endpoint": "http://" + endpoint, "s3.bucket": bucket, "s3.prefix": prefix,
            "s3.access-key": user, "s3.secret-key": key}


def cache(env):
    # 为两个所有者分别建进程和数据目录。故意使用同一个完整键，验证独立键空间与认证边界。
    key = "gewu:" + env.id + ":state"
    instances = {}
    for role in ("alpha", "beta"):
        folder = env.root / role
        folder.mkdir()
        number, password = port(), secret()
        config = write(folder / "redis.conf", f"""bind {HOST}
port {number}
maxclients 32
maxmemory 32mb
save ""
appendonly no
requirepass {password}
""")
        env.start(role, [env.tools.redis, config.name], number, cwd=folder)
        instances[role] = dict(host=HOST, port=number, password=password, socket_timeout=4, protocol=2)

    with redis.Redis(**instances["alpha"]) as first, redis.Redis(**instances["beta"]) as second:
        version = first.info("server")["redis_version"]
        check(second.info("server")["redis_version"] == version, "different Redis versions")
        check(first.dbsize() == second.dbsize() == 0, "nonempty Redis")
        first.set(key, "one")
        check(second.get(key) is None, "Redis key leaked")
        second.set(key, "two")
        for role, other in (("alpha", "beta"), ("beta", "alpha")):
            # 使用对方实例的口令。只有明确的认证拒绝才算通过，连接异常继续向外抛出。
            wrong = instances[role] | {"password": instances[other]["password"]}
            with redis.Redis(**wrong, retry=Retry(NoBackoff(), 0)) as peer:
                for operation in (lambda: peer.get(key), lambda: peer.set(key, "bad")):
                    try:
                        operation()
                    except redis.exceptions.AuthenticationError:
                        continue
                    raise AssertionError("Redis peer credential accepted")
        check(first.get(key) == b"one" and second.get(key) == b"two", "Redis isolation")
        check(first.delete(key) == 1 and second.get(key) == b"two", "Redis delete leaked")
        check(second.delete(key) == 1 and first.dbsize() == second.dbsize() == 0, "Redis residue")
        env.record("redis", version=version, dedicatedInstances=2, sameKeyIndependent=True,
                   peerAuthDenied=4, keysLeft=0)
