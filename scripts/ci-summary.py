"""Summarize unit test reports separately from out-of-process acceptance checks."""
import xml.etree.ElementTree as ET
from pathlib import Path

print("## Verification summary")
for module in ("core", "spring-runtime"):
    reports = list(Path(module, "target/surefire-reports").glob("TEST-*.xml"))
    if not reports:
        raise SystemExit(f"Missing JUnit reports for {module}")
    suites = [ET.parse(file).getroot() for file in reports]
    counts = {key: sum(int(suite.get(key, "0")) for suite in suites)
              for key in ("tests", "failures", "errors", "skipped")}
    if counts["tests"] <= counts["skipped"]:
        raise SystemExit(f"No tests ran in {module}")
    ran = counts["tests"] - counts["skipped"]
    print(f"- {module} ran {ran} {'test' if ran == 1 else 'tests'}, "
          f"{counts['failures']} failures, {counts['errors']} errors, {counts['skipped']} skipped.")

print("\nCore JUnit coverage excludes separately launched services and browsers.\n")
report = ET.parse("core/target/site/jacoco/jacoco.xml")
print("| Metric | Covered | Total | Coverage |\n| --- | ---: | ---: | ---: |")
for kind in ("LINE", "BRANCH", "INSTRUCTION"):
    metric = report.find(f"./counter[@type='{kind}']")
    covered = int(metric.attrib["covered"])
    total = covered + int(metric.attrib["missed"])
    print(f"| {kind} | {covered} | {total} | {covered / total:.2%} |")
