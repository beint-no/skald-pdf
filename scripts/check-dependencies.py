#!/usr/bin/env python3
"""Fails when a packed module has a third-party runtime dependency. Run `smie bundle` first."""
from pathlib import Path
from xml.etree import ElementTree
import zipfile

NS = {"m": "http://maven.apache.org/POM/4.0.0"}
ALLOWED = {"no.beint.skaldpdf", "org.jspecify"}  # jspecify has only annotations
bundles = list((Path(__file__).resolve().parents[1] / ".smie/bundle").glob("*.zip"))
if len(bundles) != 1:
    raise SystemExit(f"Expected one bundle, found {len(bundles)}")
unexpected, checked = [], 0
with zipfile.ZipFile(bundles[0]) as archive:
    for name in archive.namelist():
        if not name.endswith(".pom"):
            continue
        checked += 1
        pom = ElementTree.fromstring(archive.read(name))
        module = pom.findtext("m:artifactId", namespaces=NS)
        allowed = ALLOWED | ({"no.beint.glimt"} if module == "skald-optimize-jpegli" else set())
        for dependency in pom.iterfind("m:dependencies/m:dependency", NS):
            group = dependency.findtext("m:groupId", namespaces=NS)
            if group not in allowed:
                unexpected.append(f"{module}: {group}:{dependency.findtext('m:artifactId', namespaces=NS)}")
if unexpected or not checked:
    raise SystemExit("Unexpected runtime dependencies: " + ", ".join(unexpected or ["no POM found"]))
print(f"{checked} modules have no third-party runtime dependencies")
