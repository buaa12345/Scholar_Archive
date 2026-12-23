"""Summarize unit test reports separately from out-of-process acceptance checks."""
import json
import subprocess
import sys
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

def show(path, label):
    print(f"\n### {label}\n")
    report = ET.parse(path)
    print("| Metric | Covered | Total | Coverage |\n| --- | ---: | ---: | ---: |")
    for kind in ("LINE", "BRANCH", "INSTRUCTION"):
        metric = report.find(f"./counter[@type='{kind}']")
        covered = int(metric.attrib["covered"])
        total = covered + int(metric.attrib["missed"])
        print(f"| {kind} | {covered} | {total} | {covered / total:.2%} |")
        if kind == "LINE":
            lines = covered, total
    return lines


show("core/target/site/jacoco/jacoco.xml", "Core JUnit")
if len(sys.argv) > 1:
    modules = ("core", "spring-runtime", "online", "search-service", "crawl-control", "crawl-executor", "data-executor")
    sessions = ("online", "search", "crawl-control", "crawl-executor", "data-executor", "gateway",
                "migration0", "migration1", "HarvestBatchCheck", "StatisticsCheck")
    inputs = [Path(m, "target/jacoco.exec") for m in modules[:2]]
    inputs += [Path("target/coverage", name + ".exec") for name in sessions]
    for file in inputs:
        if not file.is_file() or not file.stat().st_size:
            raise SystemExit(f"Missing coverage for {file}")
    out = Path("target/combined")
    out.mkdir(parents=True, exist_ok=True)
    cmd = ["java", "-jar", sys.argv[1], "report", *inputs, "--name", "Scholar Archive"]
    for module in modules:
        cmd.extend(["--classfiles", Path(module, "target/classes"), "--sourcefiles", Path(module, "src/main/java")])
    result = subprocess.run([*cmd, "--xml", out / "jacoco.xml", "--csv", out / "jacoco.csv",
                             "--html", out / "html"], check=True, stdout=subprocess.PIPE, text=True)
    java, java_total = show(out / "jacoco.xml", "All Java production modules, JUnit and integration tests")
    browser = json.loads(Path("target/coverage/web.json").read_text(encoding="utf-8"))
    web, web_total = browser["lines"]["covered"], browser["lines"]["total"]
    if not 0 < web <= web_total:
        raise SystemExit("Invalid browser coverage")
    overall, total = java + web, java_total + web_total
    print("\n### Production line coverage\n")
    print("| Sources | Covered | Total | Coverage |\n| --- | ---: | ---: | ---: |")
    for label, hits, count in (("Java", java, java_total), ("Vue and TypeScript", web, web_total),
                               ("All sources", overall, total)):
        print(f"| {label} | {hits} | {count} | {hits/count:.2%} |")
    if java * 5 <= java_total * 4 or overall * 5 <= total * 4:
        raise SystemExit("Both Java and project line coverage must exceed 80%")
