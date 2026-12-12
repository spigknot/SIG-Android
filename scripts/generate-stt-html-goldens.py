#!/usr/bin/env python3
"""Gera goldens do HTML de lote importando o gerador REAL do SIG Windows.

Uso (PowerShell, a partir da raiz Android):
    python -B scripts/generate-stt-html-goldens.py \
        --windows-src "D:/Projetos/SIG Windows/src" \
        --out E:/SIG2/SIG-ANDROID-ASR-LOCAL/t01/preparacao/goldens \
        --freeze app/src/test/resources/stt-html

Nao copia o algoritmo Kotlin: cria AudioJob sinteticos, chama
reporting.write_html_report do Windows e congela pares principal/problemas
com as entradas JSON e os SHA-256 dos fontes de referencia.
"""
import argparse
import hashlib
import json
import re
import shutil
import sys
from pathlib import Path


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def job(original_name, upload_name, cells):
    from domain_models import AudioJob  # noqa: WPS433 (import apos ajustar sys.path)

    j = AudioJob(
        original_path=Path(original_name),
        original_name=original_name,
        stem=Path(original_name).stem,
        mode="Transcrição normal",
        upload_path=Path(upload_name) if upload_name else None,
    )
    if cells:
        j.transcription = cells[0].get("text", "")
        j.error = cells[0].get("error", "")
        j.transcripts = [c.get("text", "") for c in cells[1:]]
        j.errors = [c.get("error", "") for c in cells[1:]]
        # O write_html_report le o detalhe por ATRIBUTO dinamico error_<i>
        # (como o _run_multi_transcriptions do Windows grava nos jobs reais).
        for index, cell in enumerate(cells[1:], start=2):
            setattr(j, f"error_{index}", cell.get("error", ""))
            setattr(j, f"transcription_{index}", cell.get("text", ""))
    return j


def case(name, models, jobs_spec, stats):
    return {"name": name, "models": models, "jobs": jobs_spec, "stats": stats}


CASES = [
    case(
        "m1_valid",
        ["servidor"],
        [
            {
                "original_name": "entrevista.wav",
                "upload_name": "entrevista.wav",
                "cells": [{"text": "Olá, mundo.\nSegunda linha."}],
            }
        ],
        [["Método", "Requisições individuais"], ["Arquivos", "1"], ["Servidor", "servidor"]],
    ),
    case(
        "m2_partial",
        ["Local (Qualcomm Parakeet)", "Grok STT"],
        [
            {
                "original_name": "a.wav",
                "upload_name": "a.wav",
                "cells": [{"text": "Texto do modelo um"}, {"error": "HTTP 401 chave invalida"}],
            },
            {
                "original_name": "b.wav",
                "upload_name": "b.wav",
                "cells": [{"error": "falha de rede"}, {"text": "Texto do modelo dois"}],
            },
        ],
        [["Método", "Requisições individuais"], ["Arquivos", "2"]],
    ),
    case(
        "m3_allfail",
        ["M1", "M2", "M3"],
        [
            {
                "original_name": "x.opus",
                "upload_name": "x.opus",
                "cells": [{"error": "erro um"}, {"text": ""}, {"error": ""}],
            }
        ],
        [["Arquivos", "1"]],
    ),
    case(
        "m4_last_valid_only",
        ["A", "B", "C", "D"],
        [
            {
                "original_name": "y.wav",
                "upload_name": "y.wav",
                "cells": [
                    {"error": "e1"},
                    {"text": ""},
                    {"error": "e3"},
                    {"text": "só o último respondeu"},
                ],
            }
        ],
        [["Arquivos", "1"]],
    ),
    case("empty_table", ["M1", "M2"], [], [["Arquivos", "0"]]),
    case(
        "m2_echo",
        ["servidor", "Local (TAGARELA PT-BR)"],
        [
            {
                "original_name": "eco.wav",
                "upload_name": "eco_enviado.wav",
                "cells": [
                    {"text": "eco_enviado.wav\nresto qualquer"},
                    {"text": "eco_enviado.wav"},
                ],
            }
        ],
        [["Arquivos", "1"]],
    ),
    case(
        "m1_weird",
        ["servidor"],
        [
            {
                "original_name": "áudio 'estranho' <teste> & cia.wav",
                "upload_name": "envio.wav",
                "cells": [
                    {
                        "text": (
                            "O'Neill disse \"aspas\" e <script>alert(1)</script> 🇧🇷\n"
                            "Acentuação: coração, informação, São Paulo.\n"
                            "URL_sem_espaços_https://exemplo.invalid/caminho/muito/longo/sem/quebra"
                        )
                    }
                ],
            },
            {
                "original_name": "segundo.wav",
                "upload_name": None,
                "cells": [{"text": ""}],
            },
        ],
        [["Arquivos", "2"], ["Servidor", "servidor (granite-speech-4.1-2b-nar)"]],
    ),
    case(
        "m6_max",
        ["M1", "M2", "M3", "M4", "M5", "M6"],
        [
            {
                "original_name": "z.wav",
                "upload_name": "z.wav",
                "cells": [
                    {"text": "um"},
                    {"text": "dois"},
                    {"error": "três falhou"},
                    {"text": "quatro"},
                    {"text": ""},
                    {"text": "seis"},
                ],
            }
        ],
        [["Arquivos", "1"]],
    ),
]


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--windows-src", default="D:/Projetos/SIG Windows/src")
    parser.add_argument(
        "--out",
        default="E:/SIG2/SIG-ANDROID-ASR-LOCAL/t01/preparacao/goldens",
    )
    parser.add_argument("--freeze", default="app/src/test/resources/stt-html")
    args = parser.parse_args()

    windows_src = Path(args.windows_src)
    if not (windows_src / "reporting.py").is_file():
        print(f"ERRO: reporting.py nao encontrado em {windows_src}", file=sys.stderr)
        return 2
    sys.path.insert(0, str(windows_src))
    import reporting  # noqa: E402 - gerador real do Windows

    out_root = Path(args.out)
    freeze_root = Path(args.freeze)
    sources = {
        "reporting.py": sha256(windows_src / "reporting.py"),
        "domain_models.py": sha256(windows_src / "domain_models.py"),
    }

    for spec in CASES:
        jobs = []
        for job_spec in spec["jobs"]:
            j = job(job_spec["original_name"], job_spec.get("upload_name"), job_spec["cells"])
            models = spec["models"]
            if models:
                j.model_name = models[0]
                j.model_names = list(models[1:])
            jobs.append(j)
        stats = [tuple(pair) for pair in spec["stats"]]
        case_out = out_root / spec["name"]
        case_out.mkdir(parents=True, exist_ok=True)
        main_path = case_out / "principal.html"
        reporting.write_html_report(jobs, main_path, stats)
        # write_html_report grava principal + transcricoes_com_problemas.html ao lado.
        problem_path = case_out / "transcricoes_com_problemas.html"
        inputs = {
            "models": spec["models"],
            "stats": spec["stats"],
            "jobs": spec["jobs"],
            "expected": {
                "principal.html": sha256(main_path),
                "transcricoes_com_problemas.html": sha256(problem_path),
            },
        }
        (case_out / "input.json").write_text(
            json.dumps(inputs, indent=2, ensure_ascii=False) + "\n",
            encoding="utf-8",
            newline="\n",
        )
        frozen = freeze_root / spec["name"]
        frozen.mkdir(parents=True, exist_ok=True)
        # Fixtures congelados em LF (regra \r+\n -> \n, a mesma do teste):
        # o relatorio do Windows grava CRLF (com um \r\r\n ocasional), e o
        # .gitattributes dos fixtures e eol=lf. Os SHA de "expected" sao
        # recalculados sobre os bytes congelados em LF.
        def _to_lf(src: Path) -> bytes:
            return re.sub(rb"\r+\n", b"\n", src.read_bytes())

        (frozen / "principal.html").write_bytes(_to_lf(main_path))
        (frozen / "transcricoes_com_problemas.html").write_bytes(_to_lf(problem_path))
        inputs["expected"] = {
            "principal.html": sha256(frozen / "principal.html"),
            "transcricoes_com_problemas.html": sha256(
                frozen / "transcricoes_com_problemas.html"
            ),
        }
        (frozen / "input.json").write_text(
            json.dumps(inputs, indent=2, ensure_ascii=False) + "\n",
            encoding="utf-8",
            newline="\n",
        )
        print(f"OK {spec['name']}")

    freeze_root.mkdir(parents=True, exist_ok=True)
    (freeze_root / "fontes.json").write_text(
        json.dumps({"sources": sources}, indent=2, ensure_ascii=False) + "\n",
        encoding="utf-8",
        newline="\n",
    )
    print(f"FONTES {sources}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
