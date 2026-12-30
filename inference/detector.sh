#!/bin/bash
set -euo pipefail
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
source "$here/runtime.sh"
run_local_model "$here/detector.py" "$@"
