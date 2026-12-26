#!/usr/bin/env bash
set -euo pipefail

pdf_directory=${1:-build/use-case-pdfs}
validator_url=${ARLINGTON_URL:-https://arlington.verapdf.org/api/validate/arlington2.0}

command -v qpdf >/dev/null || {
  echo "qpdf is required" >&2
  exit 2
}

if [ ! -d "$pdf_directory" ]; then
  echo "PDF directory not found: $pdf_directory" >&2
  exit 1
fi

pdfs=()
while IFS= read -r -d '' pdf; do
  pdfs+=("$pdf")
done < <(find "$pdf_directory" -maxdepth 1 -type f -name '*.pdf' -print0)

if [ "${#pdfs[@]}" -eq 0 ]; then
  echo "No PDF files found in $pdf_directory" >&2
  exit 1
fi

for pdf in "${pdfs[@]}"; do
  qpdf --check "$pdf" >/dev/null
  result=$(curl --fail --silent --show-error -F "file=@$pdf" "$validator_url")
  python3 -c '
import json
import sys

job = json.load(sys.stdin)["report"]["jobs"][0]
result = job["arlingtonResult"][0]
if not result["compliant"]:
    print(f"{sys.argv[1]}: Arlington PDF 2.0 validation failed", file=sys.stderr)
    print(json.dumps(result["details"]["ruleSummaries"], indent=2), file=sys.stderr)
    raise SystemExit(1)
print(f"{sys.argv[1]}: PDF 2.0 compliant")
' "$pdf" <<<"$result"
done
