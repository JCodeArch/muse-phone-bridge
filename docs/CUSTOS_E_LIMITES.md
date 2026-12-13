# Custos e limites — Muse Phone Bridge

Item P2-4 do plano. Base: código no commit `3085813` (2026-12-12).
Objetivo: saber quanto cada serviço consome, qual é o teto gratuito e o
que acontece se ele estourar — antes de qualquer surpresa.

Como ler este documento:

- **Código** — lido direto do repositório (arquivo citado).
- **Docs do fornecedor** — página oficial consultada em 2026-12-12
  (links no fim). Preço e limite de fornecedor mudam; reconferir antes
  de decidir qualquer coisa com base nestes números.
- **Fato registrado, não verificável no código** — fato de conta
  (plano contratado, quota medida, decisão tomada) registrado nas
  notas do projeto, com data. Não dá para confirmar pelo repositório;
  a fonte de verdade é o painel da conta.

## Regra

**Nenhum serviço pago sem aprovação explícita do Jonathas.** Nada de
upgrade, plano pago ou cartão cadastrado por iniciativa do Muse. Se um
limite gratuito apertar, a resposta é otimizar o uso ou parar e
perguntar — nunca pagar. Foi por isso que o Render foi descartado como
hospedagem do relay: exigia cartão (fato registrado, não verificável
no código).

## Resumo

| Serviço | Para quê | Custo hoje | Teto que importa |
|---|---|---|---|
| Cloudflare Workers + Durable Objects | Relay entre Muse e celular | R$ 0 (plano gratuito, sem cartão — fato registrado) | 100 mil requests/dia em cada um dos dois medidores (abaixo) |
| Google Drive | Destino dos uploads do celular | R$ 0 adicional; consome espaço da conta | ~5,3 TB livres medidos em 2026-12-08 (fato registrado) |
| GitHub Actions | Build do APK a cada push | R$ 0 (repo público, runner padrão) | Armazenamento de artefatos: 500 MB no plano Free (ver seção própria) |

## Cloudflare — o relay

O Worker (`cloudflare-worker/src/index.js`) só repassa blobs cifrados
de ponta a ponta entre o Muse e o celular pareado, numa sala Durable
Object por aparelho, mais uma sala separada só para o registro de
presença. Ele não lê nem guarda arquivos.

### Dois medidores separados, cada um com teto próprio

Pelas docs oficiais da Cloudflare (consultadas em 2026-12-12), o plano
Workers Free tem **dois** limites diários independentes que nos
afetam, e é fácil confundir os dois:

1. **Requests do Worker: 100.000/dia.** Conta cada requisição HTTP que
   chega ao Worker. A conexão WebSocket conta **1** (o upgrade
   inicial); as mensagens WebSocket que passam pelo Worker **não**
   contam neste medidor.
2. **Requests do Durable Object: 100.000/dia.** Conta o que chega ao
   objeto: requisições HTTP internas, e mensagens WebSocket
   **recebidas** numa razão de **20:1** (100 mensagens = 5 requests).
   Mensagens enviadas pelo objeto e pings de protocolo WebSocket são
   gratuitos. Atenção: o nosso ping é de aplicação
   (`{"type":"ping"}` em JSON, código em `RelayClient.kt` e
   `muse_relay_e2e.py`), não ping de protocolo — ele conta como
   mensagem recebida, na razão 20:1.

Além dos requests, o Durable Object gratuito tem, por dia: **13.000
GB-s de duração** (tempo de objeto acordado, cobrado a 128 MB por
objeto), **5 milhões de linhas lidas** e **100.000 linhas escritas**
no armazenamento SQLite, e 5 GB de dados guardados no total. O nosso
`wrangler.toml` usa `new_sqlite_classes`, que é o backend do plano
gratuito.

Os limites diários resetam às **00:00 UTC** (21:00 no horário de
Brasília da véspera). Estourar um limite no plano gratuito **não gera
fatura**: as operações daquele tipo passam a falhar com erro até o
reset. O plano pago custa a partir de US$ 5/mês e só entra com upgrade
manual (docs do fornecedor; a conta estar no plano gratuito, sem
cartão, é fato registrado, não verificável no código).

### O que conta no nosso desenho

Lido do código do Worker, do app e dos clientes:

| Evento | Worker | Durable Object | Armazenamento |
|---|---|---|---|
| Celular ou Muse conecta (WebSocket + `hello`) | 1 | 1 (criação da conexão) + 1/20 (o `hello`) | — |
| Ping do celular, a cada 25 s | 0 | 1/20 (mensagem) **+ 1** (escrita de presença, abaixo) | 1 linha escrita |
| Ping do Muse, a cada 25 s enquanto conectado | 0 | 1/20 | — |
| Blob de comando ou de resultado | 0 | 1/20 por blob recebido; o repasse ao outro lado é envio, gratuito | — |
| `GET /presence/<watch_id>` do watcher, a cada 5 min | 1 | 1 | 1 linha lida |
| Arquivo enviado pelo relay (`send`): chunks de 320 KB, cada um com ack | 0 | 2 mensagens por chunk = 1/10 por 320 KB | — |
| Upload direto ao Drive (`upload_to_drive`) | 0 | só o comando e os blobs de progresso; o arquivo **não** passa pelo relay | — |

O item que mais pesa não é comando nem arquivo: é a **escrita de
presença**. A cada ping do celular (25 s), o Worker chama
`updatePresence(true)`, que faz uma requisição interna ao objeto da
sala `watch:<watch_id>` e grava o registro (`storage.put`). Ou seja,
cada ping do celular custa ~1,05 request de Durable Object e 1 linha
escrita — vinte vezes mais que o ping em si. É barato mesmo assim,
como mostram as contas abaixo, mas é o maior consumidor do desenho.

### Estimativa de consumo diário (contas mostradas)

Base: celular conectado 24 h pingando a cada 25 s =
86.400 ÷ 25 = **3.456 pings/dia**. Watcher a cada 5 min =
24 × 60 ÷ 5 = **288 consultas/dia**.

**(a) Celular conectado 24 h, só heartbeat, ninguém usando**

- Worker: 288 (watcher) + ~1 conexão ≈ **290/dia = 0,3% do teto**.
- Durable Object: 3.456 escritas de presença + 3.456÷20 ≈ 173 dos
  pings + 288 leituras do watcher ≈ **3.920/dia = 3,9% do teto**.
- Linhas escritas: 3.456 = 3,5% do teto. Linhas lidas: 288, desprezível
  frente a 5 milhões.
- **Margem: ~25× no medidor mais apertado** (Durable Object).

**(b) Uso normal: (a) + 10 sessões de comandos no dia**

Premissa declarada: cada sessão = 1 conexão do Muse, 30 min conectado
(1.800 ÷ 25 = 72 pings) e 100 blobs trocados.

- Por sessão: Worker +1; Durable Object ≈ 1 (conexão) + 72÷20 (pings)
  + 100÷20 (blobs) ≈ 9,6.
- Totais: Worker ≈ **300/dia (0,3%)**; Durable Object ≈ **4.020/dia
  (4,0%)**. Margem ~25×.

**(c) Uso intenso: (a) + organizar 1.000 arquivos + subir 5 GB ao Drive
+ baixar 2 GB pelo relay + Muse conectado 8 h**

Premissas declaradas, todas por cima: 10 blobs por arquivo organizado;
1 blob de progresso por chunk de 256 KB do upload (o app pode mandar
menos); chunks de 320 KB com ack no `send`.

- Organizar: 10.000 blobs ÷ 20 = 500 requests de Durable Object.
- Upload ao Drive: 5 GB ÷ 256 KB ≈ 20.000 blobs de progresso ÷ 20 =
  1.000. (Os 5 GB em si vão do celular direto ao Drive.)
- `send` de 2 GB: 2 GB ÷ 320 KB ≈ 6.550 chunks × 2 mensagens ÷ 20 ≈
  655.
- Muse 8 h pingando: 28.800 ÷ 25 = 1.152 pings ÷ 20 ≈ 58.
- Totais: Worker ≈ **310/dia (0,3%)**; Durable Object ≈ 3.920 + 500 +
  1.000 + 655 + 58 ≈ **6.130/dia (6,1%)**. **Margem ~16×** no medidor
  mais apertado, ~320× no Worker.

Para estourar o teto de Durable Object num dia seria preciso, por
exemplo, ~2 milhões de mensagens WebSocket recebidas, ou o watcher
consultando presença a cada ~0,9 s em vez de a cada 5 min. O caminho
realista de estouro não é uso: é **loop de reconexão** (cada conexão
custa 1 request de Worker; reconectar a cada 5 s o dia inteiro seriam
17.280, 17% do teto) ou um cliente defeituoso inundando blobs. Se um
dia o consumo subir sem explicação, procurar loop antes de pensar em
plano pago.

### Duração do Durable Object: o medidor a vigiar

Requests têm margem larga; **duração** é o medidor teoricamente mais
apertado. O Worker usa a API de hibernação (`state.acceptWebSocket`),
então objeto ocioso elegível a hibernar não cobra duração — entre um
ping e outro, a sala deve hibernar e a duração ficar perto de zero.
Mas o teto de referência: um objeto acordado 24 h cobra
0,125 GB × 86.400 s = **10.800 GB-s, 83% do teto diário de 13.000**.
Uma sala sempre acordada cabe; duas (a sala do aparelho e a sala de
presença) acordadas o dia inteiro estourariam. O que poderia manter a
sala acordada é trabalho pendente a cada ping — a escrita de presença
é disparada com `waitUntil` a cada 25 s e normalmente resolve em
milissegundos, mas isso **não foi medido**: o consumo real de duração
só aparece no painel da Cloudflare (fato de conta, não verificável no
código). Recomendação: conferir esse número no painel uma vez; se
estiver perto do teto, a correção é espaçar a escrita de presença
(abaixo), não pagar plano.

Otimização disponível, **não implementada** (exige deploy, decisão do
Jonathas): gravar presença no máximo a cada 60 s em vez de a cada ping
de 25 s. O registro de presença vale por 120 s
(`PRESENCE_MAX_AGE_MS`), então 60 s mantém folga de um ciclo perdido e
corta o maior consumidor de 3.456 para 1.440 escritas/dia. Não usar
`setWebSocketAutoResponse` para o ping: ele responderia sem acordar o
objeto, mas também sem renovar presença nem `lastSeen`, quebrando a
detecção de socket morto dos dois lados.

### Se o teto estourar

- **Não vem fatura.** No plano gratuito, sem cartão, o excesso vira
  erro, não cobrança (docs do fornecedor + fato registrado da conta).
- As operações do medidor estourado falham até o reset das 00:00 UTC
  (21:00 em Brasília). Na prática: celular inalcançável pelo relay até
  lá; o watcher de presença também passa a receber erro.
- **Nenhum dado se perde no aparelho**: arquivos, pareamento e
  permissões vivem no celular; o relay não guarda nada além do
  registro de presença (um booleano com horário). Upload ao Drive já
  concluído não é afetado; upload em andamento é do celular para o
  Drive e não depende do relay depois de iniciado.
- Ao resetar, tudo volta sozinho, sem ação manual.

Nota: falha do watcher de presença não é, por si, sinal de teto
estourado — o consumo dele é 288 requests/dia (0,3%). Diagnóstico de
falha do watcher é assunto de rede/ambiente, não de custo.

## Google Drive

- Quota medida em **2026-12-08: ~5,3 TB livres**, de ~5,5 TB no total,
  com ~175 GB usados (fato registrado, não verificável no código —
  reconferir no painel do Google antes de um upload grande; o app deve
  checar o espaço livre antes de uploads grandes, conforme as
  instruções que ele envia ao Muse).
- O que o upload consome é **espaço da conta**, no tamanho do arquivo,
  mais a banda e a bateria do celular. Não há custo por upload
  registrado no plano atual; o limite prático é a quota de espaço.
- O app pede só o escopo **`DRIVE_FILE`** (`DriveAccount.kt`): ele só
  enxerga arquivos que ele mesmo criou ou que o usuário abriu com ele
  — não tem acesso ao Drive inteiro.
- Upload é resumível, em chunks de 256 KB (`DriveUpload.kt`), direto
  do celular ao Drive, e por padrão só no Wi-Fi (liberável na aba
  Drive do app). Arquivo grande interrompido retoma de onde parou em
  vez de recomeçar — e de gastar banda duas vezes.

## GitHub Actions — build do APK

O workflow `.github/workflows/build-apk.yml` roda a cada push na
`main` (e manualmente): runner `ubuntu-latest`, JDK 17,
`assembleRelease`, e publica o APK como artefato chamado "Muse
Bridge".

- **Minutos de build: R$ 0.** O repositório é público e o runner é o
  padrão; pelas regras do GitHub, Actions em repo público com runner
  padrão não consome a cota de minutos nem cobra. Se o repo um dia
  virar privado, cada build passa a consumir a cota mensal do plano —
  rever este documento antes dessa mudança.
- **Artefatos: o ponto de atenção.** O workflow não define
  `retention-days`, então vale a retenção padrão de **90 dias**. O
  armazenamento de artefatos tem cota própria (500 MB no plano Free,
  compartilhada com Packages; acima disso o GitHub cobra por
  GB-mês ou bloqueia, conforme a conta ter ou não forma de pagamento —
  plano e pagamento da conta são fato registrado/não verificável no
  código). Conta com o tamanho registrado dos APKs recentes (~8,7 MB):
  500 ÷ 8,7 ≈ **57 artefatos** cabem na cota. Em regime, sustentar
  mais de ~0,64 build/dia (57 ÷ 90 dias) estoura a cota — e em dias de
  desenvolvimento intenso já houve vários pushes por dia. O valor em
  jogo é pequeno (1 build/dia em regime ≈ 783 MB guardados, ~283 MB
  acima da cota ≈ US$ 0,07/mês às taxas publicadas), mas a regra deste
  projeto é zero cobrança sem aprovação, e artefato velho não tem
  valor: o APK entregue é arquivado fora do GitHub com SHA-256.
  Correção proposta, **não implementada**: `retention-days: 7` no
  passo de upload do artefato (7 builds/dia em regime = ~61 MB, bem
  dentro da cota), ou apagar artefatos antigos periodicamente.
- Segredos de assinatura ficam nos secrets do repositório; custo zero
  e nenhum segredo neste documento.

## O que não usamos

- **Render**: descartado por exigir cartão (fato registrado).
- Nenhum outro serviço hospeda parte do Bridge hoje: relay na
  Cloudflare, arquivos no celular e no Drive, build no GitHub. A pasta
  `server/` no repo é alternativa não implantada; se um dia for usada,
  este documento precisa de uma seção para ela antes do deploy.

## Sem prova / a verificar no painel

1. Consumo real de **duração** (GB-s/dia) das duas salas no painel da
   Cloudflare — a estimativa diz perto de zero com hibernação, mas
   nunca foi medido.
2. Requests reais por dia nos dois medidores, para validar as contas
   dos cenários (a)–(c) contra o uso de verdade.
3. Quota atual do Drive (a medição é de 2026-12-08).
4. Plano da conta GitHub e uso atual de armazenamento de artefatos.

## Fontes

- Código: `cloudflare-worker/src/index.js`, `cloudflare-worker/wrangler.toml`,
  `app/src/main/java/com/jonathas/musebridge/RelayClient.kt`,
  `DriveAccount.kt`, `DriveUpload.kt`, `RelayService.kt`,
  `muse_relay_e2e.py`, `muse_relay_watch.py`,
  `.github/workflows/build-apk.yml` (commit `3085813`).
- Cloudflare, Workers pricing:
  https://developers.cloudflare.com/workers/platform/pricing/
- Cloudflare, Durable Objects pricing:
  https://developers.cloudflare.com/durable-objects/platform/pricing
- GitHub Actions: regras de minutos em repo público, retenção padrão
  de 90 dias e cota de artefatos conforme a documentação de billing do
  GitHub (consultada em 2026-12-12).
