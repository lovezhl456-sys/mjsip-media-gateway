#!/usr/bin/env bash
# 只管理由本脚本在新目录内初始化的回环 MySQL。停止时只通过核对过的私有 socket 发 SHUTDOWN。
set +x
set -euo pipefail
umask 077

fail() { printf '%s\n' "$*" >&2; exit 1; }
action="${1:-}"
[[ $# -eq 1 ]] || fail '用法：local.sh init|start|stop|env|admin'
case "$action" in init|start|stop|env|admin) ;; *) fail '未知操作' ;; esac
[[ $(id -u) != 0 ]] || fail '请使用普通用户运行'
[[ "${ATD_MYSQL_DIR:-}" == /* && "$ATD_MYSQL_DIR" != */ ]] || fail '需指定 ATD_MYSQL_DIR 绝对路径'
[[ "${ATD_MYSQL_PORT:-}" =~ ^[1-9][0-9]{3,4}$ ]] && (( ATD_MYSQL_PORT >= 1024 && ATD_MYSQL_PORT <= 65535 )) \
    || fail 'ATD_MYSQL_PORT 需在 1024 至 65535 之间'
[[ "${MYSQL_HOME:-}" == /* ]] || fail '需指定 MYSQL_HOME 安装根目录'
base="$(cd -P "$MYSQL_HOME" && pwd -P)"
server="$base/bin/mysqld"
client="$base/bin/mysql"
[[ -x "$server" && -x "$client" ]] || fail 'MYSQL_HOME/bin 下缺少 mysqld 或 mysql'
script_dir="$(cd -P "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
parent="$(cd -P "$(dirname "$ATD_MYSQL_DIR")" && pwd -P)"
leaf="$(basename "$ATD_MYSQL_DIR")"
[[ "$leaf" != . && "$leaf" != .. ]] || fail '无效目录名'
root="$parent/$leaf"
[[ "$root" != *$'\n'* && "$root" != *$'\t'* && "$base" != *$'\n'* ]] || fail '目录不能包含制表符或换行'
port="$ATD_MYSQL_PORT"
socket="$root/db.sock"
pidfile="$root/mysql.pid"
data="$root/data"
mark="$root/instance"
envfile="$root/gateway.env"
admin_file="$root/admin.cnf"
(( $(printf %s "$socket" | wc -c) <= 95 )) || fail '私有 socket 路径太长，请选择更短的新目录'

# 不从其他实例的默认文件、登录文件或客户端环境读取配置。
unset MYSQL_HOME MYSQL_PWD MYSQL_HOST MYSQL_TCP_PORT MYSQL_UNIX_PORT MYSQL_GROUP_SUFFIX
export MYSQL_HISTFILE=/dev/null MYSQL_TEST_LOGIN_FILE="$root/.no-login-paths"
private_file() {
    [[ -f "$1" && -O "$1" && ! -L "$1" && "$(LC_ALL=C ls -ld "$1" | cut -c1-10)" == -rw------- ]]
}
uuid() {
    [[ -f "$data/auto.cnf" && ! -L "$data/auto.cnf" ]] || return 1
    sed -n 's/^server-uuid=//p' "$data/auto.cnf"
}
identity() { printf 'voice-gateway-mysql-1\n%s\n%s\n%s\n%s\n' "$base" "$root" "$port" "$1"; }
admin_connection() {
    "$client" --defaults-file="$admin_file" --protocol=SOCKET --socket="$socket" \
        --connect-timeout=3 --local-infile=0 "$@"
}
open_admin() { admin_connection --database=voice_gateway "$@"; }
bootstrap() {
    "$client" --no-defaults --protocol=SOCKET --socket="$socket" --user=root \
        --connect-timeout=3 --local-infile=0 "$@"
}
verify_server() {
    local login="$1" expected_port="$2" result expected pid
    [[ -S "$socket" && ! -L "$socket" && -O "$socket" && -f "$pidfile" && -O "$pidfile" && ! -L "$pidfile" ]] || return 1
    pid="$(cat "$pidfile")" || return 1
    [[ "$pid" =~ ^[1-9][0-9]*$ ]] && kill -0 "$pid" 2>/dev/null || return 1
    result="$("$login" --batch --raw --skip-column-names --execute='SELECT @@server_uuid, @@datadir, @@socket, @@pid_file, IF(@@skip_networking,0,@@port), @@bind_address')" || return 1
    expected="$(printf '%s\t%s/\t%s\t%s\t%s\t127.0.0.1' "$server_id" "$data" "$socket" "$pidfile" "$expected_port")"
    [[ "$result" == "$expected" ]]
}
start_server() {
    [[ ! -e "$pidfile" && ! -L "$pidfile" && ! -e "$socket" && ! -L "$socket" ]] || fail '已有 PID 文件或 socket，拒绝覆盖'
    "$server" --no-defaults --basedir="$base" --datadir="$data" --persisted-globals-load=OFF \
        --bind-address=127.0.0.1 --port="$port" --socket="$socket" --pid-file="$pidfile" \
        --log-error="$root/mysql.log" --mysqlx=OFF --skip-name-resolve --skip-log-bin \
        --local-infile=OFF --secure-file-priv=NULL --daemonize "$@"
}
shutdown_server() {
    verify_server open_admin "$1" || fail '无法核验服务身份，拒绝关闭'
    open_admin --execute='SHUTDOWN'
    local n
    for ((n=0; n<150; n++)); do
        if [[ ! -e "$pidfile" && ! -e "$socket" ]]; then return; fi
        sleep .1
    done
    fail '已请求关闭，仍在等待本实例回收'
}
if [[ "$action" == init ]]; then
    command -v openssl >/dev/null || fail '缺少 openssl'
    command -v git >/dev/null || fail '缺少 git，无法核对目录位置'
    project="$(git -C "$parent" rev-parse --show-toplevel 2>/dev/null || true)"
    [[ -z "$project" || "$root" == "$project"/.local/* ]] || fail '请使用 Git 外或工程 .local 下的新目录'
    [[ -r "$script_dir/schema.sql" ]] || fail '缺少 schema.sql'
    [[ -r "$script_dir/diagnostics.sql" ]] || fail '缺少 diagnostics.sql'
    mkdir -m 700 "$root" || fail '仅允许初始化不存在的新目录'
else
    [[ -d "$root" && -O "$root" && ! -L "$root" && "$(LC_ALL=C ls -ld "$root" | cut -c1-10)" == drwx------ ]] || fail '拒绝使用非本人私有目录'
    [[ -d "$data" && -O "$data" && ! -L "$data" ]] || fail '无效数据目录'
    private_file "$mark" && private_file "$envfile" && private_file "$admin_file" || fail '归属或私有文件权限不匹配'
    server_id="$(uuid)"
    [[ "$server_id" =~ ^[0-9a-fA-F-]{36}$ && "$(cat "$mark")" == "$(identity "$server_id")" ]] || fail '目录、安装、端口或实例标识不匹配'
fi
mkdir -m 700 "$root/.management-lock" || fail '已有管理操作占用此目录'
cleanup() {
    # 只在引导失败时收回已核对的新进程。无法证明归属时保留目录，不按 PID 杀进程。
    if [[ "${booting:-no}" == yes && -S "$socket" ]]; then
        if verify_server admin_connection 0 2>/dev/null; then
            admin_connection --execute='SHUTDOWN' >/dev/null 2>&1 || true
        elif verify_server bootstrap 0 2>/dev/null; then
            bootstrap --execute='SHUTDOWN' >/dev/null 2>&1 || true
        fi
    fi
    rmdir "$root/.management-lock"
}
booting=no
trap cleanup EXIT

case "$action" in
    init)
        # 初始化期间根用户只通过本机 0700 目录内的 socket 可达。账号设置完成前不开 TCP。
        admin_password="$(openssl rand -hex 32)"
        app_password="$(openssl rand -hex 32)"
        [[ "$admin_password" =~ ^[0-9a-f]{64}$ && "$app_password" =~ ^[0-9a-f]{64}$ ]] || fail '凭据生成失败'
        printf '[client]\nuser=root\npassword=%s\n' "$admin_password" > "$admin_file"
        {
            printf 'export MJSIP_ATD_DB_URL=jdbc:mysql://127.0.0.1:%s/voice_gateway\n' "$port"
            printf 'export MJSIP_ATD_DB_USER=atd_gateway\nexport MJSIP_ATD_DB_PASSWORD=%s\n' "$app_password"
            printf 'export MJSIP_ATD_DB_PROFILE=atd\n'
        } > "$envfile"
        chmod 600 "$envfile" "$admin_file"
        "$server" --no-defaults --initialize-insecure --basedir="$base" --datadir="$data" --log-error="$root/mysql.log"
        server_id="$(uuid)"
        [[ "$server_id" =~ ^[0-9a-fA-F-]{36}$ ]] || fail '无法获取新建实例标识'
        booting=yes
        start_server --skip-networking
        verify_server bootstrap 0 || fail '引导实例身份不匹配，拒绝写入'
        # 凭据仅经管道送入 mysql，禁止出现在参数、命令回显和错误摘要中。
        {
            printf "ALTER USER 'root'@'localhost' IDENTIFIED BY '%s';\n" "$admin_password"
            printf "CREATE DATABASE voice_gateway CHARACTER SET utf8mb4;\n"
            printf "CREATE USER 'atd_gateway'@'127.0.0.1' IDENTIFIED BY '%s';\n" "$app_password"
        } | bootstrap >/dev/null 2>&1 || fail '私有账号初始化失败'
        unset admin_password app_password
        open_admin < "$script_dir/schema.sql"
        open_admin < "$script_dir/diagnostics.sql"
        open_admin <<'SQL'
GRANT SELECT, UPDATE (allocated_usd) ON voice_gateway.atd_model_profile TO 'atd_gateway'@'127.0.0.1';
GRANT SELECT, INSERT, UPDATE (state,input_tokens,output_tokens,charged_usd,settled_at)
    ON voice_gateway.atd_model_request TO 'atd_gateway'@'127.0.0.1';
INSERT INTO atd_model_profile
    (profile_name, profile_version, endpoint, model, key_env, timeout_ms, max_output_tokens,
     input_usd_per_million, output_usd_per_million, budget_usd, call_limit_usd, disable_thinking, enabled)
VALUES ('atd',1,'http://127.0.0.1:19400/v1/chat/completions','mock','',15000,256,0,0,0,0,FALSE,FALSE);
SQL
        shutdown_server 0
        booting=no
        identity "$server_id" > "$mark"
        printf '%s\n' "$envfile"
        ;;
    start)
        start_server
        verify_server open_admin "$port" || fail '启动后未通过实例身份核对'
        printf '%s\n' "$envfile"
        ;;
    stop) shutdown_server "$port" ;;
    admin)
        verify_server open_admin "$port" || fail '不能在未核对的实例上执行管理命令'
        open_admin
        ;;
    env) printf '%s\n' "$envfile" ;;
esac
