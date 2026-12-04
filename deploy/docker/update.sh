#!/usr/bin/env bash
# Update an existing source-based Compose deployment from a BaoTa/Linux terminal.
set -euo pipefail

fail() { printf '更新中止：%s\n' "$*" >&2; exit 1; }

# A startup label can be absent, e.g. when Compose used its default .env.
project_label() {
    docker inspect --format "{{with index .Config.Labels \"com.docker.compose.project.$2\"}}{{.}}{{end}}" "$1"
}

crawler_id() {
    docker ps -aq --no-trunc \
        --filter "label=com.docker.compose.project=$1" \
        --filter 'label=com.docker.compose.service=crawler' \
        --filter 'label=com.docker.compose.oneoff=False'
}

# Pipe the effective model and the existing container to Python. Both can
# contain credentials; keep them off the command line, disk and terminal.
check_model() {
    local repo=$1 container=$2
    shift 2
    {
        docker inspect --format '{{json .}}' "$container" || exit 1
        "$@" config --format json || exit 1
    } | python3 -c '
import json, os, sys

def check(condition, message):
    if not condition:
        sys.exit("更新中止：" + message)

try:
    current = json.loads(sys.stdin.readline())
    model = json.load(sys.stdin)
except (ValueError, OSError):
    sys.exit("更新中止：无法读取当前容器或 Compose 配置。")

repo = os.path.realpath(sys.argv[1])
service = model.get("services", {}).get("crawler", {})
build = service.get("build") or {}
context = os.path.realpath(build.get("context", "")) if build else ""
dockerfile = os.path.realpath(os.path.join(context, build.get("dockerfile", "Dockerfile")))
check(context == repo and dockerfile == os.path.realpath(os.path.join(repo, "deploy/docker/Dockerfile")),
      "原编排的 crawler 必须使用本仓库和 deploy/docker/Dockerfile 构建。")

old_env = dict(entry.split("=", 1) for entry in current["Config"]["Env"] if "=" in entry)
new_env = service.get("environment") or {}
# Existing stack credentials may have been supplied by the panel, not .env.
keys = set(new_env) | {k for k in old_env if k.startswith(("MYSQL_", "RABBITMQ_")) or k == "CRAWLER_STACK_CONFIG"}
check(all(old_env.get(k) == new_env.get(k) for k in keys),
      "解析出的容器环境与现有配置不同，请核对原编排的环境文件和终端环境变量。")

bindings = current["HostConfig"].get("PortBindings") or {}
old_ports = sorted((port, entry["HostIp"], entry["HostPort"]) for port, entries in bindings.items() for entry in entries or [])
new_ports = sorted((str(p["target"]) + "/" + p.get("protocol", "tcp"), p.get("host_ip", ""), str(p.get("published", "")))
                   for p in service.get("ports", []))
check(old_ports == new_ports, "发布端口或监听地址与现有容器不同，请核对原编排。")

old_mounts = {m["Destination"]: m for m in current["Mounts"] if m["Type"] in ("volume", "bind")}
new_mounts = {m["target"]: m for m in service.get("volumes", []) if m["type"] in ("volume", "bind")}
check(set(old_mounts) == set(new_mounts) and "/opt/crawler/backend/data" in old_mounts,
      "持久化挂载目录与已有容器不一致。")
for target, mount in new_mounts.items():
    old = old_mounts[target]
    check(old["Type"] == mount["type"] and old["RW"] == (not mount.get("read_only", False)),
          "持久化挂载类型或读写模式发生变化。")
    if mount["type"] == "volume":
        name = model.get("volumes", {}).get(mount.get("source"), {}).get("name")
        check(name and name == old.get("Name"), "解析出的持久卷与已有容器不同，请核对原编排项目和卷名。")
    else:
        check(os.path.realpath(mount["source"]) == os.path.realpath(old["Source"]), "绑定挂载的主机目录发生变化。")
' "$repo"
}

deploy() {
    local repo=$1 project=$2 container current_id work_dir config_files env_files file
    local -a compose config_paths env_paths
    container=$(crawler_id "$project")
    [[ -n $container && $container != *$'\n'* ]] || fail "项目 $project 中应有一个已有的 crawler 服务容器。可用 COMPOSE_PROJECT_NAME 指定原项目名。"

    work_dir=$(project_label "$container" working_dir)
    config_files=$(project_label "$container" config_files)
    env_files=$(project_label "$container" environment_file)
    [[ -d $work_dir && -n $config_files ]] || fail '原 Compose 工作目录或配置文件标签不存在。'
    cd -- "$work_dir"
    compose=(docker compose --project-directory "$work_dir" --project-name "$project")
    IFS=, read -r -a config_paths <<< "$config_files"
    for file in "${config_paths[@]}"; do
        [[ -r $file ]] || fail '无法读取原 Compose 配置文件。'
        compose+=(-f "$file")
    done
    if [[ -n $env_files ]]; then
        IFS=, read -r -a env_paths <<< "$env_files"
        for file in "${env_paths[@]}"; do
            [[ -r $file ]] || fail '无法读取原 Compose 环境文件。'
            compose+=(--env-file "$file")
        done
    fi

    check_model "$repo" "$container" "${compose[@]}"
    printf '正在构建 crawler，项目 %s，提交 %s\n' "$project" "$(git -C "$repo" rev-parse --short HEAD)"
    "${compose[@]}" build crawler
    current_id=$(crawler_id "$project")
    [[ $current_id == "$container" ]] || fail '构建期间原 crawler 容器已变化，请重新运行更新。'
    check_model "$repo" "$container" "${compose[@]}"
    printf '构建完成，正在替换 crawler 并等待健康检查。\n'
    # Never approve a Compose prompt to recreate a divergent volume.
    "${compose[@]}" up -d --no-build --no-deps --pull never --remove-orphans=false --wait --wait-timeout 180 crawler </dev/null || fail "容器更新未完成，请查看原项目 $project 的 crawler 日志，排障后可重新运行。"
    current_id=$(crawler_id "$project")
    [[ -n $current_id && $(docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{end}}' "$current_id") == healthy ]] || fail 'crawler 未报告 healthy，请检查原编排的健康检查与应用日志。'
    "${compose[@]}" ps crawler
}

update() {
    [[ $# == 0 ]] || fail '用法：bash /源码目录/deploy/docker/update.sh'
    local repo script lock_file remote_sha project
    repo=$(cd -P -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)
    cd -- "$repo"
    script="$repo/deploy/docker/update.sh"
    project=${COMPOSE_PROJECT_NAME:-crawler-platform}
    for tool in git docker flock python3; do
        command -v "$tool" >/dev/null || fail "缺少命令 $tool。"
    done
    docker compose version >/dev/null
    lock_file=$(git rev-parse --git-path crawler-update.lock)
    exec 9>"$lock_file"
    flock -n 9 || fail '此仓库正在更新，请稍后再试。'
    [[ $(git symbolic-ref --quiet --short HEAD) == main ]] || fail '请在部署仓库的 main 分支运行。'
    git fetch --no-tags origin main
    remote_sha=$(git rev-parse --verify FETCH_HEAD)
    git merge-base --is-ancestor HEAD "$remote_sha" || fail '本地 main 与 origin/main 无法快进，请先处理本地提交。'
    git merge --ff-only --no-autostash --no-overwrite-ignore "$remote_sha"
    # Load the deployment implementation from the fetched revision. The new
    # shell inherits fd 9, so the same lock covers both Git and Compose.
    exec bash -c 'source "$1"; deploy "$2" "$3"' crawler-update "$script" "$repo" "$project"
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then
    update "$@"
fi
