"""Dados sintéticos: CVEs e pacotes fictícios. Uso: python3 .github/scripts/test_sca_gate.py"""
import contextlib
import io
import json
import os
import tempfile
import unittest

import sca_gate


def vuln(severity, fixed=None, cve="CVE-0000-0001"):
    v = {"VulnerabilityID": cve, "PkgName": "exemplo:lib", "InstalledVersion": "1.0", "Severity": severity}
    if fixed is not None:
        v["FixedVersion"] = fixed
    return v


def jar(*vulns, kind="jar"):
    return {"Results": [{"Type": kind, "Packages": [{"Name": "exemplo:lib", "Version": "1.0"}],
                         "Vulnerabilities": list(vulns)}]}


class GateTest(unittest.TestCase):
    def run_gate(self, content, require_scan=False):
        with tempfile.TemporaryDirectory() as folder:
            path = os.path.join(folder, "r.json")
            if content is not None:
                with open(path, "w", encoding="utf-8") as fh:
                    fh.write(content if isinstance(content, str) else json.dumps(content))
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                code = sca_gate.main(path, require_scan)
            return code, out.getvalue()

    def test_critical_with_fix_fails(self):
        code, out = self.run_gate(jar(vuln("LOW", "2.0", "CVE-0000-0002"), vuln("CRITICAL", "1.1")))
        self.assertEqual(code, 1)
        self.assertIn("::error title=SCA::CVE-0000-0001 CRITICAL em exemplo:lib 1.0; corrigida em 1.1", out)
        self.assertEqual(out.count("::error"), 1)

    def test_everything_else_passes_but_is_listed(self):
        for name, v in {"critical sem correção": vuln("CRITICAL"), "correção vazia": vuln("CRITICAL", ""),
                        "high": vuln("HIGH", "1.1"), "medium": vuln("MEDIUM", "1.1"),
                        "low": vuln("LOW", "1.1"), "unknown": vuln("UNKNOWN", "1.1")}.items():
            with self.subTest(name):
                code, out = self.run_gate(jar(v))
                self.assertEqual(code, 0)
                self.assertIn(f"| {v['Severity']} | CVE-0000-0001 |", out)
                self.assertNotIn("::", out)

    def test_clean_report_passes_without_warning(self):
        code, out = self.run_gate(jar())
        self.assertEqual(code, 0)
        self.assertNotIn("::", out)

    def test_other_package_types_stay_out_of_scope(self):
        self.assertEqual(self.run_gate(jar(vuln("CRITICAL", "1.1"), kind="ubuntu"))[0], 0)

    def test_unverified_scan_passes_with_a_visible_warning(self):
        for content in (None, "", "{cortado", "[]", {}, {"Results": []}):
            with self.subTest(content=content):
                code, out = self.run_gate(content)
                self.assertEqual(code, 0)
                self.assertIn("::warning title=SCA::SCA não verificado", out)

    def test_unverified_scan_fails_when_required(self):
        for content in (None, "{cortado", {"Results": []}):
            with self.subTest(content=content):
                code, out = self.run_gate(content, require_scan=True)
                self.assertEqual(code, 1)
                self.assertIn("::error title=SCA::SCA não verificado", out)
        for report, expected in ((jar(), 0), (jar(vuln("CRITICAL")), 0), (jar(vuln("CRITICAL", "1.1")), 1)):
            with self.subTest(report=report):
                self.assertEqual(self.run_gate(report, require_scan=True)[0], expected)


if __name__ == "__main__":
    unittest.main()
