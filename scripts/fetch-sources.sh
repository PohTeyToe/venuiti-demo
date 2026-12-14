#!/usr/bin/env bash
# Downloads the public spec files this demo answers from, pinned so every run sees the same text.
# CA Baseline: HL7 Canada, github.com/HL7-Canada/ca-baseline, licensed under HL7's FHIR license (CC0).
# FHIR R4 core: hl7.org/fhir/R4, CC0 (hl7.org/fhir/R4/license.html).
set -euo pipefail
cd "$(dirname "$0")/.."
SHA=c3c630dc1c94e5c0d002cd123d2e4afabb101ae6
CA="https://raw.githubusercontent.com/HL7-Canada/ca-baseline/$SHA/input"
OUT=src/main/resources/corpus
mkdir -p "$OUT/ca-baseline/profiles" "$OUT/ca-baseline/pages" "$OUT/fhir-r4"
RES="medication medicationrequest medicationdispense medicationstatement medicationadministration patient practitioner practitionerrole"
for r in $RES; do
  curl -fsS "$CA/resources/structuredefinition-profile-$r.json" -o "$OUT/ca-baseline/profiles/profile-$r.json"
  curl -fsS "https://hl7.org/fhir/R4/$r.profile.json" -o "$OUT/fhir-r4/$r.profile.json"
  for part in intro notes; do
    curl -fsS "$CA/pagecontent/StructureDefinition-profile-$r-$part.md" -o "$OUT/ca-baseline/pages/profile-$r-$part.md" 2>/dev/null || rm -f "$OUT/ca-baseline/pages/profile-$r-$part.md"
  done
done
for p in index general-guidance security about; do
  curl -fsS "$CA/pagecontent/$p.md" -o "$OUT/ca-baseline/pages/$p.md"
done
echo "CA Baseline commit $SHA, FHIR R4 4.0.1, fetched $(date -u +%Y-%m-%dT%H:%MZ)" > "$OUT/FETCHED.txt"
ls -R "$OUT" | head -50
