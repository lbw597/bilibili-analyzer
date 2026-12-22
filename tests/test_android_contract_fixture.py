import json
from pathlib import Path
import re
import textwrap

from jsonschema import Draft202012Validator, FormatChecker


ROOT = Path(__file__).resolve().parents[1]


def test_android_kotlin_synthetic_report_matches_shared_v1_contract():
    source = (ROOT / "android/app/src/test/java/com/lbw597/bilibilianalyzer/"
              "MobileReportDecoderTest.kt").read_text(encoding="utf-8")
    match = re.search(r'private val validReport = """(.*?)"""\.trimIndent\(\)', source, re.S)
    assert match, "Kotlin decoder test fixture was not found"
    payload = textwrap.dedent(match.group(1)).strip()
    report = json.loads(payload)

    schema = json.loads((ROOT / "contracts/mobile-report-v1.schema.json").read_text(encoding="utf-8"))
    validator = Draft202012Validator(schema, format_checker=FormatChecker())
    validator.validate(report)
