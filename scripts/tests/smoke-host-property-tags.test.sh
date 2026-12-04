#!/usr/bin/env bash
# The smoke host names its property tags by hand, in C, so nothing generated keeps them in
# step with the Rust schema. When the HTML text properties moved to 110 and the C kept Font
# at 100, the smoke host set Decorations, a code editor property, on a Text node. The
# renderer reported it as a protocol error on every run, which nobody saw until the iOS
# smoke test started failing on protocol errors. This holds each PROP_ tag in the C to the
# tag of the same property in compose-rust/src/schema.rs.
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
c_file="$root/renderer/desktop/c/smoke_host.c"
schema="$root/compose-rust/src/schema.rs"
# The PropertyKind enum, as `Name tag` lines.
rust_tags="$(sed -n '/PROPERTY_SCHEMA, PropertyKind {/,/^});/p' "$schema" |
    sed -nE 's/^ +([A-Za-z0-9]+) = ([0-9]+),.*/\1 \2/p')"
[[ -n "$rust_tags" ]] || { echo "FAIL  the PropertyKind enum was not found in $schema" >&2; exit 1; }
# PROP_TYPE_ROLE = 13 becomes `TypeRole 13`.
c_tags="$(sed -n '/PropertyKind tags/,/};/p' "$c_file" | grep -oE 'PROP_[A-Z0-9_]+ = [0-9]+' |
    awk '{ name = substr($1, 6); out = ""; n = split(tolower(name), parts, "_");
           for (i = 1; i <= n; i++) out = out toupper(substr(parts[i], 1, 1)) substr(parts[i], 2);
           print out, $3 }')"
[[ -n "$c_tags" ]] || { echo "FAIL  no PROP_ tags were found in $c_file" >&2; exit 1; }
failures=0
while read -r name tag; do
    want="$(awk -v n="$name" '$1 == n { print $2 }' <<<"$rust_tags")"
    if [[ -z "$want" ]]; then
        echo "FAIL  the smoke host names PropertyKind::$name, which the schema does not have" >&2
        failures=$((failures + 1))
    elif [[ "$want" != "$tag" ]]; then
        echo "FAIL  the smoke host sends PropertyKind::$name as $tag, the schema says $want" >&2
        failures=$((failures + 1))
    fi
done <<<"$c_tags"
(( failures == 0 )) || exit 1
echo "ok    every property tag the smoke host sends matches the schema"
