#!/usr/bin/env bash
# Installs the Smie release this repository builds with on a GitHub runner.
set -euo pipefail
version=7.0.3
case "$(uname -s)-$(uname -m)" in
  Linux-x86_64) file=smie-linux-amd64 sha256=821b96457cec7d92f91bca1bb1a2c1a8c2aaefb2bcfd7b400d82029f41cb52cc ;;
  Darwin-arm64) file=smie-darwin-arm64 sha256=4f0af0da4b3f85d08d3f1c8cd349f97a2c136cba3c6dbd1f9c329ddded123206 ;;
  *) echo "No Smie release for $(uname -s) $(uname -m)" >&2; exit 1 ;;
esac
dir="$RUNNER_TEMP/smie"
mkdir -p "$dir"
curl --fail --silent --show-error --location --retry 3 --retry-all-errors -o "$dir/smie" \
  "https://github.com/beint-no/smie/releases/download/v$version/$file"
if command -v sha256sum >/dev/null; then
  echo "$sha256  $dir/smie" | sha256sum -c -
else
  echo "$sha256  $dir/smie" | shasum -a 256 --check
fi
chmod +x "$dir/smie"
echo "$dir" >> "$GITHUB_PATH"
