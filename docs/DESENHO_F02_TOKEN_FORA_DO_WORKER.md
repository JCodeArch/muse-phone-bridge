# Desenho F-02 — tirar a chave de pareamento do Worker (Fase C)

> Estado: **desenho aprovado para implementação futura, nada disto
> está em código de produção.** Escrito em 2026-12-13, após a Fase A
> (Worker endurecido e deployado: F-06/F-16/F-08) e a Fase B
> (app+cliente v3: F-03…F-17, implementada e segurada até a build
> #194 ser provada no aparelho). A Fase C só entra depois da prova
> da Fase B, em build própria, para não misturar regressões.
> Achado de origem: `docs/SEGURANCA_CANAL_ARQUIVOS.md` §5 e F-02.
> Valores de exemplo neste documento são falsos e rotulados.

## 1. Objetivo e não-objetivos

Hoje a chave de pareamento (token, 256 bits) chega ao Worker três
vezes por conexão: na query da URL (`?device_id=<token>`, que também
é o nome da sala), no `device_id` do `hello` e no `device_id` de
cada blob. O Worker passivo não decifra nada (E2E v3), mas um Worker
ativo ou comprometido — ou um vazamento de logs da conta Cloudflare
com URLs — detém a raiz de autenticação e pode, em sessões futuras,
entrar na sala como `muse` ou `phone`, completar o handshake E2E com
HMAC válido e comandar o telefone ou forjar respostas. É o único
caminho pelo qual o intermediário vira participante.

**Objetivo:** o Worker nunca ver o token nem nada que permita
completar o handshake E2E ou assinar como um par legítimo. Depois da
Fase C, comprometer o Worker (código, logs, storage) rende no máximo
metadados e negação de serviço — nunca comando do telefone, nunca
leitura de conteúdo, nunca impersonação em sessões futuras.

**O Worker continua vendo** (e este desenho não tenta esconder):

- Um identificador de sala estável (`room_id`, pseudônimo até a
  revogação) e a chave pública de sala derivada do token;
- `watch_id` de presença, ligado à sala no `hello` do telefone;
- IPs, horários, tamanhos, direção e ritmo dos blobs opacos;
- Presença online/offline do telefone.

**Não-objetivos / o que isto não resolve:**

- Negação de serviço pelo Worker: ele sempre pode derrubar, atrasar,
  reordenar (o seq E2E pega), descartar ou desligar. Autenticação
  perante o Worker não muda isso — ele é o transporte.
- Metadados e correlação (sala ↔ watch_id ↔ IP ↔ horários). Esconder
  isso exigiria padding, tráfego de cobertura e rotação de
  identificadores, fora do escopo e do orçamento de bateria.
- Comprometimento de um dos lados (telefone ou máquina do Muse):
  quem tem o token continua sendo raiz de tudo, como hoje.
- Expiração da chave: continua imposta pelo telefone, como hoje
  (§2.6). O Worker não ganha relógio de confiança.

## 2. Desenho proposto

A ideia central: **a sala passa a ser identificada pelo hash de uma
chave pública derivada deterministicamente do token, e cada par
prova posse do token assinando um desafio do Worker com a chave
privada correspondente — que nunca sai do par.** O Worker verifica
assinatura com a chave pública; não aprende segredo nenhum, não
precisa guardar registro nenhum, e não consegue assinar de volta.

Nenhuma mudança no E2E v3, no token, no pareamento ou na
`authKey`: a Fase C mexe só em como os pares entram na sala
(URL + `hello`), não no que trafega depois.

### 2.1 Derivações (domínios separados, HKDF-SHA256)

Todas a partir dos bytes UTF-8 da string do token, como a `authKey`
atual (`sha256("muse-bridge-auth-v1", token)`), com enquadramento
`frame()` (comprimento u32 BE + bytes) onde houver mais de um campo:

- **Escalar da chave de sala** (P-256, a mesma curva do E2E):
  `scalar = HKDF(token, info="muse-bridge-room-auth-v1", 48 bytes)
  mod (n−1) + 1`, onde `n` é a ordem do grupo P-256. Os 48 bytes
  antes do módulo tornam o viés desprezível. Os dois pares derivam
  o **mesmo** par de chaves — é um segredo compartilhado, como o
  token; a separação de papel vai na mensagem assinada (§2.3), não
  na chave. Quem tem o token já pode falar como qualquer papel
  hoje; a chave de sala não cria poder novo entre os pares, só
  prova posse perante o Worker.
- **Chave pública de sala**: `pub = scalar · G`, codificada SPKI
  DER canônico (91 bytes, mesmo formato exigido no E2E v3).
- **`room_id`**: `base64url(SHA-256(frame("muse-bridge-room-id-v1",
  pub_spki)))` — 43 caracteres. Amarrar o `room_id` ao hash da
  chave pública torna o registro **auto-autenticado**: o Worker
  confere `hash(pub) == room_id` e não precisa de TOFU, de storage
  de registro nem de "primeiro a chegar ganha a sala". Ninguém —
  nem o próprio Worker — consegue registrar outra chave naquela
  sala, porque outra chave tem outro hash e portanto outra sala.

Derivar é determinístico: mesmo token ⇒ mesma sala, mesma chave,
nos dois lados, sem trocar nada fora da banda e sem re-parear.
Revogar (token novo) ⇒ sala nova automaticamente (§2.6).

Implementação da derivação por lado:

- **Python (cliente Muse):** `cryptography` já é dependência;
  `ec.derive_private_key(scalar, SECP256R1())` e assinatura ECDSA
  direta.
- **Kotlin (app):** sem dependência nova. O escalar vira
  `ECPrivateKeySpec`; o ponto público é calculado uma vez por
  conexão com multiplicação escalar P-256 em `BigInteger`
  (~60 linhas de aritmética de curva conhecida) e montado via
  `ECPublicKeySpec`; a assinatura é ECDSA do JCA
  (`SHA256withECDSA`), convertida de DER para `r‖s` cru (64 bytes),
  formato que o WebCrypto verifica. Ed25519 foi descartado: JCA só
  a partir da API 33 e o `minSdk` é 26 (§7).
- **Worker:** WebCrypto nativo — `crypto.subtle.importKey("spki", …,
  ECDSA P-256)` + `verify`. Sem dependência, sem segredo.

Ressalva honesta: a multiplicação escalar em `BigInteger` não é
tempo-constante. Ela roda uma vez por conexão, no telefone do dono,
sobre um escalar que nunca muda; um atacante com medição de tempo
fina o bastante para extrair o escalar precisaria de acesso local
repetido ao aparelho desbloqueado — cenário em que o token em
`EncryptedSharedPreferences` já está ao alcance por vias mais
simples. Risco aceito e registrado; a alternativa simétrica (§7)
tem risco maior e permanente no Worker.

### 2.2 Conexão e desafio

1. O par abre o WebSocket em
   `wss://muse-bridge-relay.jonathas-js.workers.dev/?room=<room_id>`
   — sem token na URL, sem `device_id`. O fetch público roteia para
   o Durable Object `idFromName("room:" + room_id)` (prefixo novo,
   distinto de `watch:` e das salas legadas por token).
2. Ao aceitar o socket, o Worker gera um **desafio** de 32 bytes
   (`crypto.getRandomValues`), guarda-o na memória do objeto
   associado àquele socket (não persiste; hibernação antes do
   `hello` simplesmente mata a tentativa e o par reconecta), e
   envia `{"type":"challenge","nonce":"<base64url>"}`.
3. O par responde com o `hello` assinado (§2.3) como **primeiro
   frame**, em até 10 s. Antes do `hello` autenticado, o socket não
   pode pingar, não pode mandar blob, não ocupa papel nenhum e não
   recebe `peer-online`. Tetos da Fase A (tamanho/taxa) valem desde
   o primeiro frame.
4. O Worker verifica (§2.4) e só então aplica exatamente as regras
   atuais de unicidade (§2.5) e responde `hello-ok`. Desafio é de
   uso único: consumido na primeira tentativa, certa ou errada.

Limites anti-DoS na fase pré-autenticação: no máximo 4 sockets
pendentes (sem `hello` válido) por sala; o quinto é fechado com
1008 `too many pending`. Sem isso, quem conhecesse um `room_id`
poderia segurar sockets abertos à vontade — com o teto e o prazo
de 10 s, o custo para o Worker é um nonce e uma verificação ECDSA
por tentativa, e o par legítimo sempre consegue uma vaga em
segundos. (O Worker malicioso pode negar serviço de qualquer
forma; o teto protege contra terceiros.)

### 2.3 O `hello` assinado

```json
{"type":"hello","role":"phone","room":"<room_id>",
 "pub":"<spki base64url>","watch_id":"<uuid>",
 "sig":"<r||s base64url, 64 bytes>"}
```

Assinatura ECDSA P-256/SHA-256 sobre:

```
frame("muse-bridge-room-hello-v1", room_id, role, challenge_nonce,
      watch_id_ou_vazio)
```

Cada campo amarrado tem um motivo: domínio separa de qualquer outro
uso da chave; `room_id` impede replay da assinatura em outra sala;
`role` impede um `hello` de telefone capturado virar `hello` de
Muse (e vice-versa); o nonce do Worker dá frescor — assinatura
capturada não serve na próxima conexão; `watch_id` amarrado impede
trocar o identificador de presença no caminho (quem assina é o dono
do token de qualquer forma, mas a amarração custa zero e fecha a
classe inteira).

Blobs perdem o campo `device_id` por completo:
`{"type":"blob","data":"<base64>"}`. O roteamento já era pelo papel
do socket, nunca pelo campo (ARCHITECTURE.md); o campo só existia
para vazar o token mais uma vez por mensagem. O Worker passa a
recusar blob com `device_id` presente na sala nova — presença do
campo é cliente velho ou confuso, e falhar fechado com 1008
`legacy field` é melhor que aceitar em silêncio.

### 2.4 Verificação no Worker

Na ordem, falhando fechado com 1008 e motivo curto:

1. `room` da URL tem formato válido (43 chars base64url) e bate com
   a sala do objeto;
2. `pub` decodifica como SPKI P-256 canônico (91 bytes, prefixo
   conhecido — mesma exigência do E2E v3);
3. `base64url(SHA-256(frame("muse-bridge-room-id-v1", pub)))`
   é igual ao `room_id` — é aqui que o registro se auto-autentica;
4. `sig` verifica sobre a mensagem do §2.3 com o desafio **daquele
   socket**, ainda não consumido e dentro do prazo;
5. `role` ∈ {`muse`, `phone`}; `watch_id`, se presente, válido e
   só no papel `phone`.

Só depois disso o socket ganha attachment de papel e entra nas
regras de unicidade. Nenhum passo lê, guarda ou registra segredo:
o Worker manipula `room_id`, chave pública, desafio e assinatura —
tudo público por desenho. Log disso tudo, se um dia existir, não
vaza nada utilizável.

### 2.5 Unicidade e presença (inalteradas na semântica)

Depois do `hello` autenticado, valem as regras atuais da Fase A,
sem mudança: um `muse` por sala (segundo recusado, silencioso há
>60 s despejado), um `phone` por sala com newest-wins e guarda de
socket substituído, `peer-online`/`peer-offline`, ping/pong com
watchdog dos dois lados, tetos de frame/taxa. A diferença é quem
pode disparar essas regras: só quem prova posse do token. Hoje,
conhecer o token já era o requisito para entrar na sala — a Fase C
não afrouxa nem aperta a unicidade; ela tira o requisito de
**mostrar** o token para exercê-la.

Presença: `watch_id` continua não-segredo, continua no `hello` do
telefone (agora assinado), continua escrita na sala `watch:<id>`
pela rota interna protegida da Fase A, e `GET /presence/<watch_id>`
não muda. O watcher do Muse não muda. O que muda é a correlação
disponível ao Worker: antes `token ↔ watch_id`, agora
`room_id ↔ watch_id` — pseudônimo estável, sem o segredo atrás.

### 2.6 Revogação, expiração e salas antigas

- **Revogação:** gerar token novo no app deriva escalar, chave e
  `room_id` novos. A sala antiga fica órfã (sockets caem no
  stop+start do app; o objeto hiberna e some). O Worker nunca
  conheceu token nenhum dos dois. Nenhuma ação no Worker.
- **Expiração:** continua imposta pelo telefone (checker de 1 min +
  conferência por comando), exatamente como hoje. Um Muse com
  token expirado ainda consegue assinar o `hello` e entrar na sala
  — e continua sem conseguir comandar nada, porque o telefone
  corta. Dar ao Worker um papel na expiração exigiria ele confiar
  numa data declarada pelo telefone ou guardar estado por sala;
  nenhum dos dois compra segurança real aqui. Registrado como
  não-objetivo (§1).
- **Salas antigas (legado `device_id=<token>`):** não têm estado
  para migrar — sala legada é só sockets vivos num objeto nomeado
  pelo token; presença mora no objeto `watch:`, que não muda. Na
  transição (§4) as duas rotas coexistem em objetos diferentes; um
  par novo e um par velho com o mesmo token **não se encontram**
  (salas distintas), o que é o comportamento certo para a transição
  ser detectável em vez de silenciosa.

## 3. Análise de segurança

**Worker ativo tentando MITM.** Para comandar o telefone ele
precisaria completar o handshake E2E v3, que exige a `authKey`
derivada do token — ele nunca a vê. Para entrar na sala como par
externo, precisaria assinar o desafio — exige o escalar, que ele
nunca vê. Para injetar frames por dentro, ele sempre pôde e
continua podendo: blob injetado falha no GCM/HMAC e vira
`decrypt_failed` auditado; `peer-online` mentiroso não completa
canal nenhum, e o status honesto do app (P0-4) só diz "Conectado
ao Muse" com canal E2E pronto. Replay de `hello` capturado falha
no desafio fresco. O que resta ao Worker comprometido é exatamente
o não-objetivo declarado: metadados + negação de serviço. Comparado
ao estado atual — onde o mesmo comprometimento rende impersonação
completa em sessões futuras — é a diferença entre "o intermediário
pode desligar a ponte" e "o intermediário pode atravessar a ponte
se passando por você".

**Replay de desafio.** Nonce de 32 bytes por socket, uso único,
prazo de 10 s, mensagem amarrada a sala+papel+watch_id. Assinatura
capturada não reabre conexão, não troca de papel, não troca de
sala. O Worker gerar nonce repetido exigiria quebrar o RNG da
plataforma; mesmo assim, o replay só recolocaria o atacante na
sala — sem escalar, ele não assina o próximo desafio nem completa
E2E.

**Enumeração de salas.** `room_id` é hash de chave pública derivada
de segredo de 256 bits: enumerar salas é enumerar o espaço do
token. Não há oráculo útil: conectar numa sala inexistente cria um
objeto vazio e rende um desafio, igual a uma sala real sem pares —
o Worker não confirma existência de sala para quem não assina.
(Objeto vazio criado por sondagem é custo de DoS genérico da
plataforma, limitado pelos tetos pré-autenticação.)

**DoS por sala falsa / sockets pendentes.** Teto de 4 pendentes por
sala + prazo de 10 s + tetos de frame/taxa da Fase A desde o
primeiro frame. Verificação ECDSA é a operação mais cara do caminho
e acontece no máximo uma vez por socket pendente; um flood de
`hello` inválidos é limitado pelo teto de pendentes e pela taxa
por socket. Não há escrita em storage no caminho de autenticação
(sem registro), então não há amplificação de escrita.

**Atacante com `room_id` + chave pública** (ex.: vazamento de log
pós-Fase-C): consegue abrir socket, receber desafio e ser recusado;
consegue sondar se há par online pelo comportamento da sala?
Não diretamente — sem `hello` válido ele não recebe `peer-online`
nem presença (presença exige o `watch_id`, outro identificador).
Não deriva o token (HKDF + log discreto P-256), não assina, não
completa E2E, não entra em outra sala. O vazamento vira metadado,
não credencial — que é exatamente a propriedade que o desenho
compra.

**Comparação honesta com hoje.** Hoje: token no Worker ⇒
impersonação futura total; log de URL ⇒ idem; revogação resolve
depois do fato. Depois: Worker/logs/storage comprometidos ⇒
metadados + DoS; impersonação exige o token, que só existe no
telefone e na máquina do Muse. O preço: um desafio a mais por
conexão, derivação determinística nova nos dois pares (código
criptográfico novo, com vetores de teste compartilhados) e uma
transição com rota legada temporária (§4). O E2E, o pareamento e a
experiência do usuário não mudam.

## 4. Compatibilidade e migração

Quem existe durante a transição: app #194 (v2, sala por token),
app Fase B (v3, sala por token — o E2E mudou, a entrada na sala
não), clientes Python atuais e da Fase B (idem), e os pares novos
da Fase C (sala por `room_id` + desafio). A Fase C **não** muda o
E2E: par novo × par novo fala v3 como na Fase B.

Regra anti-downgrade, herdada do desenho da Fase B: **par novo
nunca envia o token.** Se o Worker não mandar desafio (Worker
velho, rota errada), o par novo fecha com erro claro em vez de cair
para `device_id=<token>` — fallback silencioso reexporia o token
justamente quando algo já está errado. Conforme a ADR-05 do plano
(flag day explícito, sem compatibilidade silenciosa), a sequência é:

1. **Worker dual-stack.** Deploy do Worker aceitando as duas rotas:
   `?room=<room_id>` com desafio (novo) e `?device_id=<token>`
   legado (atual, com os endurecimentos da Fase A). App #194, app
   Fase B e clientes atuais não percebem nada. Rollback: redeploy
   do Worker anterior; pares novos param de conectar com erro
   claro, pares legados seguem — nenhum dado se perde, porque sala
   não guarda estado.
2. **App + clientes novos.** Build do app com entrada por
   `room_id`/desafio (depois da Fase B provada, em build própria) e
   scripts Python atualizados no mesmo passo. A partir daqui, no
   uso normal, o token não sai mais dos pares. O app registra no
   Histórico o modo de entrada ("sala autenticada" × legado) para a
   transição ser visível, nunca silenciosa.
3. **Flag day declarado da rota legada.** Com o app novo instalado
   e provado no aparelho, deploy do Worker recusando
   `device_id` legado com fechamento 1008 `legacy room retired`
   (erro claro, ADR-05). App #194/Fase B e scripts antigos param de
   conectar até atualizar — é o flag day, anunciado antes, com o
   app novo já na mão do Jonathas. Rollback: redeploy dual-stack
   (passo 1); o custo do rollback é a rota legada voltar a existir
   para quem a usar — pares novos continuam sem expor token.

Não há re-pareamento em nenhum passo: o token é o mesmo, só muda o
que os pares mostram ao Worker. Revogar durante a transição
funciona nos dois mundos (token novo ⇒ sala legada nova e
`room_id` novo).

## 5. Custo e limites

Dentro do plano gratuito, com folga larga (base:
`docs/CUSTOS_E_LIMITES.md` — dois medidores de 100 mil/dia, uso
normal ≈4% do teto, margem 16–25×):

- **Requests HTTP:** nenhum a mais. O desafio viaja no WebSocket já
  aberto; a conexão continua sendo 1 request do Worker.
- **Mensagens do Durable Object (20:1):** +1 frame de desafio por
  conexão e um `hello` ~200 bytes maior. Mesmo com 100
  reconexões/dia, são ~5 requests equivalentes/dia — ruído diante
  dos ~3.920/dia atuais dominados pelo ping de presença.
- **Storage:** zero escrita nova. O desenho sem registro
  (auto-autenticado pelo hash) evita exatamente a escrita que um
  TOFU exigiria; presença continua como está.
- **CPU:** uma verificação ECDSA P-256 por `hello` (WebCrypto,
  sub-milissegundo) e uma assinatura por conexão em cada par.
  Nada disso é medido como request.

## 6. Plano de implementação e testes

Etapas, cada uma com prova antes da próxima subir:

1. **Vetores de teste compartilhados.** Arquivo de vetores com token
   falso rotulado → escalar, `pub` SPKI, `room_id`, mensagem de
   `hello` e assinatura válida/inválida. Kotlin, Python e Worker
   (harness) consomem os mesmos vetores; divergência de derivação
   entre lados é o defeito mais provável e o mais barato de pegar
   aqui.
2. **Worker dual-stack + harness.** Estender
   `test_worker_hardening.mjs`: desafio emitido, `hello` válido
   entra, assinatura errada/replay/papel trocado/sala trocada
   recusados, `pub` cujo hash não bate com a sala recusado, blob
   antes do `hello` recusado, teto de pendentes, prazo do desafio,
   unicidade muse/phone e presença inalteradas na sala nova, rota
   legada intacta no dual-stack e recusada após o flag day
   (flag de configuração no código, testada nos dois estados).
3. **Cliente Python.** Derivação + assinatura + entrada por
   `room_id`; testes de protocolo nos dois sentidos contra o
   harness do Worker e contra o app simulado (espelho dos testes
   F-03/F-04): conectar, reconectar, segundo muse recusado, phone
   substituído, presença.
4. **App (Kotlin).** Derivação (ponto público via `BigInteger`),
   assinatura JCA com conversão DER→`r‖s`, URL nova, `hello`
   assinado, blob sem `device_id`, erro claro sem desafio, registro
   do modo de entrada no Histórico/snapshot. Revisão hunk a hunk e
   vetores do passo 1 reproduzidos antes de subir, no padrão de
   sempre; primeira compilação na CI.
5. **Deploy dual-stack → build → prova no aparelho → flag day.**
   Testes de aparelho necessários, com critério escrito antes:
   conectar do zero e conferir "Conectado ao Muse" só com canal
   pronto; Reconectar manual; modo avião 10 s e retorno automático;
   presença online/offline em <2 min; revogar e re-parear (sala
   nova, watcher segue o `watch_id`); expiração de chave cortando
   comandos; app antigo (#194) ainda conectando no dual-stack e
   recebendo erro claro após o flag day; comando de arquivo e
   upload ao Drive de ponta a ponta na sala nova.

## 7. Alternativas descartadas

- **Token só no `hello`, fora da URL.** Tira o token do log de URL,
  mas o Worker continua recebendo o segredo a cada conexão.
  Resolve o vazamento por log, não o F-02. Insuficiente.
- **`device_id` cifrado para uma chave do Worker.** O Worker
  decifra para rotear; quem compromete o Worker tem a chave de
  decifração. Teatro criptográfico.
- **Sala aleatória separada do token, distribuída no pareamento.**
  Funciona, mas cria um segundo segredo para gerar, mostrar,
  colar, guardar e revogar em sincronia com o token — e quem tem o
  ID da sala + observa o `hello` atual ainda precisaria de
  autenticação separada. A derivação determinística obtém o mesmo
  sem UX nova nem estado novo.
- **Verificador simétrico (HKDF do token) enviado ao Worker.**
  O Worker guarda/confere `HMAC(verificador, desafio)`. Impede o
  MITM E2E (domínio separado da `authKey`), e é mais simples de
  implementar. Descartado como desenho principal porque o
  verificador, uma vez visto pelo Worker, vira credencial de
  entrada na sala reutilizável de fora (ocupar slot, disparar
  evicções, sondar) e qualquer log dele é credencial — recria, um
  andar abaixo, o problema que estamos fechando. Fica registrado
  como plano B se a derivação assimétrica se mostrar inviável no
  app.
- **Ed25519 determinístico.** Criptograficamente equivalente e até
  mais simples, mas o JCA do Android só expõe Ed25519 da API 33 em
  diante (`minSdk` 26) e não há BouncyCastle no app; adicionar
  dependência criptográfica nova por isto não se justifica quando
  P-256 já é a curva do E2E e o WebCrypto verifica nativamente.
- **PAKE / OPAQUE.** Resolveria até o vazamento de verificador, ao
  custo de protocolo e implementação muito maiores, sem biblioteca
  pronta nos três lados. Desproporcional para um relay de um dono
  só, onde o desenho assimétrico já tira o segredo do Worker.

## 8. Prova de conceito (simulação, fora do repo)

Script descartável em `/tmp/f02-poc/` (não é código de produção),
com token falso rotulado, executado em 2026-12-13:

- **Python** (`cryptography`, o mesmo caminho do cliente): derivou
  escalar e `room_id` por HKDF, calculou o ponto público por
  multiplicação manual P-256 (o que o Kotlin fará com `BigInteger`)
  e conferiu igualdade com o ponto do `cryptography`; assinou o
  desafio falso. Saída: derivação determinística confere,
  `room_id` não contém o token.
- **Node/WebCrypto** (o caminho do Worker): importou o SPKI,
  verificou a assinatura legítima (`true`) e recusou a mesma
  assinatura com um byte do desafio trocado (`false`) — replay
  barrado pelo frescor, como desenhado.

O que a PoC prova: as três implementações necessárias (derivação
determinística, ponto manual, verificação WebCrypto) existem sem
dependência nova e concordam entre si. O que ela não prova: nada
sobre o app compilado, o Worker deployado ou o aparelho — isso é o
plano do §6.

## 9. Riscos residuais e recomendação

Residuais, assumidos: metadados e correlação no Worker; negação de
serviço pelo transporte; multiplicação escalar não-constante no
app (§2.1); token continua sendo raiz única nos dois pares;
expiração imposta só pelo telefone. Nenhum deles é pior que o
estado atual, e o principal (impersonação futura pelo
intermediário) fecha.

**Recomendação:** depois que a Fase B for provada no aparelho,
implementar a Fase C na ordem do §6 — vetores, Worker dual-stack
com harness, cliente, app em build própria, prova no aparelho e
só então o flag day da rota legada. Não combinar com a build da
Fase B: são duas mudanças de protocolo em camadas diferentes
(E2E × entrada na sala) e prová-las juntas misturaria a atribuição
de qualquer regressão.
