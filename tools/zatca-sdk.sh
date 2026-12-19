#!/usr/bin/env bash
# Run the official ZATCA SDK on signed invoices: validation plus an invoice-hash comparison.
#
#   tools/zatca-sdk.sh spec/golden/*.xml
#   jq -r .signedXml response.json | base64 -d > /tmp/inv.xml && tools/zatca-sdk.sh /tmp/inv.xml
#
# ZATCA_SDK_HOME: the extracted SDK folder (default: the first zatca-*sdk* folder in the repo root).
# JAVA: java binary (default: java on PATH; tested with JDK 17 and 21).
# The SDK is downloaded separately from ZATCA, after accepting its terms; see spec/ZATCA-SDK.md.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SDK="${ZATCA_SDK_HOME:-$(ls -d "$ROOT"/zatca-*sdk*/ 2>/dev/null | head -1)}"
SDK="${SDK%/}"
[ -n "$SDK" ] && [ -d "$SDK/Apps" ] || { echo "SDK not found: set ZATCA_SDK_HOME to the extracted SDK folder" >&2; exit 2; }
[ $# -gt 0 ] || { echo "usage: $0 <signed-invoice.xml>..." >&2; exit 2; }
JAVA="${JAVA:-java}"
JAR="$(ls "$SDK"/Apps/cli-*-jar-with-dependencies.jar | head -1)"
VERSION="$(jq -r .version "$SDK/Apps/global.json")"
PASSWORD="$(jq -r .certPassword "$SDK/Apps/global.json")"

# install.sh only writes Configuration/config.json with absolute paths; run it once, in a subshell
[ -f "$SDK/.configured" ] || { (cd "$SDK" && bash install.sh) && touch "$SDK/.configured"; }

sdk() {
  (cd "$SDK/Apps" && SDK_CONFIG="$SDK/Configuration/config.json" "$JAVA" -Djdk.module.illegalAccess=deny \
    -Djdk.sunec.disableNative=false -jar "$JAR" --globalVersion "$VERSION" -certpassword "$PASSWORD" "$@" 2>&1)
}

status=0
for f in "$@"; do
  f="$(realpath "$f")"
  echo "== $(basename "$f")"
  out="$(sdk -validate -invoice "$f")"
  echo "$out" | grep -E "\] (XsdValidator|ValidationProcessorImpl) - \[(XSD|EN|KSA)\]" | sed 's/^.*Impl - /   /' || true
  echo "$out" | grep -E "CODE :" | sed 's/^.*CODE : /   FAIL /; s/ For more information.*//' || true
  echo "$out" | grep -q "GLOBAL VALIDATION RESULT = PASSED" && echo "   SDK validation: PASSED" || { echo "   SDK validation: FAILED"; status=1; }
  ours="$(python3 -c "import sys;from lxml import etree;print(etree.parse(sys.argv[1]).xpath('string(//*[local-name()=\"Reference\"][@Id=\"invoiceSignedData\"]/*[local-name()=\"DigestValue\"])'))" "$f")"
  theirs="$(sdk -generateHash -invoice "$f" | grep -oE "INVOICE HASH = [A-Za-z0-9+/=]+" | awk '{print $4}')"
  if [ "$ours" = "$theirs" ]; then echo "   invoice hash: SDK = ours ($ours)"; else echo "   invoice hash: DIFFERS sdk=$theirs ours=$ours"; status=1; fi
done
exit $status
