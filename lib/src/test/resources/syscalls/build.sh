#!/usr/bin/env bash
# Same linker settings as sbpf-ir/tests/programs/build.sh, taken from the installed Rust targets.
set -euo pipefail
cd "$(dirname "$0")"
tools="${PLATFORM_TOOLS:-$HOME/.cache/solana/v1.57/platform-tools}"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
for arch in v0 v3; do
    case "$arch" in
        v0) target=sbpf-solana-solana cpu=generic ;;
        v3) target=sbpfv3-solana-solana cpu=v3 ;;
    esac
    "$tools/rust/bin/rustc" --print target-spec-json -Z unstable-options --target "$target" |
        python3 -c '
import json, sys
spec = json.load(sys.stdin)
open(sys.argv[1], "w").write(spec["link-script"])
print("\n".join(spec["pre-link-args"]["gnu-lld"]))
' "$tmp/link.ld" > "$tmp/args"
    args=()
    while IFS= read -r arg; do args+=("$arg"); done < "$tmp/args"
    "$tools/llvm/bin/clang" --target=sbf -mcpu="$cpu" -D"$arch" -c syscalls.S -o "$tmp/asm.o"
    "$tools/llvm/bin/ld.lld" "${args[@]}" -shared -e entrypoint -T "$tmp/link.ld" "$tmp/asm.o" -o "syscalls.$arch.so"
done
