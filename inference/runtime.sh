# 两个进程使用同一套独立模型环境。只给子进程传入本机推理所需的配置。
run_local_model() {
    local root python
    root="$(cd "${FISH_ROOT:?请设置 fish-realtime 工程根目录 FISH_ROOT}" && pwd -P)"
    python="${VOICE_MODEL_PYTHON:-$root/local_mac/vendor/AmphionLive/mac/.venv/bin/python}"
    if [[ "$python" != /* || ! -x "$python" || ! -d "$root/local_mac/models" ]]; then
        printf '%s\n' '需要模型解释器绝对路径和本机权重目录。' >&2
        exit 1
    fi
    umask 077
    cd "$root/local_mac"
    exec env -i HOME="$HOME" PATH="$PATH" LANG="${LANG:-en_US.UTF-8}" TMPDIR="${TMPDIR:-/tmp}" \
        FISH_ATD_RESIDENT="${FISH_ATD_RESIDENT:-off}" PYTHONPATH="$root/local_mac:$root/realtime" HF_HUB_OFFLINE=1 TRANSFORMERS_OFFLINE=1 \
        HF_HUB_DISABLE_TELEMETRY=1 TOKENIZERS_PARALLELISM=false OMP_NUM_THREADS=1 \
        "$python" -s -B -u "$@"
}
