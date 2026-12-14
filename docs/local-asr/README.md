# ASR local — registro de distribuição e licenças

Inventário fechado do prefixo R2 `models/asr-local/v1/` do bucket
`sig-android` (base pública
`https://pub-6476622beda24c82875cb84f11f660ea.r2.dev/models/asr-local/v1/`).
O catálogo verificado embutido no APK é
`app/src/main/assets/local_asr/catalog-v1.json`; os hashes autoritativos
dos arquivos ficam também em `.github/r2-models.sha256`
(`asr-local/v1/<chave>`). Publicação somente por
`scripts/publish-local-asr.ps1` nos modos `Plan`/`VerifyLocal`/
`Publish`/`VerifyRemote` — nunca por sincronização ampla do bucket.

| Item | Licença registrada | NOTICE |
|---|---|---|
| Qualcomm Parakeet (NVIDIA/Qualcomm AI Hub, ONNX float + contexto HTP v81) | CC BY 4.0 (modelo original) | `notices/qualcomm.txt` |
| TAGARELA PT-BR (cadeia alexandreacff → joaorura, INT8) | CC BY 4.0 | `notices/tagarela.txt` |
| Parakeet TDT v3 PT-BR 30s (onnx-asr INT8, `alefiury`) | CC BY 4.0 (+ MIT no `nemo128.onnx`) | `notices/parakeet-ptbr-30s.txt` |
| Nemotron Speech 0.6B streaming (INT8 sherpa-onnx 320/560/1120 ms) | NVIDIA Open Model License | `notices/nemotron.txt` |
| Runtime Sherpa-ONNX 2.0.4 (JNI estático arm64-v8a/x86_64) | Apache-2.0 | `notices/sherpa-onnx.txt` |
| Amostra `bench_10s.wav` (SIG Windows) | projeto SIG | `notices/benchmark.txt` |

Estado desta etapa: inventário e publicador prontos nos modos sem
escrita (`Plan`, `VerifyLocal`, testes com cliente falso). A escrita no
R2 (`Publish`) e a leitura pública integral (`VerifyRemote`) dependem de
autorização e credencial do host para o bucket `sig-android` em etapa
separada da coordenação — item **BLOQUEADO** até lá, sem simular sucesso.
A redistribuição pública do contexto HTP, da amostra e do runtime deve
ser reconferida contra estes notices imediatamente antes de qualquer
`Publish`.
