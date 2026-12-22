# Arquitetura — Muse Phone Bridge

> **Escopo deste documento:** o sistema como ele está no commit `3085813`
> (build #185, P0 completo). Cada número e cada afirmação abaixo vêm do
> código desse commit; a fonte é citada como `arquivo:classe` ou
> `arquivo:CONSTANTE`. Alterações ainda não commitadas na working tree
> (trabalho P1 em implementação, não entregue) **não** fazem parte desta
> descrição. Onde o código diverge do que se acreditava — ou do que os
> próprios comentários dizem — isso está registrado na seção
> [Divergências e lacunas conhecidas](#divergências-e-lacunas-conhecidas-no-head),
> em vez de ser escondido.

## Visão geral

O Muse Phone Bridge é um app Android no celular do próprio usuário que
funciona como extensão do Muse: o Muse manda comandos (contar, listar,
buscar, enviar um arquivo, subir um arquivo direto ao Google Drive,
ajudar na tela dentro de uma sessão autorizada) e o app executa no
aparelho e devolve o resultado.

O celular está atrás de NAT/dados móveis, então ninguém abre conexão de
entrada para ele: **os dois lados abrem conexão de saída** para um relay
WebSocket no Cloudflare Workers e se encontram numa "sala". O relay só
repassa blobs opacos — o conteúdo viaja criptografado de ponta a ponta
(protocolo E2E v2), então o relay não lê comandos, nomes de arquivo nem
conteúdo. Uploads grandes não passam pelo Muse: o app sobe o arquivo
direto do celular para o Google Drive do usuário.

```
┌────────────────────┐   wss:// (TLS)    ┌─────────────────────────┐
│  Muse (scripts     │ ─────────────────▶│  Relay Cloudflare       │
│  Python na raiz    │   hello/blob/     │  Workers + Durable      │
│  do repo)          │   ping            │  Objects (uma sala por  │
└────────────────────┘                   │  token de pareamento)   │
          ▲                              └───────────┬─────────────┘
          │ blobs E2E v2 (ECDH P-256 efêmero,        │ blobs opacos
          │ AES-256-GCM, HMAC, anti-replay)          ▼
┌─────────┴──────────┐                   ┌─────────────────────────┐
│  Google Drive      │◀── upload direto ─│  App Android            │
│  (conta do usuário,│    resumível      │  (RelayService em       │
│  escopo DRIVE_FILE)│                   │  primeiro plano)        │
└────────────────────┘                   └─────────────────────────┘
```

## Componentes

### 1. App Android (`app/src/main/java/com/jonathas/musebridge/`)

Kotlin, `applicationId com.jonathas.musebridge`, minSdk 26, targetSdk 34
(`app/build.gradle.kts`). As peças, por responsabilidade:

- **`MainActivity.kt`** — a tela: cinco abas (Início, Chave, Arquivos,
  Drive, Ajuda), status da conexão lido de SharedPreferences
  `relay_state`, chave de pareamento oculta por padrão com olho/copiar,
  QR code do link de pareamento, validade da chave, revogação,
  permissões de arquivos, conexão com o Drive, início/parada da sessão
  de assistência e o ID de monitoramento. É ela que inicia o
  `RelayService` (`startForegroundService` no `onCreate`) e que faz o
  Reconectar (stop + start do serviço).
- **`RelayService.kt`** — o coração: serviço em primeiro plano
  (`foregroundServiceType=dataSync`, notificação persistente com ação
  "Desligar") que mantém a conexão com o relay viva em segundo plano
  (WakeLock parcial `MuseBridge:relay`), recebe comandos, executa um por
  vez numa fila única (`commandExecutor`, single-thread), responde pelo
  canal E2E, agenda reconnect com backoff, vigia a expiração da chave,
  mantém a fila de saída e publica o status honesto. Também é dono do
  WakeLock de tela da assistência e do reinício por alarme quando o app
  é arrastado dos Recentes (`onTaskRemoved` + `RestartReceiver.kt`,
  alarme de 1 s).
- **`RelayClient.kt`** — o transporte: WebSocket OkHttp somente `wss://`
  (recusa `ws://`), hello/ping/blob, detecção de socket half-open e
  aviso terminal único por cliente. Não conhece criptografia nem
  comandos: recebe e entrega blobs base64.
- **`RelayWatchdog.kt`** (`RelayWatchdogPolicy`) — política pura de
  detecção de half-open (ver máquinas de estado).
- **`CryptoChannel.kt`** — o canal E2E v2 do lado do celular (espelho de
  `muse_relay_e2e.py`). Uma instância por conexão: o `RelayService`
  cria uma nova a cada `connect()` e a descarta na desconexão.
- **`ConnectionState.kt`** (`BridgeConnectionState`) — política pura do
  status honesto.
- **`OutboundQueue.kt`** — política pura da fila de saída (mensagens do
  app para o Muse que não podem sair na hora).
- **`BridgeCommandExecutor.kt`** — os comandos de arquivo sobre a File
  API, com a trava de caminho (só dentro de `/storage/emulated/0`).
  `AnyDirectoryAccess.kt` lista diretórios quando o usuário liberou
  "acesso a todos os arquivos" (`MANAGE_EXTERNAL_STORAGE`).
- **`PairingStore.kt`** — o token de pareamento e sua validade, em
  `EncryptedSharedPreferences` (chave mestra AES256-GCM).
- **`WatchId.kt`** — o ID de monitoramento (UUID não secreto) da
  consulta de presença.
- **`DriveAccount.kt` / `DriveUpload.kt`** — login Google no app e
  upload resumível direto ao Drive.
- **Assistência remota:** `AssistSession.kt` (estado e autenticação da
  sessão), `AssistPolicy.kt` (limites e blocklists),
  `MuseAssistService.kt` (AccessibilityService que lê a tela e executa
  gestos), `AssistBridge.kt` (ponte em memória RelayService ↔ serviço
  de acessibilidade), `ScreenDump.kt` (dump de texto da janela ativa),
  `AssistBanner.kt` e `AssistTouchIndicator.kt` (banner PARAR e
  indicador de toque). O desenho de segurança completo está em
  `docs/REMOTE_ASSISTANCE_SECURITY.md`; aqui vai só o resumo.
- **Registros:** `ActivityLog.kt` (Histórico visível, 100 entradas,
  `ActivityLog:MAX`), `SessionAuditLog.kt` e `AssistAuditLog.kt`
  (auditoria append-only com hash encadeado SHA-256, 1000 entradas
  cada, sem botão de limpar).
- **`app/src/main/assets/muse_instructions.txt`** — instruções v7 que o
  app envia ao Muse a cada conclusão do canal, junto com o
  `device-info` (bateria, espaço livre/total, versão do app, watch_id).
- **Legado ainda presente no HEAD** (ver divergências): `BridgeService.kt`
  (esqueleto sem transporte, registrado no manifest mas nunca iniciado),
  `MuseBridgeProvider.kt` (ContentProvider exportado), `FileListing.kt`,
  `FolderGrantStore.kt` (pastas SAF, usadas só pela tela) e
  `BridgeCommand.kt` (tipos não usados pelo caminho do relay).

Permissões declaradas (`app/src/main/AndroidManifest.xml`): `INTERNET`,
`ACCESS_NETWORK_STATE`, `POST_NOTIFICATIONS`, `MANAGE_EXTERNAL_STORAGE`,
`READ_MEDIA_IMAGES/VIDEO/AUDIO`, `FOREGROUND_SERVICE`,
`FOREGROUND_SERVICE_DATA_SYNC`, `WAKE_LOCK` e
`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`. Não há permissão de contatos,
SMS, localização, câmera ou microfone. O serviço de acessibilidade só
existe se o usuário ativá-lo nas Configurações do Android
(`res/xml/assist_service_config.xml`: único evento
`typeWindowStateChanged`, `canRetrieveWindowContent` e
`canPerformGestures`).

### 2. Relay Cloudflare (`cloudflare-worker/`)

`cloudflare-worker/src/index.js` + `wrangler.toml` (Worker
`muse-bridge-relay`, binding Durable Object `RELAY_ROOM`, classe
`RelayRoom`, migração `new_sqlite_classes`). Um Durable Object por sala;
a sala é identificada pelo `device_id` da URL — que, no sistema real, é
o próprio token de pareamento (ver abaixo). O Worker:

- aceita no máximo **um** peer `muse` e um peer `phone` por sala;
- repassa blobs entre os dois sem ler o conteúdo (são envelopes E2E);
- responde `ping` com `pong` e mantém `lastSeen` por papel;
- avisa entrada/saída do Muse (`peer-online`/`peer-offline`);
- mantém o registro de presença do celular numa segunda instância do
  mesmo Durable Object (`watch:<watch_id>`), consultável sem token;
- sobrevive à hibernação do Durable Object restaurando o mapa de papéis
  dos attachments persistidos nos sockets.

Sem `device_id` e fora de `/presence/`, responde o texto
`muse-bridge-relay ok` (health check).

A pasta `server/` (relay Node/Fly/Render) é o relay alternativo antigo:
**nenhum cliente atual aponta para ele** — a URL do Worker está fixa no
app (`RelayService:connect`) e nos scripts (`muse_relay_e2e.py:RELAY_URL`).

### 3. Clientes Python (raiz do repo)

O lado Muse é um conjunto de scripts; o token vem do stdin e nunca é
gravado. Todos falam E2E v2 através da biblioteca comum:

- **`muse_relay_e2e.py`** — a biblioteca: `E2EChannel` (criptografia,
  espelho de `CryptoChannel.kt`) e `RelayConnection` (WebSocket, hello,
  handshake, heartbeat, detecção de morte, re-handshake bilateral).
  Erros tipados: `PeerOfflineError` e `RelayClosedError` (herda de
  `PeerOfflineError` e de `websocket.WebSocketException`).
- **`muse_relay_test.py`** — comando avulso (`list`/`search`/`move`/
  `count`/`exists` conforme argv).
- **`muse_relay_list_all.py`** — lista uma pasta inteira paginando de
  100 em 100.
- **`muse_relay_send.py`** — recebe um arquivo do celular (`send`),
  confirmando cada chunk com `ack`.
- **`muse_relay_upload.py`** — pede `upload_to_drive` de um arquivo.
- **`muse_relay_batch_upload.py`** — `upload_to_drive` em lote, com uma
  nova tentativa por arquivo, reconexão e relatório `UNKNOWN` quando o
  resultado se perde numa queda.
- **`muse_relay_organize.py`** — organiza uma pasta por categorias
  (`mkdir` + `move` em lote, retomável, ~0,6 s por comando para caber
  no rate limit do app).
- **`muse_relay_assist.py`** — cliente da assistência remota: espera o
  `assist-start` por até 120 s (`ASSIST_START_TIMEOUT_S`), assina cada
  comando com a chave da sessão e expõe `screen/tap/swipe/type/back/
  home/recents/open/end`.
- **`muse_relay_watch.py`** — uma consulta de presença por execução
  (sem token), comparando com o estado anterior salvo em arquivo e
  imprimindo `TRANSITION_ONLINE`/`ONLINE`/`TRANSITION_OFFLINE`/
  `OFFLINE`/`ERROR`. Quem o chama periodicamente é um cron fora do repo.
- **Testes sem celular:** `test_e2e_rehandshake.py`,
  `test_relay_heartbeat.py`, `test_outbound_queue.py` (espelhos das
  políticas puras + Worker falso local).

### 4. Google Drive

O usuário conecta a conta Google no próprio app ("Conectar ao Google
Drive"), com o escopo **`DRIVE_FILE`** apenas — o app só toca arquivos
que ele cria ou que o usuário abre com ele (`DriveAccount.kt`). No
comando `upload_to_drive`, o Muse indica o arquivo de origem e o
`drive_folder_id` de destino, e o app sobe o arquivo direto do celular
para o Drive (`DriveUpload.kt`: upload resumível via
`MediaHttpUploader`, `isDirectUploadEnabled=false`, chunk
`DEFAULT_CHUNK_SIZE` = 256 KB). O arquivo não passa pelo Muse nem pelo
relay; pelo relay vão só `upload-start`/`upload-progress` (a cada
múltiplo de 10%) e `upload-done` (com `drive_file_id`) ou
`upload-error`. Por padrão upload só no Wi-Fi: com dados móveis e sem a
liberação da aba Drive (`allow_mobile_uploads=false`), o app recusa com
`mobile_data_not_allowed` (`RelayService:isMobileDataUploadBlocked`).

## Pareamento e modelo de confiança

- O **token de pareamento** é gerado no celular: 32 bytes de
  `SecureRandom` (256 bits), base64url sem padding, guardado em
  `EncryptedSharedPreferences` (`PairingStore:token`). O usuário o
  entrega ao Muse uma vez (copiar/colar ou QR code do link
  `musebridge://pair?token=…`, `PairingMethods:pairingLink`).
- O token cumpre **três papéis, e só esses**:
  1. é o **nome da sala** no relay: os dois lados conectam em
     `wss://muse-bridge-relay.jonathas-js.workers.dev/?device_id=<token>`
     (`RelayService:connect`, `muse_relay_e2e.py:RELAY_URL`). Logo, o
     relay **vê** o token na URL;
  2. é a **raiz de autenticação**: dele deriva a `authKey` que assina a
     troca de chaves E2E e a chave da sessão de assistência;
  3. **nunca é chave de cifra** — qualquer coisa derivada só dele seria
     legível pelo relay, que o conhece. A cifra usa chaves efêmeras
     ECDH que o relay não consegue calcular.
- Quem tem o token entra na sala e completa o handshake; quem não tem,
  não. A sala aceita um Muse por vez (o segundo hello `muse` é
  recusado, salvo despejo por silêncio — ver máquinas de estado).
- **Revogação:** o botão "Revogar chave" (aba Chave, com confirmação) e
  o item do menu encerram a sessão de assistência, apagam token e
  validade (`PairingStore:revoke`) e reiniciam o serviço; a próxima
  leitura gera um token novo. O token antigo deixa de valer na hora: a
  sala muda de nome e o HMAC da troca de chaves não confere mais. A
  fila de saída guardada sob o token antigo é limpa com registro (só o
  hash SHA-256 do token é guardado para essa conferência,
  `RelayService:checkOutboundQueueToken`).
- **Validade opcional da chave:** sem expiração, 1 h, 6 h, 1 dia, 7 dias
  ou 30 dias (`MainActivity:expiryDurationsMs`). O countdown só começa
  na **primeira conexão do Muse** (`PairingStore:startCountdownIfNeeded`,
  chamado no `peer-online`). Expirada, o acesso é cortado mesmo com o
  app conectado: o `expiryChecker` do `RelayService` confere a cada
  60 s, encerra a assistência, limpa a fila, desconecta e mostra
  "Chave expirada"; o `connect()` e cada comando também conferem antes
  de agir. Para voltar, o usuário revoga e compartilha a chave nova.
- O **watch_id** (UUID aleatório, `WatchId.kt`) não é segredo e não dá
  acesso a nada: só identifica o aparelho na consulta de presença, que
  responde um booleano. Ele viaja no hello do celular e no
  `device-info`, e aparece na aba Início com botão de copiar.

## Protocolo de transporte (frames do relay)

Frames JSON de texto sobre o WebSocket. O Worker
(`cloudflare-worker/src/index.js:RelayRoom.webSocketMessage`) entende
exatamente estes tipos; qualquer outro fecha o socket com código 1008.

| Frame | Direção | Significado |
|---|---|---|
| `{"type":"hello","role":"phone","device_id":…,"watch_id":…}` | celular → Worker | Entra na sala como `phone`; registra presença. |
| `{"type":"hello","role":"muse","device_id":…}` | Muse → Worker | Entra na sala como `muse` (um por vez). |
| `{"type":"hello-ok"}` | Worker → quem deu hello | Hello aceito. |
| `{"type":"ping"}` / `{"type":"pong"}` | qualquer → Worker → o mesmo | Heartbeat de aplicação: renova `lastSeen` (e a presença, se for o celular) e prova que o caminho de volta está vivo. Não atravessa para o outro peer, não toca o E2E nem conta no rate limit. |
| `{"type":"blob","device_id":…,"data":"<base64>"}` | peer → Worker → outro peer | O envelope E2E (ou a troca de chaves em texto). O Worker repassa `device_id` e `data` sem interpretar; o roteamento é pelo papel do socket, não pelo campo `device_id` do frame. |
| `{"type":"peer-online"}` | Worker → celular | O Muse entrou na sala. Também vai para o celular que acabou de dar hello se o Muse já estava lá. |
| `{"type":"peer-offline"}` | Worker → celular / → remetente | O socket do Muse fechou; **ou** resposta a um `blob` cujo destinatário não está na sala (o blob é descartado, nada fica guardado no relay). |
| `{"type":"error","error":"muse already connected"}` | Worker → Muse | Segundo Muse recusado; em seguida o Worker fecha com 1008. |

Fechamentos 1008 do Worker: JSON inválido (`bad json`), hello com papel
inválido (`bad hello`), blob antes do hello (`no hello`), tipo
desconhecido (`unknown type`), segundo Muse (`muse already connected`)
e despejo do Muse silencioso (`stale muse evicted`).

Detalhes que importam:

- **Não há ack de blob.** `send()` aceito significa "entrou na fila do
  transporte", não "o outro lado recebeu" (`RelayClient:sendBlob`).
  Quem prova entrega de chunk de arquivo é o `ack` do comando `send`;
  quem prova que o caminho está vivo é o watchdog de `pong`.
- **O Worker não impõe limite de tamanho de frame nem rate limit.** Os
  limites de ~1 MiB são dos endpoints (ver E2E abaixo).
- O hello do celular é enviado assim que o socket abre; o app marca
  "socket conectado" nesse momento, **antes** do `hello-ok` voltar
  (`RelayClient:onOpen`). O cliente Python, ao contrário, espera o
  `hello-ok` antes de mandar a troca de chaves
  (`muse_relay_e2e.py:RelayConnection._wait_hello_ok`).
- Presença: `GET /presence/<watch_id>` → `{"online": true|false}`, sem
  autenticação (o watch_id é validado por
  `WATCH_ID_RE = /^[A-Za-z0-9-]{8,64}$/`; inválido → HTTP 400). A
  escrita interna (`POST /internal/presence`) só é alcançável de dentro
  do Worker, via stub do Durable Object — a rota pública nunca a expõe.

## Canal E2E v2 (criptografia de ponta a ponta)

Espelho exato nos dois lados: `CryptoChannel.kt` no app,
`E2EChannel` em `muse_relay_e2e.py`. Mudar um sem o outro quebra o
canal; não há fallback em claro — blob em texto que não seja troca de
chaves é recusado (flag day da Fase 0).

1. **Troca de chaves.** Cada lado gera um par EC **P-256 efêmero**
   (`secp256r1`) por conexão e manda, num blob em texto JSON:
   `{"v":2,"type":"key-exchange","role":"phone"|"muse","pub":<base64url
   da chave pública X.509>,"hmac":<base64url>}`, onde
   `hmac = HMAC-SHA256(authKey, pub)` e
   `authKey = SHA-256("muse-bridge-auth-v1" ‖ token)`
   (`CryptoChannel:authKey`). Quem não tem o token não injeta chave: o
   HMAC é conferido em tempo constante antes de qualquer derivação.
2. **Chaves da sessão.** ECDH sobre as chaves efêmeras produz o segredo
   compartilhado; dele:
   `encKey = SHA-256("muse-bridge-enc-v1" ‖ segredo)` e
   `macKey = SHA-256("muse-bridge-mac-v1" ‖ segredo)`. Chaves efêmeras
   por conexão dão forward secrecy entre conexões. Nada de chave é
   persistido em disco.
3. **Envelope.** Cada mensagem (comando ou resposta, JSON interno) viaja
   como `nonce (12 bytes aleatórios) ‖ AES-256-GCM(encKey, nonce, outer,
   aad="muse-bridge-e2e-v1")`, onde o `outer` é o JSON
   `{"v":2,"seq":N,"hmac":"…","msg":"<JSON interno>"}` e
   `hmac = HMAC-SHA256(macKey, seq_be8 ‖ msg)`. A tag GCM autentica o
   texto cifrado; o HMAC autentica o peer por mensagem.
4. **Anti-replay.** Cada direção tem contador monotônico próprio
   começando em 1; `seq <= último visto` é rejeitado. O HMAC é
   verificado **antes** do seq, para um seq forjado não travar o
   contador. Buracos de seq são aceitos (não se exige contiguidade).
   Os contadores zeram a cada (re-)handshake, porque as chaves são
   novas.
5. **Limite de blob.** 1 MiB decodificado
   (`CryptoChannel:MAX_BLOB_BYTES = 1_048_576`;
   `muse_relay_e2e.py:MAX_BLOB_BYTES`). Na prática: o cliente Python
   recusa enviar envelope acima disso e ignora blob recebido acima
   disso; o app ignora blob cuja base64 passe de 1.400.000 caracteres
   (`RelayService:onRelayBlob`, audit `blob_oversize`). É esse limite
   que dimensiona os chunks do `send` e a entrada máxima da fila de
   saída.

### Re-handshake bilateral

Se um lado reconecta com par de chaves novo enquanto o outro mantém o
socket (ex.: o celular reinicia o serviço, o Muse continua na sala), a
troca de chaves precisa completar **dos dois lados** de novo:

- O celular manda sua troca de chaves ao ver `peer-online` e, se o
  canal não completar, **reenvia a cada 5 s, até 3 reenvios**
  (`RelayService:KEY_EXCHANGE_RETRY_MS = 5_000`,
  `KEY_EXCHANGE_MAX_RETRIES = 3`); esgotado o retry, o status mostra
  "canal seguro não respondeu. Toque em Reconectar." em vez de fingir
  conexão.
- O celular aceita uma nova troca de chaves mesmo com o canal já
  pronto (`RelayService:onRelayBlob`, audit `e2e_rehandshake`): deriva
  as chaves novas e zera os contadores.
- O cliente Python, ao receber uma troca de chaves no meio da espera
  (`recv_obj`), completa o lado dele **e reenvia a própria** — sem esse
  reenvio o celular ficava com o canal caído para sempre (foi o
  assist-start perdido de 2026-12-09).
- Ao completar (primeira vez ou re-handshake), o celular primeiro
  descarrega a fila de saída e depois reenvia `muse-instructions` +
  `device-info` (e o `assist-start`, se houver sessão ativa).

## Máquinas de estado

### Socket do celular e watchdog half-open

Estados do transporte no app: sem socket → conectando → socket aberto
(hello enviado) → morto/desconectado → reconnect agendado. O defeito
clássico é o socket **half-open**: a rede cai sem FIN/RST (modo avião,
troca de rede, NAT expirado), o OkHttp nunca chama
`onFailure`/`onClosed` e o app se julga conectado para sempre.

A defesa (`RelayWatchdog.kt:RelayWatchdogPolicy` + `RelayClient.kt`):

- O app manda `{"type":"ping"}` a cada **25 s**
  (`PING_INTERVAL_MS = 25_000`); o Worker responde `pong`.
- **Todo** frame de entrada (pong, blob, peer-online/offline, hello-ok,
  até frame malformado/binário) conta como prova de vida.
- Silêncio de entrada **≥ 75 s** (3 ciclos, `INBOUND_TIMEOUT_MS =
  75_000`) declara a conexão morta: cancela o timer, aborta o socket
  com `cancel()` e avisa o `RelayService` **uma única vez** por cliente
  (guarda `AtomicBoolean` + lock; watchdog, `onFailure` e `onClosed`
  disputam o mesmo aviso).
- Se o próprio tick do watchdog atrasou **> 50 s** (2 intervalos,
  `TICK_SUSPENSION_GAP_MS`), conclui-se que o processo estava suspenso
  (Doze/HyperOS): a linha de base do silêncio é resetada e um ping sai
  na hora, em vez de declarar morto sem evidência.
- `send()` retornando `false` (hello, ping ou blob) também declara
  morte na hora — socket fechando ou fila do OkHttp cheia.
- `disconnect()` intencional (Desligar, expiração, troca de cliente)
  nunca emite aviso terminal: quem fecha limpa o próprio estado, para
  não agendar reconnect indesejado.
- Callbacks de um cliente antigo são ignorados por guarda de identidade
  (`relayClient !== clientRef` em `RelayService:connect`): um socket de
  época anterior não derruba a conexão nova.
- **Reconnect:** backoff linear `min(30 s, 5 s × tentativa)`
  (`RelayService:scheduleReconnect`), tentativa zerada quando o socket
  abre. `connect()` é idempotente com conexão viva — seguro porque o
  watchdog derruba o estado quando a conexão morre em silêncio.

O cliente Python tem a política espelhada (`muse_relay_e2e.py`):
heartbeat `ping` a cada **25 s** (`PING_INTERVAL_S`) após o `hello-ok`,
silêncio de entrada **> 75 s** (`INBOUND_TIMEOUT_S`) detectado enquanto
alguém espera em `recv_obj()`/`connect()` vira `RelayClosedError`, assim
como socket fechado/despejado (com código/razão), frame `error` do
Worker e falha de envio. A janela legada de espera do `recv_obj` é o
timeout do `connect()` (30 s por padrão): pongs não a estendem, para o
deadline de quem chama ser reavaliado em vez de a espera bloquear para
sempre.

### Sala e presença no Worker

Por sala, o Worker guarda `role → socket` e `role → lastSeen`
(`cloudflare-worker/src/index.js:RelayRoom`):

- **Um Muse por vez.** Segundo hello `muse` com o primeiro vivo é
  recusado (`error` + fechamento 1008), para não sequestrar as
  respostas. Exceção: se o socket Muse está silencioso há mais de
  **60 s** (`STALE_MUSE_MS = 60_000`), ele é considerado morto
  (half-open cujo fechamento nunca chegou), despejado com 1008
  `stale muse evicted` e o novo hello é aceito. Como um Muse vivo pinga
  a cada 25 s, ele nunca fica silencioso perto disso. O despejo só é
  avaliado quando um novo hello `muse` chega — não há varredura
  periódica.
- **Celular:** um novo hello `phone` simplesmente ocupa o papel
  (sobrescreve o socket anterior no mapa, sem fechá-lo explicitamente
  e sem regra de stale).
- **Presença:** o registro `watch:<watch_id>` guarda
  `{online, updated_at}`. Hello e ping do celular renovam
  (`online=true`); o fechamento limpo do socket marca `online=false`
  na hora. Na leitura, o registro só conta como online se tiver menos
  de **120 s** (`PRESENCE_MAX_AGE_MS = 120_000`) — celular que morreu
  sem fechar some da presença sozinho em até 2 min. A escrita de
  presença é fire-and-forget: falhar nela nunca quebra o relay.
- **Saída do celular não gera `peer-offline` imediato para o Muse**
  (só a saída do Muse avisa o celular). O Muse descobre que o celular
  saiu ao mandar um blob e receber `peer-offline` de volta, ou pelo
  silêncio. Ver divergências.

### Canal E2E

Estados: sem canal (nenhuma troca completa) → troca enviada aguardando
resposta → pronto (`CryptoChannel:ready`). Um novo `connect()` do app
cria um `CryptoChannel` novo (par efêmero novo, `ready=false`); um
re-handshake sobre o mesmo socket mantém o par do celular e troca as
chaves derivadas. Enquanto o canal não está pronto, nenhuma mensagem
cifrada sai: o que pode esperar vai para a fila de saída; o resto falha
com registro (nunca em silêncio).

### Status honesto (o que a tela mostra)

O status é derivado de três fatos — socket com o servidor aberto, Muse
presente na sala, canal E2E pronto — por uma política pura
(`ConnectionState.kt:BridgeConnectionState.derive`), nesta ordem:

| Socket | Muse na sala | Canal pronto | Estado | Rótulo |
|---|---|---|---|---|
| não | — | — | `DISCONNECTED` (`disconnected`) | "Desconectado do Muse" |
| sim | não | — | `WAITING_PEER` (`waiting`) | "Aguardando o Muse..." |
| sim | sim | não | `CHANNEL_PENDING` (`channel_pending`) | "Preparando canal seguro..." |
| sim | sim | sim | `READY` (`connected`) | "Conectado ao Muse" |

"Conectado ao Muse" só aparece no último estado. O detalhe acrescenta
"• N mensagem(ns) aguardando envio" quando a fila de saída não está
vazia (`detailWithQueue`). Fora da tabela há o estado transitório
`connecting` ("Conectando ao Muse..."), escrito direto pelo
`connect()` porque "tentando" é fato do momento, não derivável dos três
booleanos. Avisos transitórios (upload concluído, erro de comando)
mudam só o detalhe, nunca a chave do estado
(`RelayService:setTransientDetail`). O estado é publicado em
SharedPreferences `relay_state` (`status`, `detail`, `updated_at`,
`working`, progresso) e na notificação persistente; a `MainActivity`
lê e desenha.

### Fila de saída (app → Muse)

Mensagem que não pode sair na hora (canal caído, socket morto, Muse
fora da sala) não some: conforme o tipo, ela espera na fila
(`OutboundQueue.kt`) em **texto puro, só em memória**, e é cifrada na
descarga com as chaves e o `seq` da época em que finalmente sai —
cifrar na entrada quebraria no re-handshake. Classificação por `cmd`
(`OutboundQueue:classify`):

| Tipo | Cmds | Comportamento |
|---|---|---|
| `QUEUE` | resultados de comando, `upload-start/done/error`, `send-start/done/error`, `assist-ended`, respostas `assist_*`, `rate_limited`, e qualquer cmd desconhecido | Espera na fila até o TTL. |
| `SUPERSEDE` | `upload-progress` | Só o progresso mais novo de cada arquivo vale; o novo substitui o anterior de mesma chave (`cmd+name`). |
| `REGENERABLE` | `muse-instructions`, `device-info` | Nunca enfileira: é gerado de novo a cada conclusão do canal. Falha com registro. |
| `DEFERRED_RESEND` | `assist-start` | Nunca enfileira: é reenviado na conclusão do canal se a sessão estiver ativa. |
| `NEVER_QUEUE` | `send-chunk` | Nunca enfileira (fluxo com ack e janela); se o chunk não sai, a transferência aborta e um `send-error` `channel_lost` enfileira no lugar. |

Limites e tempos (`OutboundQueue` companion):

- **TTL 120 s** para fatos comuns (`TTL_QUEUE_MS`); **30 s** para
  respostas `assist_*` (dump de tela velho é pior que nenhum) e para
  `upload-progress` (`TTL_SHORT_MS`). `assist-ended` é fato comum:
  120 s. Vencimento é inclusivo (idade ≥ TTL).
- No máximo **64 entradas** (`MAX_ENTRIES`) e **2 MiB** de texto puro
  (`MAX_BYTES`); entrada única acima de **700.000 bytes**
  (`MAX_ENTRY_BYTES`) é rejeitada — acima disso o frame final
  (envelope escapado + cifra + base64 4/3) passaria do limite de
  ~1 MiB e sumiria no caminho. Fila cheia **rejeita a nova com
  registro**; nunca expulsa a antiga em silêncio.
- A fila é **estática** no `RelayService`: atravessa queda de socket,
  reconnect e o Reconectar manual (stop+start do serviço). Ela é
  limpa **com registro** quando o Muse sai da sala (`peer-offline`),
  quando a chave expira, na revogação (hash do token muda) e no
  Desligar. Morte do processo perde a fila — persistir texto puro em
  disco foi rejeitado de propósito.
- A descarga (`RelayService:tryFlushOutbound`) só acontece com socket
  aberto, Muse na sala e canal pronto; é exatamente-uma-vez **na
  descarga local** (guarda única por CAS + reverificação ao liberar;
  falha no meio devolve a entrada à cabeça, preservando a ordem).
  Como não há ack de blob, isso não é garantia de entrega fim-a-fim:
  um blob aceito pela fila do OkHttp num socket que morre em seguida
  pode se perder. Uma varredura a cada **15 s**
  (`RelayService:OUTBOUND_SWEEP_MS`) expira vencidas com registro e
  tenta descarregar de novo enquanto a fila não esvazia.

### Sessão de assistência remota (resumo)

Detalhes e ameaças em `docs/REMOTE_ASSISTANCE_SECURITY.md`. O estado
(`AssistSession.kt` + `AssistPolicy.kt`):

- **Só começa com toque físico no celular** (aba Ajuda, com objetivo
  escrito). Nenhum comando remoto inicia sessão. Pré-condições:
  nenhuma sessão ativa, objetivo não vazio, rede
  permitida (mesma regra dos uploads: Wi-Fi por padrão), chave não
  expirada e serviço de acessibilidade ativo.
- **Limites:** duração máxima **15 min** (`SESSION_MAX_MS`), idle de
  **3 min** sem comando validado (`IDLE_TIMEOUT_MS`), **sem cooldown**
  entre sessões (zerado em 2026-12-22 a pedido do Jonathas: encerrou,
  pode iniciar outra na hora), no máximo
  **150 ações** (`MAX_ACTIONS_PER_SESSION`) e **1 ação a cada 2 s**
  (`MIN_ACTION_INTERVAL_MS`). Dump de tela: só texto da janela ativa,
  no máximo **200 nós** e **8 KiB** (`MAX_DUMP_NODES`,
  `MAX_DUMP_BYTES`), texto truncado em 100 caracteres, nós de senha
  sem texto e códigos de 6 dígitos redigidos.
- **Autenticação por comando:** `session_id` de 128 bits aleatórios em
  hex; `session_key = HMAC-SHA256(authKey(token), "assist-session-v1" ‖
  session_id)` derivada localmente dos dois lados (nunca viaja). Cada
  comando carrega `session_id`, `seq` monotônico e
  `hmac = HMAC-SHA256(session_key, seq_be8 ‖ JSON canônico sem o
  hmac)`. Validação nesta ordem: sessão ativa e não expirada/idle,
  `session_id` igual, HMAC (antes do seq), seq maior que o último,
  rate limit e teto de ações (`AssistSession:validate`). A chave da
  sessão só vive em memória e é zerada no fim.
- **Blocklists duras** (`AssistPolicy.kt`): sem allowlist de apps, mas
  banco/pagamento, gerenciadores de senha/autenticadores, instaladores
  e diálogos de permissão do sistema nunca são tocados; telas de
  Configurações sensíveis (segurança, acessibilidade, fontes
  desconhecidas etc.) nunca são abertas; nós de confirmação financeira
  não são tocados; nunca `ACTION_PASTE` nem leitura de clipboard. O
  usuário toca ele mesmo nos diálogos de permissão.
- **Visibilidade:** banner "Muse controlando a tela" com PARAR,
  notificação persistente com PARAR, indicador de círculo com ponto
  **400 ms antes** de cada toque (some ~300 ms depois,
  `MuseAssistService:INDICATOR_LEAD_MS/INDICATOR_TRAIL_MS`) e tela
  mantida acesa por WakeLock durante a sessão (timeout de segurança de
  16 min). O botão físico de desligar a tela continua encerrando a
  sessão.
- **Fim:** expiração, idle, PARAR (banner/notificação/app), tela
  apagada/bloqueada, serviço de acessibilidade desativado, chave
  expirada, revogação, Desligar, ou `assist_end` do Muse. O app avisa
  `assist-start`/`assist-ended` pelo canal; cada ação/recusa vai para o
  `AssistAuditLog`.

## Comandos

Comandos chegam como JSON interno do envelope E2E, um por vez, na fila
única do `RelayService`. **Rate limit: no máximo 20 comandos a cada
10 s** (janela deslizante, `RelayService:rateLimited`); acima disso a
resposta é `{"cmd":<ação>,"error":"rate_limited"}` com registro em
auditoria. Os `ack` de chunk não contam (são tratados antes, na thread
do OkHttp). Comandos `assist_*` contam no rate limit geral e ainda têm
o limite próprio da sessão.

### Arquivos

Todos os caminhos são resolvidos na forma canônica e precisam ficar
dentro de `/storage/emulated/0` (`BridgeCommandExecutor:ALLOWED_ROOT`,
`safeFile`/`safeTarget`): fora disso — sistema, dados privados de
outros apps, `..` escapando da raiz — é recusado. Escrita nunca mira a
raiz em si e nunca sobrescreve destino existente. Na prática o acesso
depende da permissão de "todos os arquivos" liberada pelo usuário no
Android; as pastas SAF da aba Arquivos **não** são consultadas pelo
caminho do relay (ver divergências).

| Comando | Parâmetros | Resposta / efeito |
|---|---|---|
| `count` | `path` | `count` = itens (arquivos + pastas, sem recursão) da pasta; 0 se não for pasta ou caminho recusado. Sem teto de 100. |
| `list` | `path`, `offset` (padrão 0) | Página de **100** itens em ordem de nome (`name`, `isFolder`, `size`), mais `count` total e `offset`. Para ler a pasta inteira, paginar com offset 100, 200, … |
| `search` | `path`, `query` | Itens da pasta (sem recursão) cujo nome contém a query, sem diferenciar caixa; devolve até 100, com `count` = total de matches. |
| `exists` | `path` | `exists` booleano. |
| `send` | `path` | Envia o arquivo ao Muse em chunks de **320 KiB** (`RelayService:sendFile`), janela de **5** em voo, cada chunk confirmado por `{"cmd":"ack","index":N}` do Muse; chunk sem ack é reenviado (espera de 2 s por rodada). Sequência: `send-start` (name/size/chunks), `send-chunk` (index/data base64), `send-done` ou `send-error`. Para arquivos pequenos; o app carrega todos os chunks em memória antes de enviar. |
| `upload_to_drive` | `path`, `drive_folder_id` | O celular sobe o arquivo direto ao Drive (ver componente Drive). Sequência: `upload-start`, `upload-progress`, `upload-done`/`upload-error`. |
| `mkdir` | `path` | Cria a pasta e os pais; idempotente se já for pasta. |
| `move` | `src`, `dest` | Move/renomeia arquivo ou pasta via `renameTo`; nunca sobrescreve, nunca move pasta para dentro dela mesma, destino pai precisa existir. |
| `delete` | `path` | Apaga arquivo ou pasta **vazia**; pasta não vazia e a raiz são sempre recusadas. |
| desconhecido | — | `{"error":"unknown cmd: …"}`. |

**O que não existe:** nenhum comando cria ou edita **conteúdo** de
arquivo — não há escrever/append/upload para o celular, nem ler arquivo
como texto. As únicas escritas no armazenamento são de metadados:
`mkdir`, `move` e `delete` (vazio). A única forma de o Muse "escrever"
algo no aparelho é digitar num campo dentro de uma sessão de
assistência (`assist_type`, texto até 500 caracteres).

### Assistência (`assist_*`)

Validados pela sessão (acima) e executados no `MuseAssistService` via
`AssistBridge`, com timeout de **8 s** para `assist_tap`/`assist_swipe`/
`assist_type` e **5 s** para os demais (`RelayService:handleAssistCommand`).
A resposta traz o resultado mais um dump compacto novo da tela (exceto
`assist_screen`, que já é o dump, e `assist_end`, cuja resposta é o
`assist-ended` do listener).

| Comando | Efeito |
|---|---|
| `assist_screen` | Dump de texto da janela ativa (nós visíveis com id, pacote/activity). |
| `assist_tap` | Toque por `node_id` (com `long` opcional) ou por coordenadas `x,y`, com indicador antes. |
| `assist_swipe` | Gesto de arrastar `x1,y1 → x2,y2` (`duration_ms` opcional, padrão 300). |
| `assist_type` | Digita texto num nó (máx. 500 caracteres; nunca em campo de senha). |
| `assist_scroll` | Rola um nó rolável. Existe no app; o cliente Python atual não o expõe na CLI. |
| `assist_back` / `assist_home` / `assist_recents` | Ações globais do Android. |
| `assist_open` | Abre um `package` ou uma tela de Configurações `settings_action` permitida. |
| `assist_end` | Encerra a sessão (resposta: `assist-ended`). |
| outro `assist_*` | `unknown_action` do serviço, depois de passar pela validação da sessão. |

### Mensagens espontâneas do app

Além das respostas: `muse-instructions` (v7) e `device-info` a cada
conclusão do canal; `assist-start`/`assist-ended` nas transições da
sessão; `upload-start/progress/done/error` e
`send-start/chunk/done/error` durante transferências.

## Fluxos principais

### Conexão e handshake

1. A `MainActivity` (ou o alarme de reinício) inicia o `RelayService`,
   que adquire o WakeLock parcial, sobe a notificação persistente e
   chama `connect()` (idempotente se já houver conexão viva).
2. O app abre o WebSocket `wss://…/?device_id=<token>` e manda o hello
   `phone` com o `watch_id`. O Worker registra o papel, responde
   `hello-ok`, marca presença online e, se o Muse já estiver na sala,
   manda `peer-online` ao celular.
3. O Muse (script Python) conecta na mesma sala, manda hello `muse`,
   espera o `hello-ok`, liga o heartbeat de 25 s e envia sua troca de
   chaves. O Worker avisa o celular com `peer-online`.
4. Ao ver `peer-online`, o celular inicia o countdown da validade da
   chave (se houver), envia a própria troca de chaves e arma o retry
   de 5 s × 3. Cada lado verifica o HMAC da chave pública do outro,
   deriva as chaves da sessão e zera os contadores.
5. Com o canal pronto, o celular descarrega a fila de saída (se houver)
   e envia `muse-instructions` + `device-info`. O status vira
   "Conectado ao Muse" — e só então.
6. Em regime: ping/pong de 25 s dos dois lados mantém `lastSeen` e
   presença frescos e alimenta os watchdogs de 75 s. Queda de socket →
   status honesto cai, fila segura o que pode esperar, reconnect com
   backoff 5–30 s, novo handshake (com re-handshake bilateral se só um
   lado trocou de par de chaves).

### Comando de arquivo

1. O Muse cifra `{"cmd":"list","path":…}` no envelope E2E e manda o
   blob; o Worker repassa ao celular.
2. O app confere o tamanho, decifra (GCM + HMAC + anti-replay), trata
   `ack` na hora se for ack, e enfileira o comando na fila única.
3. Na execução: chave expirada corta tudo; rate limit de 20/10 s;
   caminho validado contra a raiz permitida; `BridgeCommandExecutor`
   executa; o resultado volta cifrado pelo mesmo caminho — ou espera
   na fila de saída se o canal caiu no meio.
4. O Histórico registra o comando recebido (rótulo + caminho) e a
   auditoria registra recusas e eventos de segurança, nunca conteúdo.

### Upload ao Drive

1. O Muse manda `upload_to_drive` com `path` e `drive_folder_id`.
2. O app valida o caminho, a regra de rede (Wi-Fi por padrão) e a conta
   Drive conectada; qualquer recusa volta como `upload-error` com o
   motivo (`path_not_allowed`, `mobile_data_not_allowed`,
   `drive_not_connected`, `not a file`).
3. `upload-start` avisa o Muse; o `DriveUpload` sobe o arquivo direto
   do celular ao Drive, resumível em chunks de 256 KB, com
   `upload-progress` a cada múltiplo de 10% e progresso na tela.
4. `upload-done` (com `drive_file_id`) ou `upload-error` fecha o fluxo;
   o celular mostra notificação e celebração. Verificar nome e tamanho
   no Drive depois do `upload-done` é responsabilidade do Muse.

### Assistência remota

1. O usuário declara o objetivo no chat, abre a aba Ajuda, escreve o
   objetivo e toca "Iniciar ajuda do Muse" — só esse toque físico
   inicia a sessão.
2. O app valida as pré-condições, gera `session_id`/chave da sessão,
   mostra banner + notificação com PARAR, segura a tela acesa e avisa
   o Muse com `assist-start` (reenviado na conclusão do canal, se o
   canal ainda não estava pronto; o cliente Python espera até 120 s).
3. O Muse deriva a mesma chave da sessão, assina cada comando
   (`session_id` + `seq` + HMAC) e age um comando por vez, recebendo um
   dump novo após cada ação. Antes de cada toque, o indicador aparece
   no ponto exato.
4. A sessão termina por expiração (15 min), idle (3 min), PARAR, tela
   apagada, revogação/expiração da chave, `assist_end`, devolutiva
   terminal ou guia concluído e confirmado pelo usuário
   (`guide_completed`, automático desde 2026-12-22); o app avisa
   `assist-ended`, remove banner/indicador, zera a chave da sessão e
   libera nova sessão na hora (sem cooldown). Resumo em
   `docs/REMOTE_ASSISTANCE_SECURITY.md`.

## Números do sistema (e suas fontes)

| Número | Valor | Fonte |
|---|---|---|
| Token de pareamento | 32 bytes (256 bits), base64url | `PairingStore:token` |
| Validades da chave | 0, 1 h, 6 h, 1 dia, 7 dias, 30 dias | `MainActivity:expiryDurationsMs` |
| Conferência de expiração | a cada 60 s | `RelayService:expiryChecker` |
| Ping de aplicação (app e Python) | 25 s | `RelayWatchdogPolicy:PING_INTERVAL_MS`; `muse_relay_e2e.py:PING_INTERVAL_S` |
| Silêncio de entrada = morte (app e Python) | 75 s | `RelayWatchdogPolicy:INBOUND_TIMEOUT_MS`; `muse_relay_e2e.py:INBOUND_TIMEOUT_S` |
| Tick suspenso (Doze) | atraso > 50 s reseta a base | `RelayWatchdogPolicy:TICK_SUSPENSION_GAP_MS` |
| Stale do socket Muse no Worker | > 60 s de silêncio, despejo no próximo hello | `cloudflare-worker/src/index.js:STALE_MUSE_MS` |
| Presença online | registro com < 120 s | `cloudflare-worker/src/index.js:PRESENCE_MAX_AGE_MS` |
| Backoff de reconnect do app | `min(30 s, 5 s × tentativa)` | `RelayService:scheduleReconnect` |
| Retry da troca de chaves | reenvio a cada 5 s, até 3 | `RelayService:KEY_EXCHANGE_RETRY_MS/KEY_EXCHANGE_MAX_RETRIES` |
| Handshake do cliente Python | timeout total 30 s (padrão) | `muse_relay_e2e.py:RelayConnection.connect` |
| Espera pelo `assist-start` | até 120 s | `muse_relay_assist.py:ASSIST_START_TIMEOUT_S` |
| Blob E2E máximo | 1 MiB decodificado | `CryptoChannel:MAX_BLOB_BYTES`; `muse_relay_e2e.py:MAX_BLOB_BYTES` |
| Blob recusado no app | base64 > 1.400.000 caracteres | `RelayService:onRelayBlob` |
| Rate limit de comandos | 20 a cada 10 s | `RelayService:rateLimited` |
| Página de `list` / teto de `search` | 100 itens | `RelayService:handleCommand` |
| Chunk do `send` / janela / espera de ack | 320 KiB / 5 / 2 s por rodada | `RelayService:sendFile` |
| Chunk do upload ao Drive | 256 KB, resumível | `DriveUpload:doUpload` |
| Progresso de upload ao Muse | a cada múltiplo de 10% | `RelayService:uploadToDrive` |
| Fila de saída: TTL comum / curto | 120 s / 30 s | `OutboundQueue:TTL_QUEUE_MS/TTL_SHORT_MS` |
| Fila de saída: limites | 64 entradas, 2 MiB, entrada ≤ 700.000 bytes | `OutboundQueue:MAX_ENTRIES/MAX_BYTES/MAX_ENTRY_BYTES` |
| Varredura da fila | a cada 15 s enquanto não vazia | `RelayService:OUTBOUND_SWEEP_MS` |
| Sessão de assistência | 15 min, idle 3 min, sem cooldown, 150 ações, 1 ação/2 s | `AssistPolicy:SESSION_MAX_MS/IDLE_TIMEOUT_MS/COOLDOWN_BETWEEN_SESSIONS_MS/MAX_ACTIONS_PER_SESSION/MIN_ACTION_INTERVAL_MS` |
| Dump de tela | ≤ 200 nós, ≤ 8 KiB, texto ≤ 100 caracteres | `AssistPolicy:MAX_DUMP_NODES/MAX_DUMP_BYTES`; `ScreenDump:MAX_TEXT_LEN` |
| Texto do `assist_type` | ≤ 500 caracteres | `RelayService:handleAssistCommand` |
| Timeout de ação de assistência | 8 s (tap/swipe/type), 5 s (demais) | `RelayService:handleAssistCommand` |
| Indicador de toque | 400 ms antes, some ~300 ms depois | `MuseAssistService:INDICATOR_LEAD_MS/INDICATOR_TRAIL_MS` |
| Histórico / auditorias | 100 / 1000 / 1000 entradas | `ActivityLog:MAX`; `SessionAuditLog:MAX`; `AssistAuditLog:MAX` |
| Instruções ao Muse | v7, a cada conclusão do canal | `RelayService:sendMuseInstructions`; `assets/muse_instructions.txt` |

## Versionamento e rastreabilidade

- **versionCode = número da run do GitHub Actions**
  (`GITHUB_RUN_NUMBER`) e **versionName = `0.1.<run>`**
  (`app/build.gradle.kts`). Build local sem CI usa `1` / `0.1.0-dev` e
  nunca deve ser entregue como release.
- O workflow (`.github/workflows/build-apk.yml`) roda em push para
  `main` ou manualmente: JDK 17, Gradle 8.7, `assembleRelease`, e
  registra no resumo da run o número da build, versionCode/versionName,
  commit, **SHA-256 e tamanho do APK** (passo "Record build
  traceability"). O artefato é publicado como `app-release.apk` sob o
  nome "Muse Bridge"; a entrega ao usuário renomeia para
  **`Muse Bridge.apk`** (regra de entrega, não imposta pelo workflow).
- **Assinatura estável:** o keystore release (PKCS12) vive em segredos
  do GitHub (`KEYSTORE_BASE64` e senhas/alias) e é decodificado na CI,
  então toda build tem a mesma assinatura e instala por cima da
  anterior. Sem os segredos (build local), o Gradle cai para o keystore
  de debug — outro motivo para build local nunca ser entregue.
- A versão instalada é visível no app ("Sobre o app") e viaja no
  `device-info` (`app_version`, `app_version_code`), para identificar a
  build no celular sem adivinhar pelo comportamento. O
  `CHANGELOG.md` registra cada entrega com causa raiz e prova.

## Onde cada verdade mora

| Responsabilidade | Fonte da verdade |
|---|---|
| Token, validade, revogação | `PairingStore.kt` (+ UI em `MainActivity.kt`) |
| Sala, papéis, stale, presença | `cloudflare-worker/src/index.js` (`RelayRoom`, `STALE_MUSE_MS`, `PRESENCE_MAX_AGE_MS`) |
| Transporte do celular (socket, ping, half-open) | `RelayClient.kt` + `RelayWatchdog.kt` |
| Transporte do Muse (heartbeat, morte rápida) | `muse_relay_e2e.py:RelayConnection` |
| Criptografia E2E v2 | `CryptoChannel.kt` ≡ `muse_relay_e2e.py:E2EChannel` |
| Estado visível da conexão | `ConnectionState.kt:BridgeConnectionState.derive` (fatos medidos pelo `RelayService`) |
| O que espera para sair e por quanto tempo | `OutboundQueue.kt` (política) + `RelayService:sendBlobJson/tryFlushOutbound` (execução) |
| Comandos aceitos, rate limit, respostas | `RelayService:handleCommand` |
| O que cada comando de arquivo faz | `BridgeCommandExecutor.kt` |
| Envio de arquivo ao Muse (chunks/ack) | `RelayService:sendFile` + `muse_relay_send.py` |
| Upload direto ao Drive | `RelayService:uploadToDrive` + `DriveUpload.kt` + `DriveAccount.kt` |
| Sessão de assistência (limites, autenticação) | `AssistSession.kt` + `AssistPolicy.kt` |
| Ações na tela e dump | `MuseAssistService.kt` + `ScreenDump.kt` (ponte: `AssistBridge.kt`) |
| Instruções que o Muse recebe ao conectar | `app/src/main/assets/muse_instructions.txt` (v7) |
| Presença sem token (watcher) | `WatchId.kt` + Worker `/presence/` + `muse_relay_watch.py` |
| Histórico e auditoria | `ActivityLog.kt`, `SessionAuditLog.kt`, `AssistAuditLog.kt` |
| Versão, assinatura, SHA-256 da build | `app/build.gradle.kts` + `.github/workflows/build-apk.yml` |
| Segurança da assistência (ameaças/decisões) | `docs/REMOTE_ASSISTANCE_SECURITY.md` |

## Divergências e lacunas conhecidas no HEAD

Registradas a partir da leitura do código de `3085813`. Não são
corrigidas por este documento; são a lista honesta do que o sistema
**é**, onde difere do que se acreditava ou do que comentários antigos
afirmam.

1. **`MuseBridgeProvider` era exportado e não pedia token —
   CORRIGIDO em 2026-12-12.** O manifest o declarava
   `android:exported="true"` e `query`/`openFile` executavam
   `count`/`exists`/`list`/leitura de arquivo sem conferir pareamento
   — qualquer app no aparelho podia chamá-lo, limitado só pela trava de
   caminho e pelas permissões do próprio Bridge. O comentário da classe
   ("Muse, pelo app pareado no mesmo celular") não correspondia a
   nenhuma verificação no código. Achado F-01 da revisão de segurança
   (`docs/SEGURANCA_CANAL_ARQUIVOS.md`); correção: provider removido
   por inteiro (classe + manifest), regressão
   `test_security_provider.py`. O restante deste documento descreve o
   HEAD revisado (`3085813`), onde ele ainda existia.
2. **Pastas SAF não restringem os comandos do relay.** `FolderGrantStore`
   e `FileListing` só alimentam a aba Arquivos. Um comando via relay é
   autorizado pela posse do token + caminho dentro de
   `/storage/emulated/0`; com "acesso a todos os arquivos" liberado,
   isso é o armazenamento compartilhado inteiro, não só as pastas
   escolhidas. Sem a permissão, a File API simplesmente falha.
3. **`BridgeService` é esqueleto morto.** Está no manifest, mas nada o
   inicia e ele não tem transporte (só `isPaired`/`grantedFolders`).
   `BridgeCommand.kt`, `PairingMethods:shortCode` e
   `PairingMethods:newToken` também não têm chamador; só
   `pairingLink()` é usado (QR code). Comentários de cabeçalho de
   `BridgeCommandExecutor.kt` ("em vez de enviar ao Drive"),
   `AssistPolicy.kt` ("nenhum comando de assistência existe ainda") e
   `SessionAuditLog.kt` ("ações de assistência vão registrar aqui")
   estão obsoletos em relação ao código.
4. **`server/` não é o relay em uso.** É o relay Node alternativo
   antigo (limite próprio de 512 KB por mensagem); app e scripts têm a
   URL do Worker fixa no código, sem configuração.
5. **O limite de ~1 MiB não é do Worker.** O Worker não limita frame
   nem faz rate limit; os tetos são dos endpoints, e nem são o mesmo
   número: Python usa 1.048.576 bytes decodificados nos dois sentidos;
   o app recusa base64 acima de 1.400.000 caracteres na entrada e a
   constante `CryptoChannel:MAX_BLOB_BYTES` não é usada em nenhum
   caminho do app.
6. **Saída do celular não avisa o Muse na hora.** O Worker só manda
   `peer-offline` ao celular quando o Muse sai; quando o celular sai,
   o Muse só descobre no próximo blob (resposta `peer-offline`) ou por
   silêncio/watchdog. O `PeerOfflineError` do cliente Python depende
   disso.
7. **Segundo celular sobrescreve o primeiro.** A regra "um por vez" com
   despejo por stale vale só para o papel `muse`; um hello `phone` novo
   toma o papel sem fechar o socket anterior explicitamente.
8. **`send` carrega o arquivo inteiro em memória** (lista de chunks
   base64 em `RelayService:sendFile`) e não tem timeout total: com o
   canal "pronto" mas acks nunca chegando, ele reenvia a janela a cada
   2 s indefinidamente, ocupando a fila única de comandos. Um
   `upload_to_drive` longo também bloqueia os comandos seguintes (os
   acks, não: eles são tratados fora da fila).
9. **`expiryChecker` pode duplicar.** Cada `onStartCommand` agenda um
   novo ciclo de 60 s sem cancelar o anterior, e o `onDestroy` não
   remove os callbacks do `expiryHandler` — instâncias antigas do
   serviço podem continuar conferindo a expiração.
10. **`assist_scroll` existe no app, não no cliente.** O serviço
    executa `assist_scroll`, mas a CLI de `muse_relay_assist.py` não o
    expõe (a rolagem pelo Muse usa `assist_swipe`).
11. **Entrega da fila não é fim-a-fim.** Sem ack de blob, "entregue"
    significa aceito pela fila do transporte local; a exatamente-uma-vez
    da fila de saída é da descarga, não da chegada ao Muse.
12. **Nome do APK é convenção de entrega.** A CI produz
    `app-release.apk`; "Muse Bridge.apk" e o registro do SHA-256 na
    entrega dependem do processo manual ao redor da run (o resumo da
    run já traz o SHA-256).
