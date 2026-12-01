#!/bin/sh
# Builds lampara-docker for one target: build-engine.sh CC OUTPUT
# zstd's decoder (third_party, BSD) is compiled without our warnings-as-errors.
set -e
CC=$1; OUT=$2
HERE=$(cd "$(dirname "$0")" && pwd)
OBJ=$(mktemp -d)
for f in "$HERE"/third_party/zstd/common/*.c "$HERE"/third_party/zstd/decompress/*.c; do
  "$CC" -std=gnu11 -O2 -w -DZSTD_DISABLE_ASM -DZSTD_MULTITHREAD=0 -DZSTD_LEGACY_SUPPORT=0 -DXXH_NAMESPACE=ZSTD_ \
    -I"$HERE/third_party/zstd" -I"$HERE/third_party/zstd/common" -c "$f" -o "$OBJ/$(basename "$f" .c).o"
done
"$CC" -std=gnu11 -O2 -Wall -Wextra -Werror -Wno-format-truncation -I"$HERE/third_party/zstd" -static -s -o "$OUT" \
  "$HERE"/*.c "$OBJ"/*.o
rm -rf "$OBJ"
