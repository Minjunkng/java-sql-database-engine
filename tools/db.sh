#!/bin/sh
set -eu
project_root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
if [ ! -f "$project_root/build/.compiled" ]; then
    make -s -C "$project_root" all >&2
fi
exec sh "$project_root/tools/java.sh" -cp "$project_root/build" db.Main "$@"
