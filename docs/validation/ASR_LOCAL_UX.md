# ASR local — instalação, escolha e medição

O instalador concentra ações e preferências de desempenho. A escolha de um modelo identifica também a rota CPU/NPU, sem depender de um seletor global mutável. O lote memoriza rotas indisponíveis, mas executa só as disponíveis. A opção de envio remoto continua identificada pelo nome do modelo.

- Transferências de pacotes diferentes podem coexistir; operações sobre um mesmo recurso não devem corromper arquivos parciais ou a instalação. O progresso mostra o arquivo e MB decimais agrupados em pt-BR.
- A medição usa áudio de referência, 1 e depois pares até C+4. Exibir duração de áudio / tempo de processamento e latência até o primeiro texto observável, não o instante da carga nem uma estimativa. Separar o resultado salvo do valor aplicado pelo usuário.
- A Transcrição exibe métricas após o trabalho sem substituir o quadro do lote nem a saída do arquivo único.

## Aceite em aparelho

1. Iniciar dois downloads, interromper um, reabrir a tela e confirmar progresso independente e retomada. Verificar nomes, contadores e integridade final.
2. Nos dois modos, testar, fechar e reabrir, conferir tabela, tocar na recomendação, alterar manualmente e validar threads da próxima sessão. Com oito núcleos, esperar 1/2/4/6/8/10/12.
3. Conferir Parakeet antes/depois da instalação NPU, persistência do lote e seleção legada. Conferir alinhamento sob a seta e ausência do editor duplicado. Testar gravação e refino na Ocorrência.
4. Transcrever uma entrada, depois um lote com mais de um modelo. Conferir duração, velocidade, contagens e saídas, inclusive falha parcial. Não usar dados de produção.
