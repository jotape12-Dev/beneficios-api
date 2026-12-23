"""Publica o resumo do Trivy e reprova com vulnerabilidade CRITICAL que tenha correção.

Sem verificação (scanner falhou ou não analisou pacotes), avisa; com --exigir-verificacao, reprova.

Uso: python3 -I sca_gate.py trivy-results.json [--exigir-verificacao]
"""
import json
import os
import sys
from collections import Counter

ORDER = {"CRITICAL": 0, "HIGH": 1, "MEDIUM": 2, "LOW": 3, "UNKNOWN": 4}


def evaluate(path):
    """Devolve (linhas do resumo, aviso ou None, achados que reprovam)."""
    lines = ["## Scan de Dependências Java (Trivy SCA)", ""]
    try:
        with open(path, encoding="utf-8") as fh:
            results = json.load(fh).get("Results") or []
    except (OSError, ValueError, AttributeError):
        warning = "SCA não verificado: o Trivy não gerou um resultado legível."
        return lines + [warning], warning, []

    pkgs, found = set(), {}
    for res in results:
        if res.get("Type") != "jar":
            continue
        pkgs.update((p.get("Name", ""), p.get("Version", "")) for p in res.get("Packages") or [])
        for v in res.get("Vulnerabilities") or []:
            key = (v.get("VulnerabilityID", ""), v.get("PkgName", ""), v.get("InstalledVersion", ""))
            found.setdefault(key, (v.get("Severity", "UNKNOWN"), v.get("FixedVersion") or ""))

    vulns = sorted(
        ((severity, *key, fixed) for key, (severity, fixed) in found.items()),
        key=lambda v: (ORDER.get(v[0], 9), v[1], v[2]),
    )
    blocking = [v for v in vulns if v[0] == "CRITICAL" and v[4]]
    counts = Counter(v[0] for v in vulns)
    lines += [
        f"Pacotes Java analisados (imagem `/app/app.jar`): **{len(pkgs)}**",
        f"Total de achados únicos: **{len(vulns)}** ("
        + ", ".join(f"{severity}: {counts[severity]}" for severity in ORDER) + ")",
        f"CRITICAL com correção (reprovam o job): **{len(blocking)}**",
        "",
    ]
    if vulns:
        lines += ["| Severidade | CVE | Pacote | Versão efetiva | Correção |", "|---|---|---|---|---|"]
        lines += [f"| {s} | {cve} | `{pkg}` | `{ver}` | `{fix or '-'}` |" for s, cve, pkg, ver, fix in vulns]
    warning = None
    if not pkgs:
        warning = "SCA não verificado: nenhum pacote Java foi analisado."
        lines.append(warning)
    elif not vulns:
        lines.append("Nenhuma vulnerabilidade reportada pelo Trivy nos pacotes Java analisados.")
    return lines, warning, blocking


def main(path, require_scan=False):
    lines, warning, blocking = evaluate(path)
    text = "\n".join(lines) + "\n"
    print(text)
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as fh:
            fh.write(text)
    if warning:
        print(f"::{'error' if require_scan else 'warning'} title=SCA::{warning}")
    for _, cve, pkg, installed, fixed in blocking:
        print(f"::error title=SCA::{cve} CRITICAL em {pkg} {installed}; corrigida em {fixed}")
    return 1 if blocking or (warning and require_scan) else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1], "--exigir-verificacao" in sys.argv[2:]))
