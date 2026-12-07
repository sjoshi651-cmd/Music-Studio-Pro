import importlib.util
import json
from pathlib import Path

spec = importlib.util.spec_from_file_location("evidence", Path(__file__).with_name("regression-evidence.py"))
e = importlib.util.module_from_spec(spec)
spec.loader.exec_module(e)
expected = {
    "com.musicstudiopro.replacement.AuditCompletionRegressionTest#approvedExportJournalSurvivesNewRecoveryInstance",
    "com.musicstudiopro.replacement.SourceSafetyRegressionTest#namedReservedBankDigestExcludesByteIdenticalRenamedCopy",
}
assert expected <= e.inventory()
report = e.verify(Path("app/build/outputs/androidTest-results"), expected)
print(json.dumps(report, indent=2))
raise SystemExit(0 if report["status"] == "PASS" else 1)
