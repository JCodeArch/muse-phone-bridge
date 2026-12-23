# Canal de arquivos — Revisão de ameaças

> Documento de revisão (item P2-3 do plano). **Não é código e não corrige
> nada**: os achados vão para a tabela da §12, com severidade e
> classificação, para decisão do coordenador e do Jonathas.
> Base: HEAD `3085813` (build #185). Arquivos modificados na working tree
> por outra frente (P1-2/P1-3) **não** foram usados como evidência do
> estado entregue, exceto o snapshot de diagnóstico, tratado na §10 como
> "em implementação, revisão pendente quando entregar".
> Padrão de evidência: afirmação só com código lido, citado como
> `arquivo:classe/função`. O que não deu para provar no código está
> marcado **não provado** — não é fato.
> A assistência remota (ler a tela e tocar nela) tem documento próprio,
> `docs/REMOTE_ASSISTANCE_SECURITY.md`; aqui ela aparece só na fronteira
> com o canal de arquivos (§9), sem duplicar aquela análise.

## Resumo executivo

O desenho central é sólido para o que ele promete: o token de
pareamento (256 bits) é a raiz de autenticação e nunca a chave de
cifra; cada conexão negocia chaves efêmeras ECDH P-256 autenticadas
por HMAC derivado do token; os comandos viajam em envelopes
AES-256-GCM com HMAC por mensagem e anti-replay; o Worker da
Cloudflare, passivo, só vê blobs opacos. Os caminhos são
canonicalizados dentro de `/storage/emulated/0`, escrita nunca mira a
raiz, `move` nunca sobrescreve, `delete` nunca apaga diretório com
conteúdo, e há rate limit de 20 comandos/10 s.

Mas a revisão encontrou um desvio grave fora desse desenho e alguns
limites que precisam estar escritos, porque são fáceis de esquecer:

1. **Crítica — `MuseBridgeProvider` exportado sem autenticação
   (CORRIGIDO em 2026-12-12, no mesmo dia desta revisão).**
   Qualquer app instalado no aparelho podia chamar o provider e
   contar/listar/ler arquivos do armazenamento compartilhado que o
   Bridge consegue ler, sem token, sem E2E, sem validade da chave e
   sem registro em log. Era um contorno completo do pareamento pelo
   lado local (§11, F-01). Correção: provider removido por inteiro
   (classe apagada, entrada fora do manifest; ele nunca foi usado —
   o caminho real é o relay E2E), com regressão em
   `test_security_provider.py`. Builds anteriores à correção têm a
   superfície aberta enquanto instaladas.
2. **O Worker vê o token.** Ele vai na URL do WebSocket, no `hello` e
   em cada blob (`device_id`). Um Worker **passivo** não decifra
   nada; um Worker **ativo/comprometido** tem a raiz de autenticação
   e pode se passar por qualquer um dos lados nas sessões futuras
   (MITM com HMAC válido). O E2E protege contra leitura passiva e
   contra a rede, não contra o intermediário que detém o token
   (§5, F-02).
3. **Anti-replay tem um furo por re-handshake.** Reenviar uma
   troca de chaves capturada (mesma chave pública) é aceito, zera os
   contadores e deriva as mesmas chaves — envelopes antigos voltam a
   ser aceitos. Não há separação de direção/papel nas chaves nem no
   HMAC da troca, o que também permite reflexão (§4, F-03/F-04).
4. **O telefone autoriza o token, não a intenção.** Não há
   confirmação por comando nem allowlist de pastas no caminho do
   relay: quem tem o token — ou um prompt malicioso que convença o
   Muse — pode ler, enviar, mover, apagar e subir ao Drive qualquer
   arquivo do armazenamento compartilhado que o app alcance, dentro
   das guardas de caminho. As pastas concedidas (SAF) não são
   conferidas nesse caminho (§6, §11, F-05).
5. **Auditoria do canal de arquivos é fraca onde importa.** Os
   eventos de segurança do canal vão para um log encadeado por
   SHA-256, mas os comandos de arquivo bem-sucedidos (inclusive
   `delete`/`move`/`send`/`upload_to_drive`) só vão para o Histórico
   comum: 100 entradas, apagável pelo botão, com caminhos completos
   (§8, F-07).

Nada aqui foi corrigido. A §12 lista tudo com severidade.

---

## 1. Escopo e método

Cobre o canal de arquivos de ponta a ponta no HEAD `3085813`:

- App Android: `PairingStore.kt`, `CryptoChannel.kt`,
  `RelayClient.kt`, `RelayService.kt`, `BridgeCommandExecutor.kt`,
  `AnyDirectoryAccess.kt`, `MuseBridgeProvider.kt`, `OutboundQueue.kt`,
  `ActivityLog.kt`, `SessionAuditLog.kt`, `AssistAuditLog.kt`,
  `DriveAccount.kt`, `DriveUpload.kt`, `WatchId.kt`,
  `MainActivity.kt`, `AndroidManifest.xml`.
- Cliente Muse: `muse_relay_e2e.py` e os scripts `muse_relay_*.py`
  que o usam.
- Relay: `cloudflare-worker/src/index.js` (+ `wrangler.toml`).
- Fronteira com a assistência: `AssistSession.kt`, `AssistPolicy.kt`,
  `AssistBanner.kt` — só o resumo da §9.

Fora de escopo: segurança da conta Google/Drive em si, da conta
Cloudflare, do aparelho (root, bootloader), da loja de onde o APK é
instalado e do chat onde o token é colado — citados como atores ou
superfícies quando afetam o canal, sem auditoria própria.

Método: leitura do código no HEAD (`git show HEAD:<path>` nos arquivos
modificados na working tree). Um achado foi reproduzido executando o
código do Worker num harness local (F-06, §5.3). Os demais são
conclusões diretas de leitura; onde a conclusão depende de
comportamento da plataforma (Android/Cloudflare/Google) que o repo
não prova, está marcado **não provado**.

## 2. Modelo de ameaça

### 2.1 O que se protege

| Ativo | Por quê |
|---|---|
| Arquivos do armazenamento compartilhado (`/storage/emulated/0`) | É o objeto do canal: nomes, tamanhos, existência e conteúdo. Inclui fotos, documentos, downloads, mídia de mensageiros — tudo que estiver fora dos dados privados de outros apps e ao alcance das permissões do Bridge. |
| Conteúdo e metadados das mensagens do canal | Comandos revelam caminhos e intenções; resultados revelam listagens e conteúdo de arquivo (`send` em chunks) e IDs do Drive. |
| Token de pareamento | Raiz de autenticação: quem o tem é "o Muse" para o telefone e "o telefone" para o Muse (§3). |
| Conta Drive conectada | O app sobe arquivos para ela com escopo `DRIVE_FILE` (§7); um comando indevido vira arquivo criado na conta do dono. |
| Disponibilidade | Conexão, fila de comandos, bateria/dados do aparelho, cota do Worker, e a própria integridade dos arquivos (mover/apagar é destrutivo). |
| Trilha de auditoria | Saber depois o que aconteceu; um log adulterável ou inundável vale pouco (§8). |

### 2.2 Atores

| Ator | Capacidade assumida | O que o desenho faz contra ele |
|---|---|---|
| **Dono do celular** | Instala, pareia, concede "acesso a todos os arquivos", conecta o Drive, revoga, define validade, inicia sessão de assistência com toque físico. | É a autoridade; o app obedece. Os riscos aqui são de consentimento mal informado (a UI promete mais restrição do que o código impõe — F-05) e de exposição acidental do token (F-11). |
| **Muse (legítimo)** | Tem o token (colado no chat, passado por stdin aos scripts), roda `muse_relay_e2e.py`. | É o peer esperado. O telefone não distingue "Muse a pedido do dono" de "Muse por iniciativa própria": autoriza o token, não o pedido (F-05). |
| **Worker/Cloudflare (intermediário)** | Termina o TLS, vê URL, `hello`, blobs, presença, tamanhos e timing; pode atrasar, descartar, duplicar, reordenar e injetar frames; se comprometido ou operado de má-fé, pode usar o que vê — inclusive o token. | Passivo: E2E impede leitura (§4–§5). Ativo com o token: nada no protocolo o barra de MITM futuro (F-02). Injeção sem token: GCM/HMAC barram, com as exceções de replay/reflexão (F-03/F-04). Negar serviço: sempre pode. |
| **Atacante de rede** | Observa/injeta no caminho até a Cloudflare (Wi-Fi hostil, ISP, DNS). | `wss://` obrigatório no app (`RelayClient:connect` recusa `ws://`) e E2E por cima. Vê host, timing e tamanhos; não vê token nem conteúdo sem quebrar TLS. Sem pinning de certificado no código — a confiança é a da CA do sistema (app) e da biblioteca (Python). |
| **Atacante com o token** | Vazamento do chat, clipboard, QR fotografado, log, etc. | É indistinguível do Muse legítimo e também pode se passar pelo telefone (§11). Só a expiração/revogação e as guardas de caminho/assistência limitam. |
| **App malicioso no celular** | Outro app instalado, sem permissões especiais; pode chamar componentes exportados, ler o que o Android lhe permite, tentar o clipboard, sobrepor tela se tiver permissão, falar com a internet. | Contra o relay: sem token, não entra na sala útil. **Contra o provider exportado: lê arquivos sem token (F-01).** Dados privados de outros apps e do próprio Bridge seguem fora do alcance dele pelo sandbox do Android (premissa da plataforma, não do código). |
| **Prompt malicioso** | Conteúdo que o Muse lê (nome/conteúdo de arquivo, tela, mensagem, página) com instrução embutida tentando comandar o Muse; ou sessão do Muse sequestrada/alucinando. | No canal de arquivos, **nenhuma defesa no telefone**: comando válido do token executa. As defesas são comportamentais (instruções ao Muse, aprovação do dono no chat) — fora do código do app. Na assistência, há defesas duras no telefone (§9). |

### 2.3 Premissas

- O aparelho não está com root nem comprometido; o sandbox do
  Android e o Keystore valem. Com root, token, arquivos e logs estão
  expostos e este documento não se aplica.
- O APK instalado é o do repo (assinatura estável); sideload e Play
  Protect são problema de distribuição, não deste canal.
- A Cloudflare executa o Worker publicado a partir deste repo. O repo
  não prova qual versão está no ar nem a configuração de logs da
  conta — **não provado** (§5.4).

## 3. Token de pareamento

### 3.1 Geração, guarda, exibição

- **Geração** (`PairingStore:token`): 32 bytes de `SecureRandom`,
  base64url sem padding (43 caracteres, 256 bits). Gerado preguiçosamente
  na primeira leitura e guardado; leituras seguintes devolvem o mesmo.
- **Guarda** (`PairingStore`): `EncryptedSharedPreferences`
  (chaves AES256-SIV, valores AES256-GCM) com `MasterKey` AES256-GCM
  do Keystore. `android:allowBackup="false"` no manifest. Nenhuma
  chave de sessão é persistida (`CryptoChannel` cabeçalho).
- **Exibição** (`MainActivity:showKey`, aba Chave): mascarado por
  padrão (olho para revelar), botão de copiar para o clipboard em
  texto puro, sem marca de conteúdo sensível no `ClipData`
  (`MainActivity` botão `copyKeyButton`). O QR code com o link
  `musebridge://pair?token=…` (`PairingMethods:pairingLink`) é gerado
  sempre que a tela abre e fica na aba Chave mesmo com o texto
  mascarado — quem fotografa a aba leva o token (F-11).
- **Código curto de 6 dígitos** (`PairingMethods:shortCode`): existe
  no código, mas nenhum caminho lido o aceita como credencial (sem
  chamador no HEAD). Não é uma segunda senha fraca — é código morto
  (F-17). Se um dia for aceito, o desenho muda por completo.
- **Lado Muse**: os scripts leem o token da primeira linha do stdin
  e não o gravam (`muse_relay_*.py`); ele vive na memória do processo
  e, antes disso, no chat onde foi colado. Os exemplos de uso nos
  docstrings (`echo TOKEN | …`) convidam a digitar o token literal no
  shell, onde ele pode parar no histórico (F-11).

### 3.2 Papel: raiz de autenticação, nunca chave de cifra

O token tem três usos, nenhum deles cifrar conteúdo:

1. **Nome da sala**: é o `device_id` da URL do WebSocket e dos frames
   (§5.1). Quem sabe o token sabe em que sala entrar.
2. **Autenticação da troca de chaves**: `authKey =
   SHA-256("muse-bridge-auth-v1" ‖ token)` assina (HMAC) as chaves
   públicas efêmeras (`CryptoChannel:authKey`,
   `muse_relay_e2e:auth_key`).
3. **Derivação da chave de sessão de assistência** (fronteira, §9).

As chaves que cifram vêm do ECDH efêmero (§4). Isso é deliberado e
está documentado nos dois lados: como o relay vê o token, qualquer
chave derivada só dele seria legível pelo relay. O que o desenho
**não** resolve é o relay usar o token ativamente (F-02) — a
autenticação prova posse do token, e o relay o possui.

`PairingStore:isValid` (comparação de string comum, não
constant-time) só é chamado por `BridgeService`, que não tem caminho
de rede no HEAD — código morto, sem superfície (F-17).

### 3.3 Validade, countdown, expiração

- Durações oferecidas (`MainActivity:expiryDurationsMs`): sem
  expiração (**padrão**), 1 h, 6 h, 1 dia, 7 dias, 30 dias.
- O countdown **só começa na primeira conexão do Muse**
  (`PairingStore:startCountdownIfNeeded`, chamado no `peer-online`
  em `RelayService:connect/onPeer`): ou seja, no `hello` de quem tem
  o token, antes mesmo de o handshake E2E completar. Antes disso a
  chave espera válida indefinidamente.
- Trocar a duração com o countdown andando **reinicia a contagem**
  a partir de agora (`PairingStore:setExpiry`); escolher "sem
  expiração" limpa o prazo; escolher uma duração depois de expirada
  **revive o mesmo token** sem revogar. Tudo isso é ação do dono na
  tela — registrado aqui porque "expirada" não é um estado terminal
  do token, é um estado até o dono mexer no seletor.
- Corte ao expirar, em três lugares: `RelayService:connect` recusa
  conectar; `RelayService:handleCommand` confere no início de cada
  comando; `expiryChecker` confere a cada 60 s, encerra a assistência,
  limpa a fila de saída e desconecta. **Comando já em execução não é
  interrompido** por essas checagens: um `upload_to_drive` ou `send`
  longo iniciado antes do prazo não reconfere a validade durante a
  transferência (`RelayService:uploadToDrive/sendFile`,
  `DriveUpload` sem checagem de cancelamento) — F-10.
- Expiração usa relógio de parede (`System.currentTimeMillis`):
  adiantar/atrasar o relógio do aparelho mexe no prazo. Quem pode
  mexer no relógio é o dono (ou um app com privilégio que ele não
  tem por padrão); risco aceito de fato.

### 3.4 Revogação

`MainActivity:revokePairing` + `PairingStore:revoke`: encerra a
assistência, apaga token e prazos, para e reinicia o `RelayService`;
o serviço novo gera um token novo ao conectar. Efeitos provados no
código:

- A sala antiga é abandonada: quem tem o token velho fica sozinho
  nela; o telefone nunca mais entra lá.
- A fila de saída guardada sob o token velho é limpa com registro
  (hash do token muda — `RelayService:checkOutboundQueueToken`).
- Sessão de assistência em curso morre (`AssistSession.end`).

O que a revogação **não** faz: não desconecta a conta Drive, não
apaga as pastas concedidas, não troca o `watch_id`, não afeta o
provider exportado (F-01) e não cancela transferência já em execução
de forma provada (F-10 — `onDestroy` chama `shutdownNow`, mas I/O
bloqueante pode não responder à interrupção; **não provado** no
aparelho).

## 4. Criptografia E2E v2

Espelhos: `CryptoChannel.kt` (app) e `E2EChannel` em
`muse_relay_e2e.py` (Muse). Constantes e layouts idênticos; mudar um
sem o outro quebra o canal (flag day, sem fallback para texto puro:
blob em texto que não é `key-exchange` é recusado em
`RelayService:onRelayBlob`).

### 4.1 Troca de chaves

- Cada lado gera um par EC P-256 efêmero: no app, um `CryptoChannel`
  novo a cada `RelayService:connect`; no Python, um `E2EChannel` por
  objeto `RelayConnection` — **reconectar no mesmo objeto reusa o par**
  (`_reset_for_connect` não regenera; os scripts criam objeto novo por
  reconexão, mas a API permite reuso — F-13).
- A chave pública (DER/SPKI) viaja em blob de texto com
  `HMAC-SHA256(authKey, pub)`. Quem não tem o token não injeta chave:
  o HMAC é conferido com comparação constant-time
  (`MessageDigest.isEqual` / `hmac.compare_digest`) antes do ECDH.
- Segredo compartilhado ECDH → `encKey = SHA-256("muse-bridge-enc-v1"
  ‖ segredo)`, `macKey = SHA-256("muse-bridge-mac-v1" ‖ segredo)`.
  É um KDF caseiro de um hash com separação de domínio, sem HKDF e
  sem amarrar o transcript (chaves públicas, papéis, sala) — F-13.
- **Forward secrecy**: chaves efêmeras por conexão e nada persistido;
  comprometer o token depois não abre sessões passadas gravadas,
  desde que as chaves efêmeras tenham sumido da memória. Não há
  zeramento explícito de chaves nos dois lados (GC decide) — a
  garantia é "não persistido", não "apagado provado" (F-13).

### 4.2 Envelope, HMAC e anti-replay

- Envelope: `nonce(12B aleatórios) ‖ AES-256-GCM(encKey, nonce,
  outer, aad="muse-bridge-e2e-v1")`, onde `outer` é o JSON
  `{v:2, seq:N, hmac, msg}` e `hmac = HMAC-SHA256(macKey, seq_be8 ‖
  msg)`. A tag GCM autentica o texto cifrado; o HMAC autentica o
  peer por mensagem (defesa em profundidade, já que a chave é
  simétrica compartilhada).
- Anti-replay: contador monotônico por direção, rejeita
  `seq <= último visto`; **HMAC conferido antes do seq**, para um
  seq forjado não travar o contador (`CryptoChannel:decrypt`,
  `E2EChannel.decrypt`). Lacunas de seq são aceitas (reordenação do
  relay vira perda do comando atrasado, não corrupção).
- Nonce GCM aleatório de 96 bits sem contador nem limite de mensagens
  por chave/rekey em conexão longa: na prática, o volume do canal
  (rate limit + chunks) fica muito abaixo do limite de colisão;
  registrado como trabalho futuro, não defeito explorável hoje
  (F-13).

### 4.3 Re-handshake — onde o anti-replay quebra (F-03)

`completeKeyExchange`/`complete_key_exchange` aceita uma nova troca
de chaves a qualquer momento, inclusive com o canal já pronto
(re-handshake legítimo quando o outro lado reconecta), e ao aceitar
**zera os contadores**. O par efêmero local não muda no
re-handshake: se a chave pública recebida for a mesma de antes, o
segredo e as chaves derivadas são os mesmos — e envelopes antigos
capturados voltam a passar no GCM, no HMAC e no seq.

Consequência: quem captura blobs (o Worker vê todos; um atacante de
rede, não, por causa do TLS) pode **reenviar a troca de chaves do
Muse e depois reenviar um comando antigo** — por exemplo um
`delete`, `move` ou `upload_to_drive` já executado — e o telefone o
executa de novo. O mesmo vale no sentido contrário (respostas
antigas para o Muse). A troca de chaves não carrega nonce, época
nem qualquer frescor que impeça o reenvio dela mesma.

Agravante de desenho: o Worker já tem o token (F-02), então para ele
isso é só um caminho a mais; o furo importa porque quebra a garantia
declarada do anti-replay e porque sobreviveria a um conserto futuro
do token-na-URL se não for tratado junto.

### 4.4 Sem separação de direção/papel (F-04)

`encKey`/`macKey` são as mesmas nos dois sentidos, o AAD é fixo e o
HMAC da troca de chaves cobre só a chave pública, sem papel.
`completeKeyExchange` nem confere o campo `role` recebido. Logo:

- **Reflexão de envelope**: um blob do telefone refletido de volta
  para o telefone decifra e autentica como se fosse do Muse (e
  vice-versa). Nem toda resposta refletida vira comando útil, mas
  algumas têm a forma de comando (resultado de `delete`/`move`/`list`
  carrega `cmd` e `path`/`src`/`dest` e seria reexecutado por
  `RelayService:handleCommand`).
- **Reflexão da troca de chaves**: devolver ao telefone a própria
  chave pública dele é aceito (HMAC válido), o canal fica "pronto"
  consigo mesmo e os contadores zeram — no mínimo negação de serviço
  e confusão de estado.

### 4.5 Limite de blob

1 MiB decodificado (`CryptoChannel.MAX_BLOB_BYTES`). No app, a
chegagem é pelo tamanho do base64 **antes** de decodificar
(`RelayService:onRelayBlob`, >1.400.000 caracteres recusado com
audit). No Python, `recv_obj` decodifica o base64 **antes** de
conferir o tamanho — um frame gigante custa a decodificação inteira
antes da recusa (F-08). No Worker, não há limite de tamanho nem de
taxa no código; o que a plataforma impõe é **não provado** pelo repo.

## 5. O Worker: o que vê, o que não vê, o que pode fazer

`cloudflare-worker/src/index.js`: um Durable Object por sala
(`idFromName(device_id)`), papel auto-declarado no `hello`
(`"muse"`/`"phone"`), um único `muse` por sala (segundo é recusado,
com despejo do silencioso há >60 s), blobs repassados ao outro papel,
ping/pong de presença, e o endpoint de presença por `watch_id`.

### 5.1 O que o Worker vê

- **O token, três vezes**: na query da URL (`?device_id=<token>`,
  montada em `RelayService:connect` e `muse_relay_e2e:RELAY_URL`), no
  `device_id` do `hello` e no `device_id` de **cada blob**
  (`RelayClient:sendBlob`, `RelayConnection._send_plain/send`). Tudo
  dentro do TLS — a rede não vê, o endpoint vê sempre.
- As **chaves públicas** efêmeras e seus HMACs (blob de texto).
- **Blobs opacos**: conteúdo cifrado, mas com tamanho, direção,
  timing e frequência — dá para inferir, por exemplo, que houve um
  `send` grande, quantos chunks, quando o dono usa o Bridge e com
  que ritmo. Sem padding nem tráfego de cobertura.
- **Presença e identidade estável**: a sala é o token (estável até
  revogar); o `hello` do telefone liga o `watch_id` à mesma sala,
  então o Worker pode correlacionar presença, token e horários.
- IPs e metadados de conexão que a Cloudflare vê por natureza
  (plataforma; o código do Worker não os lê nem registra).

### 5.2 O que o Worker não vê (passivo)

Conteúdo de comandos, caminhos, nomes e conteúdo de arquivos,
resultados, dumps de tela e o `goal` da assistência: tudo dentro do
envelope E2E. Sem usar o token ativamente, injetar blob forjado
falha no GCM/HMAC e vira `decrypt_failed` no audit; alterar um byte
idem. Duplicar envelope na mesma época falha no seq; reordenar
derruba o atrasado. Restam ao Worker passivo: metadados (§5.1) e
negar/atrasar serviço.

### 5.3 O que o Worker pode fazer se comprometido/ativo

- **Impersonar qualquer lado nas sessões futuras (F-02)**: com o
  token, entra na sala como `muse` (quando o slot está livre ou o
  legítimo silencia >60 s), completa o handshake com HMAC válido e
  comanda o telefone de verdade; ou entra como `phone` — o papel
  telefone **não tem trava de unicidade** (um segundo `hello`
  `phone` sobrescreve o mapa e passa a receber os blobs do Muse,
  F-16) — e responde ao Muse com resultados forjados. MITM completo
  entre os dois também é possível, com um handshake para cada lado.
- **Replay e reflexão** sem nem usar o token (F-03/F-04).
- **Negar serviço**: derrubar, atrasar, ocupar o slot `muse`
  (desde 2026-12-23 o slot é newest-wins: quem tem o token despeja
  e é despejado, ninguém tranca o legítimo fora; briga de dois
  detentores do token se despeja visivelmente),
  inundar o telefone com blobs inválidos que geram audit e linha de
  Histórico a cada um (F-08), ou simplesmente desligar.
- **O que ele não consegue**: decifrar sessões passadas gravadas
  (forward secrecy, §4.1), nem agir depois da revogação — o token
  novo é outra sala que ele só conhece se o telefone conectar nela
  (e aí volta a vê-lo na URL).

### 5.4 Presença (`watch_id`) e o furo da rota interna (F-06)

O `watch_id` é um UUID aleatório guardado em prefs comuns
(`WatchId`), mostrado na aba Início com botão de copiar, enviado no
`hello` do telefone e dentro do `device-info` cifrado. (Estado
pós-Fase B: oculto por padrão, prefs cifradas, rotacionável — §13;
a sondagem sem autenticação segue por desenho.) Não dá acesso a
arquivos: `GET /presence/<watch_id>` responde só
`{"online": bool}`, sem autenticação, com frescor de 120 s. Quem tem
o `watch_id` pode sondar o padrão online/offline do aparelho
(F-15) — e o watcher do Muse faz exatamente isso, por desenho.

**Furo provado por execução**: o comentário do Worker diz que a
escrita interna de presença (`POST /internal/presence`) "nunca é
roteada a partir do fetch público". Não é verdade: o fetch público
roteia qualquer caminho com `?device_id=` para a sala daquele id, e
a sala trata `/internal/presence` como escrita. Com
`device_id=watch:<watch_id>`, a sala é o próprio objeto de presença.
Reproduzido com o código do HEAD num harness local: um POST não
autenticado para `/internal/presence?device_id=watch:<id>` com
`{"online":true}` respondeu 200 e a consulta seguinte de presença
respondeu `{"online":true}` — **presença forjável por quem conhece o
`watch_id`**, nos dois sentidos. Impacto: notificação falsa de
"Bridge disponível", watcher enganado; não dá acesso a arquivos.

### 5.5 Logs do Worker/Cloudflare — não provado

O código do Worker não tem nenhum `console.log` e o `wrangler.toml`
não configura observabilidade. Se a Cloudflare registra URLs (com o
token na query) em logs/analytics da conta, com que retenção e quem
acessa, **não é provado pelo repo** — depende da conta. O risco
estrutural fica: token em query string é a forma clássica de vazar
segredo para log de proxy/analytics; aqui ele também vai no corpo
dos frames, então tirar só da URL não basta enquanto o `device_id`
for o token (F-02).

## 6. Guardas de caminho e comandos de arquivo

### 6.1 A guarda central

`BridgeCommandExecutor:safeFile/safeTarget`:

- Canonicaliza o caminho (`File.canonicalFile`, resolve `..`,
  `.` e symlinks) e exige que ele seja a raiz
  `/storage/emulated/0` ou esteja abaixo dela
  (`root.path + "/"`). Fora disso — sistema, dados privados de
  outros apps (`/data/data/...`), escape com `..`, symlink apontando
  para fora — retorna `null` e o comando é recusado
  (`path_not_allowed` para `send`/`upload_to_drive`; resultado
  vazio/zero/`ok:false` nos demais).
- **Escrita nunca mira a raiz**: `safeTarget` recusa a própria raiz
  para `mkdir`/`move`/`delete`.
- Leitura pode mirar a raiz: `count`/`exists`/`list`/`search` na
  raiz são permitidos por desenho.

Limites honestos da guarda:

- **Dentro** do armazenamento compartilhado não há blocklist:
  `Android/data`, `Android/obb`, `.Trash`, mídia de mensageiros,
  `DCIM`, `Download` — tudo é caminho válido para o código. O que
  efetivamente abre é a permissão que o Android deu ao Bridge
  ("acesso a todos os arquivos" tem exceções próprias da plataforma);
  o código não confere `hasAllFilesAccess()` nem as pastas
  concedidas no caminho do relay — quem decide é o sistema de
  arquivos, e a recusa vira lista vazia/erro, não `path_not_allowed`.
  Quais subárvores o Android protege mesmo com a permissão é
  comportamento da plataforma, **não provado** por este repo (F-12).
- **TOCTOU**: os comandos do executor usam o `File` canonicalizado,
  mas `send`/`upload_to_drive` conferem com `safeFile(path)` e depois
  abrem `File(path)` cru (`RelayService:sendFile/uploadToDrive`) —
  um symlink trocado entre a checagem e a abertura, por um app com
  escrita naquela pasta, poderia desviar a leitura (F-12). Janela
  pequena e exige atacante local com escrita; registrado, não
  dramatizado.

### 6.2 Comando a comando (o que o token pode)

Despacho em `RelayService:handleCommand`, execução em
`BridgeCommandExecutor` (exceto `send`/`upload_to_drive` no próprio
serviço). Sem comando de executar código, instalar app ou escrever
conteúdo arbitrário no telefone.

| Comando | Efeito | Guardas além do caminho |
|---|---|---|
| `count` | Nº de itens de um diretório (sem teto). | — |
| `exists` | Booleano de existência. | — |
| `list` | Página de 100 (nome, é-pasta, tamanho), ordem por nome, `offset` para paginar a pasta inteira. | Teto é por página, não por pasta. |
| `search` | Filhos diretos cujo nome contém a consulta (não recursivo), até 100 resultados. | Consulta em branco = vazio. |
| `send` | Conteúdo do arquivo para o Muse, chunks de 320 KB base64 dentro do envelope, janela de 5 com ack. | Só arquivo (não diretório). Carrega o arquivo **inteiro** em memória antes de enviar (F-09). |
| `upload_to_drive` | Telefone sobe o arquivo direto ao Drive (§7). | Só arquivo; Wi-Fi por padrão; Drive conectado. |
| `mkdir` | Cria diretório com pais; idempotente se já é diretório. | Nunca a raiz; se existe como arquivo, erro. |
| `move` | Move/renomeia arquivo ou **árvore inteira** num comando. | Nunca sobrescreve destino existente; nunca move diretório para dentro de si; pasta destino precisa existir; nunca a raiz como origem/destino. |
| `delete` | Apaga **um** arquivo ou diretório **vazio**. | Nunca a raiz; diretório com conteúdo sempre recusado. Apagar uma árvore exige apagar item a item — mas a 20 comandos/10 s isso é 7.200 itens/hora (F-17). |
| `assist_*` | Assistência remota. | Sessão com toque físico + HMAC próprio + blocklists (§9). |

Não há confirmação no aparelho por comando, nem notificação por
comando (só conexão e upload ao Drive notificam; o Histórico registra
depois). Com o app aberto, há animação de "trabalhando" e progresso —
visibilidade, não consentimento.

### 6.3 Pastas concedidas (SAF) não são a fronteira do relay (F-05)

O app tem seletor de pastas (`FolderGrantStore`, persistência SAF) e
a tela "O que o Muse pode fazer" diz que o Muse "só age nos
diretórios que você liberou". **No código do HEAD, o caminho do relay
não consulta `FolderGrantStore`**: `RelayService` e
`BridgeCommandExecutor` aceitam qualquer caminho dentro da raiz que o
Android deixe o app ler/escrever. As concessões SAF só aparecem na
lista da UI (e em `BridgeService`, morto). A fronteira real é:
token + guardas de caminho + permissão "todos os arquivos" do
Android. A promessa da UI e a fronteira do código divergem — ou a UI
está errada, ou falta a checagem; decisão do coordenador/Jonathas.
(Decisão registrada: alcance mantido, UI reescrita honesta na
Fase B — §13.)

## 7. Upload ao Drive

- **Conta e escopo** (`DriveAccount`): login Google no menu do app,
  escopo somente `DRIVE_FILE` (arquivos que o app cria ou que o
  usuário abre com ele) + e-mail. O e-mail fica em prefs comuns, é
  mostrado na aba Drive e vai para o Histórico ao conectar. O token
  OAuth é gerido pelo Google Sign-In/credencial, não gravado pelo
  código do app. "Desconectar" chama `signOut` e apaga o e-mail
  guardado; não revoga a concessão OAuth no Google (F-14).
- **Quem decide o destino**: o comando traz `drive_folder_id` e o app
  o usa como `parents` sem validar contra lista alguma
  (`RelayService:uploadToDrive`, `DriveUpload:uploadFile`). Quem tem
  o token escolhe a pasta; o que o escopo `DRIVE_FILE` aceita como
  pasta-mãe é regra do Google, **não provado** pelo repo. O upload é
  sempre criação de arquivo novo (nome repetido vira duplicata); não
  há comando de apagar/sobrescrever no Drive.
- **Wi-Fi por padrão** (`RelayService:isMobileDataUploadBlocked`):
  com `allow_mobile_uploads=false` (padrão, chave na aba Drive),
  bloqueia se a rede ativa é celular sem Wi-Fi. Nuances do código: a
  checagem é só no início (trocar de rede no meio não para o
  upload); sem rede ativa detectável, não bloqueia e deixa o erro de
  rede acontecer; transporte que não é Wi-Fi nem celular (ex.:
  ethernet/VPN) passa (F-14).
- **Progresso e registro**: `upload-start/progress/done/error` pelo
  canal cifrado; Histórico e notificação no aparelho ao concluir ou
  falhar. O arquivo não passa pelo Muse nem pelo relay — vai do
  telefone ao Google sobre TLS da biblioteca.

## 8. Rate limit, fila de comandos, logs e fila de saída

### 8.1 Rate limit e fila única

- **20 comandos / 10 s** (`RelayService:rateLimited`, janela
  deslizante), confirmado. Conta todo comando decifrado que chega ao
  `handleCommand`, incluindo `assist_*` e desconhecidos; **não**
  conta acks de chunk (tratados antes, em `onDecryptedCommand`),
  troca de chaves nem blobs inválidos (F-08). Recusa responde
  `rate_limited` e audita.
- O limite é de **quantidade**, não de custo: um `send`/`upload` de
  vários GB, um `list` de pasta gigante ou um `move` de árvore
  inteira contam 1 (F-17).
- **Fila única de execução** (`Executors.newSingleThreadExecutor`):
  um comando por vez, na ordem; acks fora da fila para o `send` não
  travar. Efeito colateral: um comando longo (upload) ou travado
  (F-09) segura todos os seguintes, inclusive `assist_*` e o
  `assist_end` remoto — o PARAR local não depende da fila.

### 8.2 Logs: encadeado vs. apagável (F-07)

| Log | Onde | Conteúdo | Proteção |
|---|---|---|---|
| `SessionAuditLog` | prefs comuns, JSON, até 1.000 | Eventos de segurança do canal: handshake/re-handshake, troca recusada, `decrypt_failed`, blob grande/base64 inválido, `rate_limited`, fila de saída (rejeitada/expirada/limpa/descarregada), recusas de HMAC/replay da assistência. Detalhe curto (contagens, `cmd` saneado, razão). | Hash encadeado SHA-256 (`prev‖ts‖event‖detail`), sem botão de limpar. |
| `AssistAuditLog` | idem, até 1.000 | Cada ação/recusa de assistência: sessão, comando, pacote, texto do nó (truncado a 100 e com códigos de 6 dígitos redigidos), resultado. | Mesmo encadeamento. |
| `ActivityLog` (Histórico) | prefs comuns, até 100 | O que o dono vê: conexões, **cada comando recebido com caminho completo**, uploads com nome/tamanho, erros com `e.message`, e-mail do Drive ao conectar, validade escolhida. | **Apagável** pelo botão "Limpar histórico"; rotação em 100. |

O que nunca é registrado, pelo código lido: token (há até máscara
defensiva na razão de queda, `RelayService:connect/onStatus`),
payload de blob, conteúdo de arquivo, dump de tela, chaves. Os
scripts Python também evitam imprimir token/URL (erros só com tipo da
exceção, `muse_relay_e2e:_send_raw`).

Lacunas provadas:

- **Comando de arquivo bem-sucedido não entra no log encadeado** —
  só no Histórico apagável de 100 linhas. Depois de 100 eventos (ou
  um toque em limpar), não há trilha íntegra de `delete`/`move`/
  `send`/`upload_to_drive`.
- A cadeia é hash **sem segredo** sobre prefs comuns: detecta edição
  ingênua, mas quem escreve nas prefs do app (root, backup adulterado
  — backup é desligado) recalcula a cadeia inteira. E `verifyChain`
  **não tem chamador** no HEAD: ninguém verifica no uso normal.
- Ao passar de 1.000, os mais antigos saem e a verificação vale da
  primeira entrada guardada em diante — inundar o audit com eventos
  baratos (blobs inválidos, F-08) **expulsa a evidência antiga**.
- Detalhe nem sempre saneado: `rate_limited` audita o `action` cru
  vindo do peer (existe `safeCmd`, mas não é usado ali) — texto
  arbitrário do token-holder dentro do audit/Histórico.

### 8.3 Fila de saída em texto puro (risco aceito, documentado)

`OutboundQueue` + `RelayService:sendBlobJson`: mensagens do telefone
para o Muse que não podem sair na hora esperam **em texto puro, só
em memória**, e são cifradas na descarga com as chaves/seq da época
em que saem (cifrar na entrada quebraria no re-handshake). Limites:
64 entradas, 2 MiB, 700 KB por entrada; TTL 120 s (fatos) e 30 s
(respostas `assist_*` com dump e `upload-progress`); cheia rejeita a
nova com registro, nunca expulsa a antiga em silêncio; limpa com
registro em peer-offline, chave expirada, revogação e desligamento;
sobrevive ao Reconectar manual (estática), morre com o processo.

Risco: durante o TTL, resultados de comando e dumps de tela existem
em claro na memória do processo. Quem lê a memória do app (root,
debug) lê a fila — mas quem lê a memória já lê as chaves da sessão.
Nunca vai a disco, que é a decisão certa aqui; o TTL curto limita a
janela. Classificado **risco aceito** — o desenho está justificado no
cabeçalho de `OutboundQueue.kt` e esta revisão concorda.

## 9. Fronteira com a assistência remota

Resumo apenas; a análise completa é
`docs/REMOTE_ASSISTANCE_SECURITY.md` e não é duplicada aqui.

- A assistência compartilha o mesmo transporte (sala=token, E2E v2) e
  a mesma fila única de comandos, mas tem **autorização própria e
  mais dura**: sessão só começa com toque físico no aparelho
  (`MainActivity` aba Ajuda → `AssistSession.start`), 15 min / idle
  3 min / cooldown 60 s, chave de sessão derivada do token +
  `session_id` aleatório de 128 bits, HMAC por comando verificado
  antes do seq (`AssistSession:validate`), blocklists duras de
  pacotes/settings/diálogos de permissão (`AssistPolicy`), banner com
  PARAR (`AssistBanner`) + notificação com PARAR, e audit próprio
  encadeado. Token sozinho **não** inicia sessão nem toca na tela.
- O canal de arquivos é o oposto: token sozinho basta, sem toque,
  sem sessão, sem blocklist de pastas. Quem avaliar o risco do token
  tem que somar os dois: com token, arquivos na hora; tela, só se o
  dono abrir a sessão — mas aí o `goal` e os dumps trafegam pelo
  mesmo canal e pela mesma fila de saída (§8.3).
- Expiração/revogação da chave encerram a sessão junto (§3.3/§3.4).

## 10. Snapshot de diagnóstico (em implementação)

`DiagnosticSnapshot.kt` existe na working tree (frente P1-2, **não
entregue**; fora do HEAD). Leitura do que há: política pura que monta
texto de diagnóstico gerado pelo dono no aparelho, com redação
(`sanitize`) de caminhos, e-mails, links, UUIDs, códigos de 6 dígitos
e sequências longas com cara de segredo, e com a regra declarada de
nunca incluir token/hash do token, `watch_id`, IDs de sessão, e-mail
do Drive, conteúdo de tela ou objetivo da assistência. A direção é
boa e coerente com esta revisão (o Histórico guarda caminhos
completos, §8.2, e o snapshot os reduz). **Revisão pendente quando
entregar**: conferir quem coleta os fatos (MainActivity/RelayService
modificados), o caminho de compartilhamento e casos de redação que
escapem (nome de arquivo sensível continua visível por desenho).

## 11. O que cada atacante consegue — síntese

### 11.1 Com o token

Pode, enquanto a chave estiver válida e o telefone conectado:

- Entrar na sala como `muse`, completar o E2E e executar todos os
  comandos da §6.2: enumerar o armazenamento compartilhado, ler
  qualquer arquivo ao alcance do app (`send`), subir qualquer arquivo
  ao Drive conectado na pasta que indicar, criar pastas, mover
  árvores, apagar arquivos e diretórios vazios um a um (20/10 s).
- Receber `muse-instructions` e `device-info` (bateria, espaço,
  versão do app, `watch_id`) a cada handshake.
- Ocupar o slot `muse` e negar o Muse legítimo; ou entrar como
  `phone` e se passar pelo telefone para o Muse (resultados
  forjados, F-16).
- Inundar logs (comandos, blobs inválidos) e expulsar evidência
  antiga (F-07/F-08).

Não pode, só com o token:

- Sair de `/storage/emulated/0` (guardas §6.1), ler dados privados
  de outros apps, executar código, instalar apps, escrever conteúdo
  arbitrário no telefone, sobrescrever arquivo existente via `move`,
  apagar diretório com conteúdo de uma vez.
- Iniciar sessão de assistência nem tocar na tela (§9); apagar no
  Drive ou ler o Drive (escopo é do app, no telefone).
- Continuar depois da expiração/revogação — exceto transferência já
  em execução (F-10) e o que já tiver exfiltrado.

### 11.2 Sem o token

- **Rede/relay**: adivinhar 256 bits é inviável; entrar numa sala
  qualquer só encontra a si mesmo. Pode inundar o Worker (salas,
  sockets, presença) e gastar cota/disponibilidade — sem rate limit
  no código do Worker (F-08). Com o `watch_id`, sonda presença e
  **forja presença** (F-06). Capturando blobs (só o Worker os vê),
  replay/reflexão (F-03/F-04).
- **No aparelho**: o provider exportado entrega leitura de arquivos
  sem token nenhum (F-01) — é, hoje, o caminho sem token mais grave.
  Fora ele: clipboard se o dono copiou a chave, QR na tela, overlay/
  acessibilidade de outro app — superfícies do sistema, não do canal.
- **Prompt malicioso**: não precisa do token se convencer quem tem —
  o Muse. O telefone não tem como distinguir (§2.2, F-05). A defesa
  é no comportamento do Muse e na aprovação do dono, fora deste
  código; o app ajuda só com visibilidade (Histórico, progresso,
  notificação de upload) depois do fato.

### 11.3 O provider exportado em detalhe (F-01)

Evidência no HEAD, sem ambiguidade:

- `AndroidManifest.xml`: `<provider android:name=".MuseBridgeProvider"
  android:authorities="com.jonathas.musebridge" android:exported="true"
  android:grantUriPermissions="true" />` — **sem**
  `android:permission`, `readPermission` ou `writePermission`.
- `MuseBridgeProvider:query` executa `count`/`exists`/`list` e
  `openFile` entrega o arquivo (`executor.send(path)` →
  `ParcelFileDescriptor` somente-leitura) para qualquer chamador:
  **não há conferência de token, de pacote/UID chamador
  (`Binder.getCallingUid` não aparece), de validade da chave, de
  pareamento, nem registro em log/audit**.
- Quem ele chama é o mesmo `BridgeCommandExecutor` do relay, com as
  mesmas guardas de caminho — ou seja, a única fronteira é
  `/storage/emulated/0` + o que o Android deixa o Bridge ler. Com
  "acesso a todos os arquivos" concedido (o modo normal de uso), um
  app qualquer sem permissão nenhuma lê, via
  `content://com.jonathas.musebridge/file/<caminho>`, arquivos que
  ele próprio não poderia ler — o Bridge vira um deputado confuso
  (confused deputy) da permissão ampla do dono.
- Funciona com o relay desligado, chave expirada ou pareamento
  revogado: nada no provider consulta esse estado.
- É somente leitura (sem `insert/update/delete` efetivos) — não
  apaga nem move. Severidade **crítica** mesmo assim: contorna
  token, E2E, validade e audit de uma vez, para o ativo principal
  (conteúdo dos arquivos), a partir do ator mais comum (qualquer app
  instalado). Se a permissão ampla não estiver concedida, o alcance
  cai para o que o Bridge lê sem ela — a falha continua, menor.

A leitura da frente de arquitetura estava **correta**; não há
conferência escondida de permissão/chamador no HEAD.

**Correção (2026-12-12):** o provider foi removido por inteiro —
classe `MuseBridgeProvider.kt` apagada e entrada retirada do
manifest (no lugar ficou um comentário proibindo reintroduzir
provider exportado sem permissão de assinatura e os mesmos
controles do relay). Ele nunca foi usado: nenhum cliente chamava
`content://com.jonathas.musebridge`; o caminho real sempre foi o
relay E2E. Regressão: `test_security_provider.py` (manifest sem
provider, classe ausente, nenhum `ContentProvider` nas fontes,
`exported="true"` só no launcher). A análise acima fica como
registro do que existia no HEAD revisado (`3085813`).

## 12. Achados

Severidade: impacto × facilidade no modelo da §2. Classificação:
**defeito** (corrigir), **risco aceito** (decisão consciente a
confirmar pelo Jonathas), **trabalho futuro** (melhoria sem urgência).
Nenhum foi corrigido nesta revisão, exceto o F-01, corrigido em
2026-12-12 logo após a revisão (ver §11.3).

| ID | Sev. | Achado | Evidência | Classe |
|---|---|---|---|---|
| F-01 | **Crítica** | Provider exportado sem autenticação: qualquer app conta/lista/lê arquivos do armazenamento compartilhado ao alcance do Bridge, sem token/E2E/validade/audit. **Corrigido em 2026-12-12: provider removido (classe + manifest), regressão `test_security_provider.py`.** | `AndroidManifest.xml` (provider `exported=true`, sem permission); `MuseBridgeProvider:query/openFile`; `BridgeCommandExecutor:count/exists/list/send` | Defeito (corrigido) |
| F-02 | Alta | Worker vê o token (URL, `hello`, cada blob): passivo não decifra, mas ativo/comprometido impersona os dois lados e faz MITM nas sessões futuras. E2E não protege contra o intermediário. | `RelayService:connect` (URL); `RelayClient:sendBlob`; `muse_relay_e2e:RELAY_URL/_send_plain/send`; `cloudflare-worker/src/index.js` (sala = `device_id`, papel auto-declarado) | Risco aceito (a confirmar) |
| F-03 | Alta | Replay por re-handshake: reenviar troca de chaves capturada zera contadores com as mesmas chaves; comando antigo volta a executar. Troca sem frescor/época. | `CryptoChannel:completeKeyExchange`; `muse_relay_e2e:E2EChannel.complete_key_exchange`; `RelayService:onRelayBlob` | Defeito (corrigido na Fase B, aguardando build/prova) |
| F-04 | Média | Sem separação de direção/papel (chaves, AAD, HMAC da troca sem `role`, `role` não conferido): reflexão de envelope e da própria troca de chaves. | `CryptoChannel` (derivação e `completeKeyExchange`); `muse_relay_e2e:E2EChannel` | Defeito (corrigido na Fase B, aguardando build/prova) |
| F-05 | Alta | Sem consentimento por comando nem allowlist de pastas no relay; pastas SAF não conferidas; UI promete restrição que o código não impõe. Prompt malicioso comanda via Muse. | `RelayService:handleCommand`; `BridgeCommandExecutor` (sem `FolderGrantStore`); `MainActivity:showWhatMuseCanDo` | Decisão do dono: alcance mantido, UI honesta (Fase B, aguardando build/prova) |
| F-06 | Média | Presença forjável: `POST /internal/presence?device_id=watch:<id>` não autenticado escreve no objeto de presença. Reproduzido executando o Worker do HEAD. **Corrigido em 2026-12-13 (Fase A, pendente de deploy): fetch público recusa `/internal/*`, `device_id=watch:*` e não-GET em `/presence/<id>`; escrita só via `stub.fetch` com header interno; prova `test_worker_hardening.mjs`.** | `cloudflare-worker/src/index.js` (fetch público + `RelayRoom:fetch`) | Defeito (corrigido, pendente de deploy) |
| F-07 | Média | Comandos de arquivo bem-sucedidos fora do audit encadeado; só Histórico apagável (100, caminhos completos, e-mail). Cadeia sem segredo, truncável por inundação, `verifyChain` sem chamador. | `RelayService:handleCommand/audit`; `SessionAuditLog`; `ActivityLog`; `MainActivity:showFullHistory` | Defeito (corrigido na Fase B, aguardando build/prova) |
| F-08 | Média | Blobs inválidos/troca de chaves sem rate limit, cada um grava audit+Histórico (reescrita inteira das prefs): inundação expulsa evidência e custa bateria/CPU. Worker sem limite de taxa/tamanho no código; Python decodifica antes de limitar. **Parte Worker corrigida em 2026-12-13 (Fase A, pendente de deploy): frame >1 MiB e taxa >240 rajada/120/s por socket fecham 1008, blob malformado recusado; custo no app e decode no Python seguem abertos.** | `RelayService:onRelayBlob`; `SessionAuditLog:log`; `ActivityLog:log`; `index.js`; `muse_relay_e2e:recv_obj` | Defeito (Worker Fase A + app Fase B, aguardando deploy/build/prova) |
| F-09 | Média | `send` carrega o arquivo inteiro em memória (chunks base64) e espera ack sem timeout: arquivo grande = OOM; ack que nunca vem = fila única travada para sempre. | `RelayService:sendFile` | Defeito (corrigido na Fase B, aguardando build/prova) |
| F-10 | Média | Expiração/revogação não interrompem transferência em execução de forma provada (`upload_to_drive`/`send` não reconferem; cancelamento do I/O não provado). | `RelayService:expiryChecker/handleCommand/uploadToDrive/sendFile`; `DriveUpload` | Defeito (corrigido na Fase B, aguardando build/prova) |
| F-11 | Baixa | Superfícies do token: clipboard sem marca sensível, QR com token sempre na aba Chave, token colado no chat e exemplos `echo TOKEN` no shell. | `MainActivity` (copiar/QR); `PairingMethods:pairingLink`; docstrings `muse_relay_*.py` | Corrigido na Fase B (clipboard sensível, QR oculto), aguardando build/prova; exemplos de shell sem token literal |
| F-12 | Baixa | Dentro da raiz não há blocklist (`Android/data` etc. dependem do Android — não provado); TOCTOU em `send`/`upload_to_drive` (confere canonicalizado, abre caminho cru). | `BridgeCommandExecutor:safeFile`; `RelayService:sendFile/uploadToDrive` | Corrigido na Fase B (blocklist + canonicalizado), resíduo TOCTOU teórico declarado |
| F-13 | Baixa | Higiene cripto: KDF de um hash sem HKDF/transcript, nonce GCM aleatório sem rekey, sem zeramento de chaves, par Python reusável ao reconectar no mesmo objeto. | `CryptoChannel`; `muse_relay_e2e:E2EChannel/RelayConnection._reset_for_connect` | Corrigido na Fase B (HKDF/transcript, nonce determinístico, zeramento) |
| F-14 | Baixa | Drive: `drive_folder_id` não validado; Wi-Fi só conferido no início e "sem rede" não bloqueia; desconectar não revoga concessão OAuth. | `RelayService:uploadToDrive/isMobileDataUploadBlocked`; `DriveAccount:signOut` | Corrigido na Fase B (destino validado, Wi-Fi durante, revogação ao desconectar) |
| F-15 | Baixa | `watch_id` em prefs comuns, exibido/copiável, presença sondável sem autenticação: padrão online/offline e correlação pelo Worker. | `WatchId`; `MainActivity` (aba Início); `index.js` (`/presence/`) | Mitigado na Fase B (oculto, prefs cifradas com migração, rotação); sondagem sem autenticação segue por desenho do watcher |
| F-16 | Média | Papel `phone` sem unicidade no Worker (segundo `hello` sobrescreve e recebe os blobs); slot `muse` ocupável por quem tem o token, negando o legítimo. **Parte phone corrigida em 2026-12-13 (Fase A, pendente de deploy): segundo hello despeja o antigo (newest wins, Reconectar nunca trancado), socket despejado não retoma o papel por ping/blob; prova `test_worker_hardening.mjs`. Slot muse virou newest-wins em 2026-12-23 (a recusa com stale trancava o legítimo: fantasma pingando + hibernação zerando o relógio de silêncio); prova na seção "fantasma" do mesmo teste.** | `cloudflare-worker/src/index.js:webSocketMessage` | Corrigido (phone Fase A; muse 2026-12-23) |
| F-17 | Baixa | Código morto que confunde a fronteira: `BridgeService`, `FolderGrantStore` fora do relay, `PairingMethods:shortCode/newToken`, `server/relay.js` legado. Rate limit por quantidade, não por custo (delete em massa a 20/10 s). | Arquivos citados; `RelayService:rateLimited` | Corrigido na Fase B (BridgeService, server/, BridgeCommand, FileListing e helpers mortos removidos); rate limit por custo segue aberto |

### 12.1 O que está bem e deve ser preservado

- Token de 256 bits com `SecureRandom`, guardado cifrado com chave do
  Keystore, backup desligado, mascarado na UI, revogável com efeito
  imediato sobre a sala.
- Token como raiz de autenticação e nunca chave de cifra; ECDH
  efêmero autenticado por HMAC constant-time; AES-256-GCM + HMAC por
  mensagem; HMAC antes do seq; sem fallback para texto puro (flag
  day); `wss://` obrigatório no app.
- Guardas de caminho canonicalizadas, escrita fora da raiz,
  `move` sem sobrescrever nem para dentro de si, `delete` só arquivo
  ou diretório vazio, sem comando de execução/instalação/escrita de
  conteúdo.
- Rate limit, fila única, limite de blob no app antes de decodificar,
  fila de saída só em memória com TTL e sem descarte silencioso.
- Logs sem token/payload/conteúdo; audit encadeado para eventos de
  segurança; assistência com autorização própria e dura (§9).
- Scripts do Muse leem o token por stdin e não o gravam nem imprimem.

### 12.2 Não provado (não afirmar sem evidência nova)

- Logs/analytics da Cloudflare sobre URLs com token, retenção e
  acesso; versão do Worker efetivamente no ar; limites de
  tamanho/taxa que a plataforma impõe ao Worker.
- Quais subárvores de `/storage/emulated/0` o Android protege mesmo
  com "acesso a todos os arquivos" neste aparelho/versão.
- O que o escopo `DRIVE_FILE` aceita como pasta-mãe arbitrária.
- Comportamento real de cancelamento de upload/send em
  expiração/revogação no aparelho (F-10) e alcance exato do provider
  sem a permissão ampla (F-01) — ambos pedem teste no aparelho.
- Snapshot de diagnóstico (§10): em implementação, revisão pendente
  quando entregar.

## 13. Referências internas

- `docs/REMOTE_ASSISTANCE_SECURITY.md` — assistência remota
  (ameaças, blocklists, sessão, decisões do Jonathas).
- `docs/V3_IOT_CHANNEL.md` — desenho original do canal E2E.
- `SECURITY.md` — escopo e o que o app nunca deve fazer. Nota: o
  F-01 viola na prática o "nunca ler pasta que o usuário não
  concedeu" para chamadores locais; e o F-05 mostra que, no relay, a
  concessão efetiva é a permissão ampla do Android, não a lista de
  pastas.
- Plano do app, item P2-3 — origem desta revisão.


## 13. Estado após a Fase B (2026-12-13)

Implementado na working tree sobre a Fase A, **aguardando build e
prova no aparelho** (a build só sobe depois da #194 instalada e
provada): F-03/F-04/F-13 protocolo v3 com legado v2 explícito na
transição (sem flag day; a direção de entrada da #194 segue furada
até atualizar o app — resíduo declarado), F-05 UI honesta sem
restringir o alcance (decisão do dono), F-07 auditoria HMAC com
âncora e comandos de arquivo registrados sem caminho completo,
F-08 agregação anti-inundação no app (Worker já na Fase A), F-09
send em fluxo com prazos, F-10 expiração/revogação interrompem
transferência, F-11 clipboard sensível e QR oculto, F-12 blocklist
`Android/data`/`Android/obb`/`.android_secure` e abertura pelo
caminho canonicalizado, F-13 HKDF com transcript e nonce
determinístico, F-14 destino/Wi-Fi/revogação do Drive, F-15
watch_id oculto/cifrado/rotacionável, F-17 código morto removido,
P2-5 organização generalizada com plano+aprovação. F-02 (Worker vê
o token) segue para a Fase C (desenho). Provas sem celular:
`test_f03_f04_protocol.py` 53/53, `test_f07_f14_transfers_audit_guards.py`
70/70, `test_f05_f17_organize.py` 47/47 e regressões.
