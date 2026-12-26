#!/usr/bin/env bash
# Installs the Smie release this repository builds with on a GitHub runner.
set -euo pipefail
version=7.0.6
case "$(uname -s)-$(uname -m)" in
  Linux-x86_64) file=smie-linux-amd64 sha256=d34418f2699495689d796649ebeb342f64c9e9433707aac71878495802e3b3ef ;;
  Darwin-arm64) file=smie-darwin-arm64 sha256=7e41f867a138892f07c780cb0272891f41b7ba07dfb71a62e5c7d53c5924202c ;;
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
