#!/bin/bash
# Bundles export.ts into OUT/export.mjs with the rolldown an installed payments client already has
# (NODE_MODULES=<its node_modules>; default examples/payments-client/node_modules, after `npm ci` there). Offline.
set -eu
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
NM=${NODE_MODULES:-$HERE/../../../../examples/payments-client/node_modules}
OUT=${OUT:-$PWD}
node "$NM/rolldown/bin/cli.mjs" "$HERE/export.ts" --platform node --format esm --file "$OUT/export.mjs" \
  --log-level warn >/dev/null
echo "EXPORT=$OUT/export.mjs"
