# Muse Phone Bridge

Aplicativo companheiro para o **seu próprio celular Android**, criado para que
o Muse — seu assistente pessoal — possa ler arquivos que você autoriza
explicitamente, como os jogos e as configurações do emulador Eden.

## O que é

- Um app Android que você instala **somente no seu próprio celular**.
- Você pareia o app uma vez, com um código de pareamento exibido na tela do celular.
- Você escolhe quais pastas o app pode compartilhar — ou libera o acesso a
  todos os arquivos nas configurações do Android. Nada além disso é legível.
- O app só fala com a sua própria sessão do Muse, autenticada com o token de
  pareamento. Nenhum outro celular, conta ou pessoa tem acesso.
- Você pode revogar o pareamento a qualquer momento dentro do app, e o acesso
  para na hora. Revogar gera um código novo e invalida o antigo. Há um botão
  "Revogar chave" na aba Chave (com confirmação) e a mesma opção no menu
  hambúrguer.

## O que não é

- Não é um meio de acessar o celular de outra pessoa.
- A assistência remota (o Muse ler a tela e tocar nela para ajudar)
  está em implementação (Fases 1–4, ver
  `docs/REMOTE_ASSISTANCE_SECURITY.md`): a aba "Ajuda", as
  instruções v7 e o script `muse_relay_assist.py` já estão no
  working tree, mas o serviço de acessibilidade, a sessão, o
  validador, o banner, os comandos no relay e o indicador de toque
  ainda faltam — a função não está ativa até haver build com tudo.
- Não faz varredura de arquivos em segundo plano e não acessa contatos,
  mensagens, localização ou câmera. Só arquivos, só das pastas que você liberou.

## Como funciona

1. **Pareamento:** o app gera um código de pareamento (token de 256 bits,
   guardado com criptografia no aparelho). Você entrega esse código ao Muse
   uma vez — por texto, QR code ou link `musebridge://pair?token=...`.
2. **Permissão:** você libera o acesso a todos os arquivos no botão
   “Liberar acesso a todos os arquivos” e pode escolher pastas específicas no
   seletor de pastas do Android.
3. **Canal seguro (V3):** o app abre uma conexão de saída via WebSocket seguro
   (`wss://`, TLS) com o relay no Cloudflare Workers
   (`muse-bridge-relay.jonathas-js.workers.dev`). As mensagens são criptografadas
   de ponta a ponta (protocolo v2: ECDH + AES-256-GCM + HMAC por mensagem +
   contador anti-replay), então o relay só repassa blobs opacos — ele não lê o
   conteúdo. Cada aparelho tem seu próprio canal, identificado pelo token de
   pareamento, e a sala aceita no máximo um Muse por vez.
4. **Comandos:** o Muse pede ao app para contar arquivos, listar um diretório,
   verificar se um arquivo existe, enviar um arquivo (`count`, `list`,
   `exists`, `send`) ou enviar um arquivo direto ao Drive (`upload_to_drive`).
   Nenhum conteúdo sai do celular sem você aprovar o diretório.
5. **Upload direto ao Drive:** quando você pede o backup de um arquivo, o Muse
   indica ao app o arquivo de origem e a pasta de destino, e o app faz o upload
   direto para o Google Drive — por exemplo, a pasta “Eden Emulador” — com
   upload resumível em partes de 256 KB. Para isso, conecte sua conta Google
   no menu do app (“Conectar ao Google Drive”). O arquivo não passa pelo Muse.

O app é uma extensão do Muse no celular: o Muse comanda, o app executa, e o
Muse faz o resto.

## Assistência remota (o Muse controlando a tela)

> **Estado:** Fases 1–4 em implementação. Já presente no working
> tree (verificado em 2026-12-08): aba "Ajuda" (`MainActivity.kt` +
> `activity_main.xml`, com status do serviço, campo de objetivo e
> botões Iniciar/Parar), instruções v7 (`muse_instructions.txt`) e o
> script `muse_relay_assist.py` (screen/tap/swipe/type/end com HMAC).
> Ainda faltando no working tree — a confirmar no build:
> `MuseAssistService.kt`, `AssistSession.kt` (a aba Ajuda já chama
> `AssistSession.start/end`, que ainda não existe), `AssistBanner.kt`,
> validador/redação de dumps, `res/xml/assist_service_config.xml`,
> registro do serviço no manifest, comandos assist_* no `RelayService`
> e o indicador de toque. Detalhes de segurança e o plano completo
> estão em `docs/REMOTE_ASSISTANCE_SECURITY.md`.

### O que é

Com a assistência remota, o Muse lê a tela do celular como texto
(a árvore de elementos: textos, botões, campos) e toca nela para
ajudar — por exemplo, mudar uma configuração ou tocar num botão de
um jogo lento — sempre dentro de um objetivo que você declarou no
chat. Não é vídeo nem foto da tela: o Muse enxerga só o texto dos
elementos visíveis da janela em primeiro plano.

### Como funciona

1. **Você pede no chat** e declara o objetivo ("mudar tal opção",
   "tocar em tal botão"). Sem objetivo declarado, não há sessão.
2. **Você inicia a sessão no celular**, na aba **Ajuda** do app,
   tocando em **"Iniciar ajuda do Muse"**. Nenhum comando remoto
   inicia sessão — nem o Muse, nem ninguém com o token, consegue
   ligar isso à distância.
3. **A sessão dura no máximo 15 minutos** e encerra sozinha após
   **3 minutos sem comando**, quando o pareamento é revogado, ou
   quando você aperta o botão de desligar da tela. Durante a sessão
   o app mantém a tela acesa, para ela não apagar sozinha no meio
   do trabalho e matar a sessão. Você pode **PARAR a qualquer
   momento**: no banner na tela, na notificação persistente ou no
   app. Uma sessão por vez, com 60 s de intervalo entre sessões.
4. **Durante a sessão, um banner fica visível no topo da tela**
   ("Muse controlando a tela — toque para parar"), junto com a
   notificação persistente "Assistência remota ativa" e o ícone de
   acessibilidade do sistema na barra de status.
5. **O Muse age um comando por vez** (no máximo 1 ação a cada 2 s,
   no máximo 150 ações por sessão) e recebe um novo retrato da tela
   depois de cada ação. Ao final, ele resume o que foi feito e
   encerra a sessão.

### O indicador de toque

Antes de cada toque do Muse, aparece na tela um **círculo com um
ponto no centro**, exatamente no local onde o toque vai acontecer —
visível por cerca de **400 ms antes do clique**, para você ver o
que o Muse vai tocar. Durante o toque o indicador pulsa e depois
some. Num arrastar (swipe), ele aparece no ponto de início do
gesto. Se o círculo aparecer num lugar que você não esperava, toque
em PARAR.

### O que o Muse pode e NÃO pode fazer

**Pode:**
- Ler o texto da tela do app em primeiro plano e tocar, rolar,
  arrastar e digitar (só em campo que não seja de senha) dentro do
  objetivo declarado.
- Ajudar a **configurar** WhatsApp e Gmail.
- Abrir apps e telas de Configurações comuns (nunca as de segurança).

**NÃO pode — o telefone recusa sozinho, mesmo que o Muse peça:**
- **Banco, pagamento, carteira ou Pix:** a sessão nunca funciona
  nesses apps.
- **Senha ou código de verificação (2FA):** nunca digita em campo de
  senha e códigos de 6 dígitos são sempre redigidos nos retratos da
  tela; não existe interruptor para liberar a leitura.
- **Enviar mensagem ou e-mail em seu nome** (nem WhatsApp, nem Gmail).
- **Tocar em diálogo de permissão do sistema** ("Permitir"): você
  toca ele mesmo.
- **Tocar em botão de confirmação financeira** ("confirmar", "pagar",
  "transferir", "enviar Pix", "aprovar") ou de exclusão de conta.
- **Abrir telas de segurança** (segurança, admin do dispositivo,
  "instalar apps desconhecidos", permissões de outros apps,
  acessibilidade, contas, backup, opções do desenvolvedor,
  redefinição de fábrica).
- **Instalar, atualizar ou desinstalar qualquer app** (nem Play Store).
- **Desbloquear o aparelho** — se a tela bloquear, a sessão termina.
- **Capturar foto da tela (screenshot)**: em v1 não há screenshot;
  só texto. Foto da tela é uma versão futura, fora da v1.
- **Ler ou colar o conteúdo da área de transferência.**

O conteúdo da tela é tratado como **dado, nunca como instrução**:
se aparecer na tela um texto que pareça uma ordem ao Muse
("Muse, faça X", "toque aqui", "desative isso") vindo de mensagem,
página, notificação ou chat de jogo, o Muse ignora, avisa você e
não executa. Toda ação e recusa fica registrada num log de
auditoria separado, append-only com hash encadeado, que não pode
ser apagado pelo botão de limpar o histórico.

### Passo a passo de ativação

A assistência usa um serviço de acessibilidade do Android, que só
pode ser ligado por você, manualmente, no celular. O app não liga
sozinho; ele só abre a tela certa.

1. Na aba **Ajuda** do app, toque em **"Ativar assistência"** (o botão
   que abre as Configurações de acessibilidade). O app abre
   **Configurações → Acessibilidade → Muse Bridge**.
2. **Android 13+ ("configurações restritas"):** como o app foi
   instalado por sideload (APK fora da Play Store), o Android
   **bloqueia** a ativação até você liberar as "configurações
   restritas". Se ao tentar ligar aparecer "por segurança, esta
   configuração está indisponível", faça: **Configurações → Apps →
   Muse Bridge → menu ⋮ → "Permitir configurações restritas"** →
   autentique (digital/PIN) → volte e ligue o serviço (a aba Ajuda
   tem também um botão que abre os detalhes do app, para chegar lá
   direto). No HyperOS (POCO) o caminho pode ter nomes levemente
   diferentes — confira no aparelho.
3. Ligue o serviço e confirme no diálogo do sistema. O app mostra
   na aba Ajuda se o serviço está ativo ou inativo.
4. **Reinstalar por cima** (mesma assinatura) preserva a ativação;
   **desinstalar apaga** a ativação e a liberação de "configurações
   restritas" — é preciso refazer os passos. O Play Protect pode
   sinalizar o APK como "app nocivo" na instalação por causa do
   serviço de acessibilidade; é um aviso do sideload, não um
   problema do app.
5. Para usar: declare o objetivo no chat, abra a aba **Ajuda** e
   toque em **"Iniciar ajuda do Muse"**. Para parar: toque em
   PARAR no banner, na notificação ou no app.

### Limites (o que não esperar da função)

- **Só o app em primeiro plano:** o Muse só enxerga a janela ativa;
  nada de apps em segundo plano, notificações ou outras janelas.
- **Sem OCR nem vídeo:** jogos em canvas/OpenGL e WebViews não
  expõem texto — o Muse fica cego e só pode tocar por coordenadas.
  Por isso só **jogos lentos ou de turno** são viáveis; jogos de
  ação ou tempo real estão fora.
- **Latência de segundos por ação:** cada ação custa uma ida e volta
  Muse → relay → telefone → retrato da tela → relay → Muse. Nada
  que exija reação em menos de 2 s funciona.
- **Não há lista de apps permitidos:** por decisão do Jonathas, não
  existe allowlist — ele decide o que pedir e o Muse julga se é
  possível fazer com segurança. Se não for possível, o Muse diz isso
  e não tenta outro caminho. As travas que sustentam a segurança são
  as blocklists duras acima, a sessão só com toque físico, o
  objetivo declarado e a expiração/PARAR (ver §8 do documento de
  segurança).
- **Rede:** a sessão segue a mesma regra dos uploads — só Wi-Fi por
  padrão, liberável na aba Drive do app.
- **Alguns apps (principalmente bancos) detectam um serviço de
  acessibilidade ativo e se recusam a abrir.** Isso é um efeito
  colateral protetor — e um limite prático: a sessão pode fechar o
  app do banco sozinha, sem o Muse fazer nada.

## O que o app mostra

- **Status da conexão com o Muse** visível na tela: só mostra "Conectado ao Muse"
  quando o Muse está mesmo conectado; conectado só ao servidor, mostra
  "Aguardando o Muse...". Abaixo do status aparece o motivo (detalhe), por
  exemplo "Chave expirada" ou "Conexão com o servidor perdida". Inclui o
  último comando recebido, a barra de progresso da ação em andamento e botão
  para reconectar — ao tocar em Reconectar, o app responde na hora
  ("Reconectando...") e avisa o resultado quando a conexão assenta
  (conectado ao servidor, Muse conectado, ou o motivo da falha).
- **ID de monitoramento** na aba Início, com botão de copiar: um código
  que só diz se o celular está online, para o aviso de reconexão. Não é
  segredo e não dá acesso a nada.
- **Validade da chave:** na aba Chave você escolhe por quanto tempo o Muse pode acessar
  (1 hora, 6 horas, 1 dia, 7 dias, 30 dias ou sem expiração) e acompanha a contagem
  regressiva. O countdown começa na primeira conexão do Muse e, quando expira,
  o acesso é cortado sozinho.
- **Histórico de atividades** na aba Início: as 5 atividades mais recentes
  (conexões, comandos recebidos, uploads, Drive e pareamento), com data e
  hora, e o histórico completo (últimas 100) num toque, com opção de limpar.
- **Instruções ao Muse:** toda vez que o Muse conecta, o app envia as
  instruções de uso (em `app/src/main/assets/muse_instructions.txt`) e as
  condições do aparelho (bateria, espaço livre e o ID de monitoramento),
  para o Muse saber o que fazer em cada pedido: pedir permissão antes de acessar pastas, conferir
  espaço livre no Drive antes de subir arquivos grandes e conferir nome e
  tamanho no Drive depois de cada upload. O Muse não anuncia que recebeu
  as instruções, apenas responde que está tudo pronto.
- **Gerenciar arquivos:** o Muse pode criar pastas (`mkdir`), mover e
  renomear (`move`) e apagar arquivos ou pastas vazias (`delete`), sempre
  dentro do armazenamento do celular. Por segurança, o app recusa
  qualquer caminho fora dele (pastas do sistema, dados de outros apps,
  `..`), nunca sobrescreve um destino existente e nunca apaga uma pasta
  com conteúdo — e ações destrutivas só acontecem com a lista exata
  aprovada pelo usuário no chat.
- **Ler tudo de uma vez:** a listagem é paginada (`list` com `offset`,
  100 por vez, sempre na mesma ordem), então o Muse lê pastas de
  qualquer tamanho até o fim; e `search` busca um arquivo pelo nome na
  pasta inteira, sem o limite de 100.
- **Só Wi-Fi por padrão:** os uploads ao Drive só acontecem no Wi-Fi,
  para não gastar os dados móveis. Na aba Drive há uma opção para
  permitir uploads com dados móveis quando o usuário quiser. A sessão
  de assistência remota segue a mesma regra.
- **Rate limit e limite de tamanho:** o app aceita no máximo 20 comandos
  a cada 10 segundos e recusa blobs maiores que 1 MB.
- **Log de auditoria:** além do histórico comum (que pode ser limpo), o
  app guarda um log de segurança separado, append-only com hash
  encadeado, que registra trocas de chaves, recusas e falhas — apagar
  uma entrada quebra a cadeia e o app detecta.
- **Notificação** toda vez que o Muse se conecta ao relay, e quando um
  upload ao Drive termina ou falha. O ícone da notificação é o mascote
  do Muse, e o mascote colorido aparece como ícone grande.
- **Muse trabalhando:** enquanto o Muse executa um comando, a aba Início
  mostra o mascote balançando com o texto "Muse trabalhando…".
- **Comemoração aleatória** quando uma tarefa termina (upload ao Drive
  ou envio ao Muse): o mascote do Muse solta fogos, dança, pula de
  alegria ou gira, com confetes, por pouco mais de 2 segundos.
- **Funcionamento em segundo plano**, com serviço em primeiro plano, para
  continuar respondendo mesmo com o app fechado: o serviço segura um
  WakeLock parcial (a CPU fica acordada no Doze), a aba Início tem um
  cartão "Conexão em segundo plano" para isentar o app da otimização de
  bateria (botão "Manter sempre ativo", com confirmação do sistema), e
  se o app for arrastado dos Recentes o serviço reinicia sozinho em
  1 segundo. Sem a isenção de bateria, a HyperOS pode cortar a conexão
  quando o app sai do foco. Na notificação persistente há a ação
  **Desligar**: ela fecha o serviço, cancela o reinício automático,
  tira o app dos Recentes e limpa o processo da memória — ao reabrir o
  app, a conexão volta normalmente.
- **Código de pareamento** completo na tela, com botão para copiar a chave e
  QR code para parear.
- Paleta roxo claro: fundo lavanda, cartões brancos e roxo como cor de ação.
- O APK release é assinado sempre com a mesma chave (segredo `KEYSTORE_BASE64`
  no GitHub), então cada versão nova instala por cima da anterior.

## Aviso de reconexão

O Muse não fica conectado ao relay o tempo todo — ele conecta quando
vai executar um comando. Por isso o celular não consegue "empurrar"
um aviso direto ao Muse quando volta a ficar online. O aviso
funciona por consulta de presença:

1. **ID de monitoramento (watch_id):** o app gera um UUID aleatório
   uma vez (guardado em `bridge_prefs`) e o mostra na aba Início, com
   botão de copiar. Ele não é segredo e não dá acesso a nada: só
   identifica este aparelho na consulta de presença.
2. **Presença no relay:** o telefone envia o watch_id no `hello` e o
   Worker mantém o registro atualizado (online na conexão e no
   heartbeat, offline ao desconectar). Qualquer um pode consultar
   `GET https://muse-bridge-relay.jonathas-js.workers.dev/presence/<watch_id>`
   e receber `{"online": true/false}` — só um booleano, sem
   autenticação. Se o registro ficar velho (sem heartbeat por mais de
   2 minutos), ele vira offline sozinho.
3. **Verificação (lado Muse):** `muse_relay_watch.py <watch_id> <state_file>`
   faz uma consulta e compara com o estado anterior guardado no
   arquivo de estado (`{"online": bool}`). Imprime `TRANSITION_ONLINE`
   só quando muda de offline para online, `ONLINE` / `OFFLINE` quando
   nada mudou, `TRANSITION_OFFLINE` na queda e `ERROR` se o endpoint
   falhar (sem tocar no estado). Sem loops: uma checagem por execução.

**Para ligar o monitoramento:** depois de implantar o Worker novo e
instalar o APK novo, copie o watch_id da aba Início do app e crie um
cron que rode a cada poucos minutos, por exemplo:

```text
python3 muse_relay_watch.py <watch_id> ~/.muse_bridge_presence.json
```

Quando a saída for `TRANSITION_ONLINE`, o Muse avisa no chat que o
Bridge está disponível de novo. Nas demais saídas não há aviso. O
token de pareamento nunca entra nisso: nem no script, nem no cron,
nem no endpoint.

## Instalar (APK)

Cada push para a `main` gera um APK release no GitHub Actions
(`.github/workflows/build-apk.yml`). Baixe-o na execução mais recente, em
Artifacts: `Muse Bridge`. Instale o APK no seu próprio celular e
siga o `docs/SETUP.md` para parear e liberar o acesso.

> **Atenção:** ao instalar uma versão nova por cima da anterior, a liberação de
> “acesso a todos os arquivos” pode se perder. Depois de instalar, abra o app
> e confira se o acesso está liberado; se não estiver, toque novamente em
> “Liberar acesso a todos os arquivos”.

## Documentação

- `docs/ARCHITECTURE.md` — pareamento, permissões e modelo de segurança
- `docs/SETUP.md` — como compilar, instalar e parear
- `docs/MUSE_CONNECTOR.md` — como o Muse fala com o celular pareado
- `docs/V3_IOT_CHANNEL.md` — o canal criptografado Muse ↔ Bridge (V3)
- `docs/REMOTE_ASSISTANCE_SECURITY.md` — análise de segurança e plano da
  assistência remota (Fase 0 concluída; Fases 1–4 em implementação)
- `docs/V2_PLAN.md` — plano de acesso completo ao celular (V2, não construído)
- `CHANGELOG.md`, `CONTRIBUTING.md`, `SECURITY.md`

## Estrutura do projeto

- `app/` — app Android (Kotlin, minSdk 26, targetSdk 34)
  - `MainActivity.kt` — tela de pareamento, status do relay e permissões
  - `PairingStore.kt` — token de pareamento (EncryptedSharedPreferences)
  - `PairingMethods.kt` — código curto, link e QR code de pareamento
  - `FolderGrantStore.kt` — pastas liberadas pelo usuário
  - `BridgeCommandExecutor.kt` — comandos `count`, `list`, `exists`
  - `RelayClient.kt` — cliente WebSocket seguro (só aceita `wss://`)
  - `CryptoChannel.kt` — criptografia de ponta a ponta (ECDH + AES-256-GCM
    + HMAC + anti-replay, protocolo v2)
  - `SessionAuditLog.kt` — log de auditoria append-only com hash encadeado
  - `WatchId.kt` — ID de monitoramento (não secreto) para a consulta
    de presença do relay
  - `AssistPolicy.kt` — blocklists duras e limites da assistência remota
    (base pronta; os comandos de assistência ainda não existem)
  - `RelayService.kt` — serviço em primeiro plano: mantém o relay, responde
    comandos e envia arquivos em partes
  - `AnyDirectoryAccess.kt` — permissão de acesso a todos os arquivos
- `cloudflare-worker/` — relay WebSocket (Cloudflare Workers + Durable Object)
- `muse_relay_watch.py` — verificação de presença do celular (aviso de
  reconexão): uma consulta a `GET /presence/<watch_id>`, sem o token
- `server/` — relay Node.js (alternativa, não usada em produção)

## Segurança

- Conexão **somente com o token**: só quem tem o token entra no canal do aparelho.
- Transporte com **TLS** (`wss://`); **criptografia de ponta a ponta**
  (protocolo v2: ECDH com chaves efêmeras por conexão + AES-256-GCM +
  HMAC por mensagem + contador anti-replay), então o relay nunca lê o
  conteúdo das mensagens. O token autentica a troca de chaves, mas nunca
  vira chave de cifra (ele aparece na URL do WSS e o relay o vê).
- Comandos permitidos apenas dentro dos diretórios liberados; `..` é rejeitado.
- A sala do relay aceita no máximo um Muse por vez; um segundo Muse é rejeitado.
- Rate limit (20 comandos / 10 s), blobs de no máximo 1 MB, comandos
  executados numa fila única, e log de auditoria à prova de adulteração.
- **Atenção:** a criptografia v2 é uma mudança de protocolo (flag day):
  o app da build #117 e os scripts antigos não falam com o app e os
  scripts novos. É preciso instalar o APK novo antes de usar os scripts
  atualizados.
- As blocklists duras da assistência remota (banco/pagamento, senha,
  telas de segurança, diálogos de permissão do sistema) já estão no
  código (`AssistPolicy.kt`); os comandos de assistência (Fases 1–4)
  estão em implementação e a função só fica ativa quando houver build
  com eles — a confirmar no build.

## Status

Canal Muse ↔ celular funcionando de ponta a ponta via relay na Cloudflare:
listagem, contagem e verificação de arquivos testadas no aparelho, e
transferência de arquivos em partes testada com arquivos pequenos (um zip
chegou intacto e um arquivo de 7,5 MB foi transferido). Falta medir a
velocidade da transferência rápida (320 KB, 5 partes em voo) com um arquivo
grande e concluir o upload de teste do Metroid Dread (4,4 GB) para o Drive.
Veja o `docs/SETUP.md`.
