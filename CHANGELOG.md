# Changelog

## Não lançado — pílula PARAR dinâmica (2026-12-24)

- Pedido do Jonathas com print da Shopee: "Esse botão parar
  tem que ser dinâmico e não estático. Pois aqui por exemplo,
  ele atrapalha" — fixa no canto inferior direito, cobria a
  aba Eu do app alvo e bloqueava o toque nela (inclusive o
  do Muse).
- Arrastável para qualquer borda: gruda na mais próxima ao
  soltar, posição lembrada na sessão; arrasto não para a
  sessão, toque curto continua parando em um toque.
- Ociosa (~4 s) encolhe para "■" translúcida ancorada na
  borda e volta ao toque/arrasto; alvo mínimo de 48dp mesmo
  encolhida (segurança).
- Desvio temporário: se o Muse vai tocar perto dela
  (tap/swipe/fallback do launcher), ela sai da frente antes
  do gesto e volta sozinha à posição escolhida.
  Geometria pura em `StopPillPolicy`.
- Prova: `test_stop_pill.py` 26/26, suíte completa verde.
  Só o aparelho prova arrasto/desvio na Shopee.

## Não lançado — tempo de resposta mais rápido (2026-12-24)

- Pedido do Jonathas: "o tempo de resposta tem que ser mais
  rápido". Medido antes em sala descartável: relay RTT p50
  139 ms (rede não é o gargalo); o custo era espera artificial
  — cliente espaçava ações em 2,1 s (4 ações = 6,3 s).
- Ritmo de ação 2 s → 600 ms no app e 0,65 s no cliente
  (4 ações = 1,95 s medido). Anti-spam mantido: teto de 150
  ações/sessão, teto de comunicação e 20 comandos/10 s.
- Reenvio do assist-start 10 s → 3 s, ticker de espera
  2 s → 500 ms com primeiro ciclo imediato ao conectar.
- Dump de tela sem nós vazios inertes (não ocupam o teto de
  nós/bytes nem empurram conteúdo útil para fora).
- Presença do Worker estrangulada: escrita só em mudança de
  estado (conectar/desconectar/assist) ou 1/min; validade do
  registro 120 s → 180 s. Sinal de sessão continua imediato.
- Watcher poll padrão 5 s → 2 s. Limite honesto: o hook da
  plataforma que acorda o chat consulta ~10 s fora do repo;
  esse piso só cai com o serviço sempre ligado (adiado).
- Timestamps ponta a ponta: pedido/sinal/Muse/ack/feedback
  na linha do tempo e no Histórico ("Latência: pedido→ack
  Xs"), `requested_at_ms` no assist-start e `[latencia]` por
  comando no cliente, para medir p50 real.
- Prova: `test_latency.py` 23/23, hardening 79/79 (seção
  presença estrangulada), suíte completa verde. Só o aparelho
  prova o p50 real pedido→ack.

## Não lançado — toque na barra inferior do app alvo (2026-12-24)

- Sintoma real na Shopee (#247): dump da HomeActivity até
  y=2545 numa tela física 1280x2772; `tap 1150 2620`/`2650`
  (aba "Eu", na barra inferior) voltava
  `action_blocked/out_of_bounds` e `tap 1150 2500` acertava o
  produto acima da barra.
- Causa raiz: `screenSize()` usava `resources.displayMetrics`
  do serviço de acessibilidade, que devolve a área útil SEM
  as system bars — menor que a tela física, excluindo a barra
  inferior do app alvo do limite de coordenadas.
- Correção: `TapBoundsPolicy` — limites = tela física menos os
  insets das barras do sistema (status bar e barra de
  navegação/gestos), via `maximumWindowMetrics` (API 30+) ou
  `getRealMetrics` + dimensões do sistema. Barra inferior do
  app alcançável; toque nas system bars continua recusado.
  Vale para tap, swipe e checagem de nó visível.
- Prova: `test_tap_bounds.py` 24/24 (aba "Eu" aceita, system
  bars e fora-da-tela recusados), suíte completa verde. Só o
  aparelho prova o toque real na barra da Shopee.

## Não lançado — ícone da nav bar acompanhando o círculo (2026-12-23)

- Sintoma no aparelho (#246, print do Jonathas: "Os ícones não
  estão acompanhando"): na aba Arquivos o círculo deslizou mas
  dentro dele aparecia só um traço branco cortado.
- Causa raiz: `clipToPadding` (ligado por padrão) do layout da
  aba cortava o ícone elevado na linha do `paddingTop` (34dp);
  o ícone subia para o centro do círculo (30dp) mas só a faixa
  abaixo de 34dp era desenhada.
- Correção: `clipToPadding`/`clipChildren` desligados nas 5
  abas e nos contêineres da barra; geometria nova
  `iconCenterX/Y` — em repouso o ícone ativo fica exatamente
  no centro do círculo (inteiro, 24dp dentro dos 48dp) e
  durante o deslize ele acompanha o círculo também na
  horizontal, com o antigo descendo ao mesmo tempo.
- Prova: `test_nav_bar.py` 45/45 (centro do ícone = centro do
  círculo em repouso e convergência no meio do deslize),
  suíte completa verde. Só o aparelho prova o visual.

## Não lançado — barra de navegação animada (2026-12-23)

- Pedido do Jonathas com referência visual: barra escura
  arredondada, item ativo em círculo elevado que desliza com
  animação, recorte/curva (notch) na barra acompanhando o
  círculo, ícones inativos em cinza claro.
- Adaptada às 5 abas (Início/Chave/Arquivos/Drive/Ajuda) e à
  paleta: círculo roxo #7E57C2 com ícone branco; barra em roxo
  bem escuro #241A33 (o preto da referência, sem sair da
  paleta lavanda/roxo). Círculo de 48dp para o notch caber
  entre vizinhos com 5 itens.
- Desenho em `AnimatedNavBarView` (Path + círculo por quadro,
  leve); geometria pura em `NavBarGeometry` (posição contínua,
  centro, notch limitado às bordas, elevação do ícone,
  interpolação de cor). Botões continuam views reais por cima:
  toque em altura total, contentDescription, estado
  selecionado, rótulo mantido. Animação de 350ms cancelável;
  ícone ativo sobe para o círculo clareando cinza→branco.
- Prova: `test_nav_bar.py` 37/37, suíte completa verde. Só o
  aparelho prova o visual (deslize, notch, contraste).

## Não lançado — abrir app por nome/pacote (2026-12-23)

- Sintoma: `open com.shopee.br` retornou
  `action_blocked/no_launch_intent` com a Shopee instalada;
  Jonathas corrigiu que o Muse deve procurar o app no celular,
  abrir e mexer na tela, não guiar ele a abrir.
- Causa raiz: visibilidade de pacotes do Android 11+ — sem
  `<queries>` MAIN/LAUNCHER no manifest, o sistema escondia os
  apps lançáveis e `getLaunchIntentForPackage` devolvia null.
- Correção: query MAIN/LAUNCHER no manifest; resolução por nome
  amigável ou pacote (`AppLaunchPolicy`: pacote exato > rótulo
  exato > prefixo > contém; empate = ambíguo, pergunta em vez
  de chutar); lançamento pelo componente exato; confirmação do
  app em primeiro plano; fallback automático pelo launcher
  (HOME, ícone pelo rótulo, toque com indicador); pacote
  resolvido bloqueado continua recusado; falha final com
  mensagem amigável falada no celular, nunca silêncio. Cliente:
  `open Shopee` / `open Mercado Livre` (nome composto).
- Prova: `test_app_launch.py` 22/22, suíte completa verde,
  hardening 76/76. Só o aparelho prova abrir a Shopee de verdade.

## Não lançado — aviso "envie a chave nova" (2026-12-23)

- Pedido do Jonathas: "Não tem como avisar que e necessário o
  envio da chave para entrar na sala?" A chave tinha mudado, o
  Muse tentava a antiga (sala errada) e as sessões falhavam
  em silêncio enquanto ele aguardava.
- Revogar/trocar a chave mostra na hora "Chave nova gerada —
  envie esta chave para o Muse no chat para ele conseguir
  conectar", com Copiar/Compartilhar (só por toque explícito;
  valor nunca em log/notificação).
- Sessão aguardando Muse sem ack há 30 s+: dica na aba Ajuda
  com atalho para copiar a chave atual, e o aviso de espera
  (linha do tempo + notificação) carrega a mesma dica, sem o
  valor da chave. Some no ack/fim da sessão.
- Aba Chave explica permanentemente que cada troca exige
  reenviar a chave nova no chat; botão compartilhar novo.
- Prova: `test_key_notice.py` 26/26, suíte completa verde.

## Não lançado — celular flapando durante o handshake (2026-12-23)

- Sintoma: 3 solicitações seguidas sem atendimento, toda conexão
  do Muse falhando com "phone saiu da sala durante o handshake"
  logo após o deploy newest-wins. Presença provou o celular
  flapando (online → offline ~90 s → online), não morto: o app
  estava fora da sala (reconectando/suspenso) no instante em que
  o Muse entrava. Reproduzido em sala descartável: celular
  estável 20/20 OK; celular flapando + fantasma 11/20, com o
  erro exato em 8.
- Causa: o Worker responde peer-offline ao blob sem par, e o
  cliente tratava o primeiro peer-offline como fatal, mesmo com
  deadline de sobra e o celular voltando segundos depois. O
  deploy newest-wins não derruba o phone (provado no hardening
  e no estresse); ele só expôs o próximo elo fraco.
- Cliente: peer-offline no handshake vira fato transitório —
  espera dentro do deadline, reenvia a troca de chaves a cada
  3 s e na hora ao ver peer-online; só o deadline vencido
  falha, dizendo se o celular nunca entrou.
- Worker: phone (re)entrando avisa peer-online também ao muse
  (antes só o phone era avisado), para o reenvio ser imediato.
- Prova: `test_handshake_phone_flap.py`, hardening seção
  "phone-join" (76/76), suíte completa verde. Só Worker +
  cliente: nenhuma build do app.

## Não lançado — conexão fantasma do Muse no relay (2026-12-23)

- Sintoma: sessões iniciadas no app, mas toda conexão nova do
  Muse recusada pelo Worker com "muse already connected" por
  minutos — uma conexão anterior presa na sala.
- Causa dupla: a recusa só cedia após 60 s de silêncio do muse
  antigo, mas (a) um processo muse esquecido pinga a cada 25 s e
  nunca fica silencioso, e (b) após hibernação do Durable Object
  o construtor restaurava o relógio de silêncio como "agora",
  então o primeiro hello após cada wake sempre via um fantasma
  "fresco" e a recusa se repetia.
- Worker: lado muse vira newest-wins, igual ao phone (F-16) —
  hello novo despeja o socket muse anterior com 1008
  "muse replaced", sem peer-offline para o celular, presença e
  assist intactos, despejado nunca retoma o papel. Entrar na
  sala já exige o token, então despejar não abre brecha; E2E
  intocado. `lastSeen`/`STALE_MUSE_MS` removidos.
- Cliente: "muse replaced" entra nas razões conhecidas do relay
  (razões antigas mantidas para Worker pré-deploy).
- Prova: `node test_worker_hardening.mjs` 71/71, incluindo
  fantasma pingando, hibernação e presença intacta. Só Worker +
  cliente: nenhuma build do app.

## Não lançado — loop de re-handshake E2E (2026-12-23)

- Causa: o backoff de reconexão do app era zerado no hello-ok,
  então socket que conectava e caía em seguida reconectava a
  cada 5 s para sempre — cada ciclo um CryptoChannel novo, uma
  época E2E nova e um re-handshake no cliente Muse (dezenas em
  sequência após o ack da sessão da lanterna; antes, timeout na
  troca de chaves com o socket morrendo no handshake).
- App: o reset do backoff só acontece após 60 s de conexão
  estável; queda antes disso cancela o reset e o backoff segue
  crescendo até o teto de 30 s. Reconectar manual e volta de
  rede continuam zerando na hora.
- Cliente: tempestade de épocas novas (>6 em 60 s) falha rápido
  com a causa dita ("telefone reconectando em loop"), em vez de
  aceitar e reenviar sem limite mascarando o loop. Retry da
  mesma época não conta.

## Não lançado — posição do cartão do guia pelo indicador

- Indicador do alvo vira círculo pulsante (pedido
  2026-12-22: "Melhor no indicador ser um círculo
  pulsando"): contorno animado expandindo/contraindo sobre o
  item, ponto central pequeno, sem bloquear o toque.
- Cartão do guia não sobrepõe mais o menu alvo (screenshot
  2026-12-22, #240): posição calculada a partir do
  indicador/alvo — alvo na metade inferior, cartão no topo;
  metade superior, cartão abaixo do alvo; margem de
  segurança ao redor dos bounds; reserva para a pílula
  PARAR; reposiciona ao avançar passo/rolar. Sem alvo,
  rodapé acima do PARAR.

## Não lançado — encerramento automático + nova sessão sem demora

- Guia concluído encerra a sessão sozinho (pedido 2026-12-22,
  após o teste do modo guiado passar): usuário confirma "Já
  fiz" no último passo → devolutiva de conclusão + notificação
  + evento ao Muse + end("guide_completed") automático, com
  limpeza e caixa liberada na hora, sem depender de feedback
  done do Muse. Cancelar o guia não encerra; needs_tap segue
  aguardando o toque.
- Nova sessão sem demora: cooldown de 60 s entre sessões
  zerado (era a causa da espera: recusava o novo Iniciar mesmo
  com a tela liberada) e confirmação breve do resultado de
  30 s → 8 s, dispensável ao tocar na caixa de novo pedido,
  nunca bloqueando caixa/Iniciar.
- Bolinha piscante no alvo do guia (pedido 2026-12-22):
  bolinha preenchida pulsante + anel expansivo animado sobre o
  menu/ícone/item onde tocar, NOT_TOUCHABLE, acompanhando a
  rolagem pelo texto do alvo; sem alvo conhecido, nada é
  inventado (só o cartão). Bounds velho não aponta posição
  errada após rolar.
- Moldura na borda do celular: janela edge-to-edge
  (FLAG_LAYOUT_NO_LIMITS + cutout ALWAYS) com núcleo flush na
  borda física da tela, sobre qualquer app — não só ao redor
  do Bridge. Segue só pós-ack, pulso suave, PARAR tocável.
- Cliente Muse ouve eventos do guia sem bloquear no stdin;
  guia concluído/sessão já encerrada = sucesso limpo (exit 0),
  sem enviar speak/done numa sessão morta. Instruções v14.

## Não lançado — limpeza ao encerrar + microfone centralizado

- Aba Ajuda limpa ao fim da sessão (pedido 2026-12-22): linha
  do tempo, devolutiva e objetivo apagados (memória + espelho)
  em qualquer encerramento; só confirmação breve do resultado
  por 30 s para quem está olhando, depois tela limpa pronta
  para nova sessão. Histórico da aba Início e auditoria
  intactos. AssistSessionCleanupPolicy nova.
- Microfone centralizado: ícone era drawable composto de
  MaterialButton (deslocava para a direita); agora ImageButton
  com src + scaleType center + fundo oval próprio, centrado
  nos estados normal e ouvindo.

## Não lançado — modo guiado, moldura só conectado, fim do action_blocked falso

- Causa raiz do action_blocked de 2026-12-21: rate limit de
  1 ação/2 s aplicado também a feedback/fala — speak, settings
  e o feedback final caíram em rate_limited em sequência rápida
  e a sessão ficou sem fechamento. Comunicação (feedback, fala,
  guia, fim) isenta do rate limit/teto de ações (teto próprio);
  cliente espaça ações e mostra o detail do erro.
- Modo guiado assist_guide: cartão "Passo i de n" + anel no alvo
  (overlay de acessibilidade, sem permissão nova), avanço por
  botão ou tela esperada, eventos ao Muse; sem acessibilidade
  degrada para notificação + aba Ajuda e a sessão ainda começa.
- device-info identifica o aparelho (modelo/fabricante/Android/
  acessibilidade) para caminho específico do modelo.
- Moldura redesenhada fina e discreta, só após Muse conectado
  e pedido confirmado (ack); instruções v13.


All notable changes to Muse Phone Bridge.

## [Unreleased] — Transparência da sessão em tempo real (2026-12-21)

> Regra do Jonathas após solicitar 2x e ficar só vendo o
> relógio de 15 minutos: saber se o pedido está sendo feito,
> o que e quando, sem demora; conexão lenta também é
> informada; sucesso e falha idem. Causa raiz do assist-start
> perdido: o idle de 3 min começava no Iniciar, antes de o
> Muse conectar/confirmar, e o reenvio só acontecia na
> conclusão do canal — a sessão morria por idle durante a
> espera. Correção: reenvio do assist-start a cada 10 s até
> ack assinado (`assist_ack`, sem rate limit/ação) ou 1º
> comando validado; idle só depois da confirmação; avisos de
> espera em 30 s/90 s (tela + notificação, uma vez cada);
> aba Ajuda com fase + decorrido e linha do tempo com
> horário de cada fato (pedido, conectou, recebeu,
> devolutivas, ações genéricas, fim), relógio como limite
> secundário, PARAR sempre visível. Cliente envia o ack
> automaticamente. Instruções v12. Regressão:
> `test_assist_transparency.py` (43).

## [Unreleased] — Devolutiva da sessão + watch_id estável (2026-12-20)

> Regras do Jonathas após pedir "desligar meus dados móveis" e
> ficar esperando: (1) devolutiva informando, nunca deixar o
> usuário esperando sem fazer nada; (2) comando impossível =
> mensagem amigável; (3) o app recebe notificação e limpa a
> caixa de pedido. Novo comando `assist_feedback`
> (info/needs_tap/done/failed + mensagem curta sanitizada,
> ≤280 caracteres) no envelope assinado da sessão: notificação
> (canal bridge_alerts, toque abre a aba Ajuda), devolutiva no
> detalhe/cartão da última sessão; done/failed encerram
> (moldura some, caixa limpa/reabilitada, flag persistente
> goal_box_clear_pending cobre app em segundo plano);
> needs_tap mantém a sessão aguardando o toque com a
> explicação visível. Cliente: `feedback <status> <mensagem>`.
> Instruções v11 com as três regras. watch_id: causa da troca
> a cada instalação era dados apagados (desinstalar/limpar —
> a chave de pareamento também era nova); ID agora derivado do
> ANDROID_ID + época de rotação, estável em instalação limpa
> (limite declarado: rotacionar e depois instalar limpo volta
> à época 0). Regressão: `test_assist_feedback.py` (52).

## [Unreleased] — Sessão sem repetir no chat + áudio + aba Ajuda redesenhada (2026-12-14)

> Pedidos do Jonathas após o teste real da #225 (lanterna direta
> confirmada; NFC aberto por comando, toque bloqueado pela
> política): (1) não repetir no chat o pedido feito no app;
> (2) áudio nos dois sentidos; (3) parte da sessão "muito ruim
> visualmente", mais elaborada.
> (1) **Sinal de sessão ativa sem conteúdo**: o app manda um
> booleano `assist_active` no hello/ping do relay e pinga na hora
> ao iniciar/encerrar; o Worker grava-o no registro de presença
> (mesma rota interna F-06; só o socket phone atual sinaliza) e
> `GET /presence/<watch_id>` devolve `{"online","assist"}`.
> Objetivo/session_id nunca vão ao Worker — só no blob E2E.
> Watcher irmão `muse_relay_assist_watch.py` (poll curto com
> `--wait/--poll`, `TRANSITION_ASSIST`; cron de presença intocado):
> com cron de 1 min `--wait 55 --poll 5`, detecção típica ≤5 s.
> Compatível nos dois sentidos sem deploy sincronizado; ordem
> recomendada Worker → app → cron novo; rollback do Worker basta.
> (2) **Ditar o objetivo**: botão Falar na aba Ajuda,
> `SpeechRecognizer` pt-BR com parciais, `RECORD_AUDIO` pedida só
> no toque, texto cai no campo editável e ele confirma no Iniciar
> (nunca inicia sozinho); quem reconhece é o serviço de voz do
> sistema (HyperOS/Google, pode usar rede — declarado na tela);
> nosso código não grava nem envia áudio. **Muse fala**:
> `assist_speak`/`assist_speak_stop` no registro fechado (≤500
> caracteres, TTS pt-BR no volume de mídia dele, confirma início,
> para e desliga o motor no fim da sessão por qualquer caminho;
> texto não entra em audit/state). Gravar e enviar áudio ao Muse:
> desenho declarado, não implementado (consentimento por gravação
> e protocolo de chunks ficam para depois).
> (3) **Aba Ajuda redesenhada**: pílula de estado honesta (só
> sinal real), objetivo em destaque, contagem com barra, Parar
> agora vermelho sempre visível, guia some com o serviço ativo,
> texto do fluxo novo na tela, ícones e paleta do app.
> Instruções v10. Regressões: `test_assist_signal.py` (34),
> `test_assist_audio.py` (71), worker hardening 56/56.

## [Unreleased] — Moldura de controle + comandos diretos do sistema (2026-12-14)

> Pedidos do Jonathas após o teste real na #219: a sessão e os
> gestos funcionaram, mas o painel rápido é ilegível pela
> acessibilidade (dump vazio) e a lanterna não foi localizada.
> (1) O banner sobre a tela vira **moldura roxa animada** ao
> redor das bordas (`AssistControlFrame`, `TYPE_ACCESSIBILITY_
> OVERLAY` como o banner — sem `SYSTEM_ALERT_WINDOW` nem
> permissão nova), não tocável, com pílula mínima "■ PARAR" no
> canto (um toque de qualquer tela) + a notificação persistente
> com PARAR que já existia; indicador de toque inalterado.
> (2) **Comandos diretos** de configurações/atividades do
> Android por API pública, registro fechado default-deny
> (`AssistDirectActions`), mesmo envelope assinado/audit/rate
> limit da sessão, sem dump de tela na resposta: lanterna
> (`setTorchMode`, confirmação por callback, sem permissão de
> câmera), volume, modo de toque, mídia, brilho e rotação
> (exigem concessão especial `WRITE_SETTINGS` — sem ela, erro
> honesto), não perturbe (idem, política de notificações),
> abrir tela de Configurações de lista curada, vibrar; ações
> globais novas: notificações, painel rápido, bloquear tela.
> Modo avião/Wi-Fi/Bluetooth/dados/localização/modo escuro não
> têm API para app comum no Android 16 — declarados, fora do
> registro. Permissões novas só normais (`FLASHLIGHT`,
> `MODIFY_AUDIO_SETTINGS`, `VIBRATE`). Ação de assistência
> desconhecida agora é recusada com `unknown_action` sem dump
> nem execução (cliente novo × app antigo falha claro, sessão
> intacta). (3) `next_seq` no assist-start e nas respostas: um
> processo novo do cliente continua a contagem em vez de tomar
> `replayed_seq`, sem enfraquecer o anti-replay (seq monotônico,
> HMAC antes do seq, hint dentro do E2E). (4) Status honesto do
> Reconectar: "Conectado ao servidor. Aguardando o Muse
> conectar." × "Tentando reconectar ao servidor..." ×
> "Conectando ao servidor..." como detalhe persistente, não só
> toast. Instruções v9. Regressão:
> `test_assist_frame_flashlight.py` (33 checks).

## [Unreleased] — Gate do hello-ok (defeito no aparelho, 2026-12-13 noite)

> Build #217 no aparelho: ciclo de ~2 min "Conectado ao
> servidor." → watchdog "sem resposta do servidor", presença
> online e Muse dando timeout na troca de chaves. Causa: o
> `RelayClient` anunciava "connected" no `onOpen` (socket aberto
> + hello enfileirado), sem esperar o `hello-ok` — sem nenhum
> frame de volta, o app se julgava conectado ("Aguardando o
> Muse..."), a presença era renovada pelo hello de cada ciclo
> de ~80 s (expira em 120 s) e o backoff zerava a cada `onOpen`.
> Correção: "connected" só depois do `hello-ok`, com prazo de
> 10 s e razão própria no Histórico ("servidor não confirmou a
> conexão"); backoff não zera sem confirmação; detalhe durante
> o backoff diz "Tentando reconectar..."; troca de cliente e
> rede perdida abortam o socket anterior (`cancel()`, sem zumbi
> esperando eco de close) e o `OkHttpClient` descartado é
> desligado (dispatcher + pool). Regressão:
> `test_hello_ok_gate.py`.

## [Unreleased] — Correção de compilação ListedFile (2026-12-13)

> A CI (build #211) provou que a F-17 deletou `FileListing.kt`
> levando junto a data class `ListedFile`, usada de verdade por
> `AnyDirectoryAccess`/`BridgeCommandExecutor` — compilação
> Kotlin falhava. Restaurada só a data class em
> `AnyDirectoryAccess.kt` (definição exata), `FileListing`
> continua deletada, e `test_review_types.py` (11/11) impede a
> regressão. Cliente `send` agora ecoa `transfer_id` no ack.

## [Unreleased] — Revisão adversarial serviço/notificações/reconexão (2026-12-13)

> Correções da revisão profunda pré-build, frente
> serviço/notificações/reconexão, reproduzidas antes
> (`test_notifications_reconnect.py` 33/33,
> `test_p1_timers_snapshot.py` 88/88, `test_outbound_queue.py`
> 62/62). (1) Volta da rede após `onLost` (modo avião) não
> forçava reconexão — `previous == null` era tratado como
> registro inicial; flag `networkLost` + posts conferem cliente
> capturado/instância viva. (2) Descarga em andamento escapava
> da limpeza da fila (peer-offline/expiração/revogação):
> geração de limpeza confere antes de enviar/devolver.
> (3) Comando enfileirado executava após revogação sob a chave
> nova; hash capturado na recepção e conferido na execução.
> (4) Ack espúrio/atrasado declarava sucesso do send (faixa +
> já enviado + `transfer_id` opcional) e bloco curto virava
> buraco com `send-done` (`filled != expectedBytes`).
> (5) Rate limit na recepção agregado (F-08) + fila de comandos
> limitada a 32. (6) Cifrar+enviar sob lock (ordem de seq) e
> teto de cifra registra/pede época nova. (7) Notificação:
> `SINGLE_TOP` (toque não recria a tela), persistente
> ongoing/onlyAlertOnce, aviso só na transição online, alarme
> de reinício com fallback inexato sem permissão exata.
> (8) `WatchId` cai para prefs comuns se a leitura cifrada
> falhar; `PairingStore` com lock estático; redação do
> Histórico/snapshot cobre pasta com espaço, newline e
> sequência com cara de chave; instruções `version` 8.
> Kotlin não compilou na VM; CI + aparelho decidem.

## [Unreleased] — Revisão adversarial protocolo/cripto/cliente (2026-12-13)

> Correções da revisão profunda pré-build, frente
> protocolo/cripto/cliente, cada uma reproduzida antes
> (`test_review_protocol.py` 17/17; regressões 53/53, 11/11,
> 21/21). (1) `recv_obj` derrubava o cliente com exceção crua
> diante de blob malformado do relay (sem `data`, não-string,
> base64 inválido) ou inner não-JSON/não-dict; agora pula o blob
> e entrega o próximo válido, com teto de caracteres antes de
> decodificar. (2) Pin anti-downgrade ligava antes de a época v3
> ser aceita: troca v3 recusada envenenava o pin e prendia o
> canal; agora só liga na época instalada (Python + Kotlin).
> (3) Legado v2: época com a chave negada (-P, mesmo X) derivava
> as mesmas chaves e zerava contadores — envelope antigo
> reexecutava; fingerprint legado agora é sobre a coordenada X.
> (4) Razão de erro/fechamento do relay era ecoada verbatim na
> exceção (relay hostil podia embutir o token no log); só razões
> conhecidas do Worker são ecoadas. (5) `versions` da troca v3
> restritas a {2,3}. Clientes imprimem a versão E2E realmente
> negociada. Kotlin não compilou na VM; CI + aparelho decidem.

## [Unreleased] — Revisão adversarial UI/manifest/instruções/organização (2026-12-13)

> Correções da revisão profunda pré-build, frente
> UI/manifest/instruções/organização. Organização (P2-5): pacing
> era por item e cada item emite 2–3 comandos — estourava o rate
> limit do app (20/10 s) e os moves voltavam `rate_limited` a
> partir do ~10º arquivo; agora o espaçamento é por comando no
> `RelayExecutor`. Progresso vinculado ao hash do plano e origem
> recriada não é pulada; listagem do celular com erro/incompleta
> levanta em vez de gerar plano parcial silencioso; categoria/
> legado com traversal, palavra-chave vazia e regex inválida
> recusados; companheiro só do mesmo diretório; subpastas
> sinalizadas no plano; CLI recusa plano local/celular trocado.
> UI: legenda do ID de monitoramento e instruções v8 honestas
> (sondagem de presença, protocolo v3, galeria dentro do alcance),
> chave não selecionável (cópia por seleção furava o clipboard
> sensível), status não mente após auto-ocultar, permissão de
> notificações pedida uma vez só, validade inclui 6 horas.
> Manifest: `READ_MEDIA_*` mortas removidas (nunca pedidas, sem
> MediaStore). Prova: `test_review_ui.py` 31/31 + regressões
> 47/47, 5/5. Kotlin não compilou na VM; CI + aparelho decidem
> (checklist §13).

## [Unreleased] — Revisão adversarial transferências/Drive/audit (2026-12-13)

> Correções da revisão profunda pré-build, frente
> transferências/Drive/guardas/audit. (1) Agregador F-08 perdia o
> contador de janela vencida sem varredura quando um evento novo
> chegava antes do resumo (categorias com janelas desencontradas):
> resumos pendentes agora aguardam o poll. (2) Audit: `entries`
> corrompido ou apagado (`[]` com âncora) era recomeçado em
> silêncio pelo próximo `log()` e a verificação passava limpa —
> agora o raw fica preservado (teto 64 KB) e a cadeia abre com
> `audit_chain_corrupt`. Âncora só avança após `commit()` das
> entradas confirmado (falha de disco não vira acusação falsa de
> adulteração); cofre da âncora em cache em vez de reabrir o
> Keystore 2× por entrada. (3) DriveUpload fecha o stream de
> leitura (`use{}`) nos dois caminhos e lê o tamanho uma vez só.
> (4) FolderGrantStore.remove não trava mais se a permissão SAF
> já tiver sido liberada. (5) Registro do signOut do Drive fora
> da main thread. Prova: `test_review_transfers.py` 18/18 (falhava
> antes) + regressões 70/70 e 5/5. Kotlin só compila na CI.

## [Unreleased] — Notificações e reconexão (defeitos do aparelho, 2026-12-13)

> Sobre a Fase B, mesma build futura. (1) Nenhuma notificação
> tinha `contentIntent`: tocar na fixa não abria o app. A base
> `museNotification()` agora abre a MainActivity
> (NEW_TASK|CLEAR_TOP, IMMUTABLE) — vale para fixa, conexão,
> upload e assistência (texto corrigido: PARAR é o botão).
> Aviso de upload ganhou ID próprio (3): usava o 2 da
> persistente e um substituía o outro. (2) Pós-modo-avião a
> reconexão esperava watchdog (até ~75–100 s) + backoff (até
> 30 s), a tela dizia "Conectado" no intervalo, e o Reconectar
> manual (stop+start) podia cair na instância viva e não fazer
> nada com o socket half-open constando conectado. Agora:
> callback da rede padrão derruba os fatos ao perder a rede e
> força socket novo ao voltar/mudar; Reconectar e revogação
> usam `ACTION_RECONNECT`/`connect(force = true)` na mesma
> instância (fila atravessa, token novo limpa com registro).
> (3) Aviso "o Muse conectou" vai para canal próprio de
> importância alta ("Avisos do Muse"); permissão de
> notificações negada aparece na tela inicial junto do detalhe,
> sem insistência. Prova: `test_notifications_reconnect.py`
> 17/17 + regressões 81/81, 53/53, 5/5. Kotlin não compilou na
> VM; aparelho decide (checklist §13).

## [Unreleased] — Segurança Fase B: app + cliente (F-03…F-17, P2-5) (2026-12-13)

> Implementado na working tree sobre a Fase A; **a build só sobe
> depois da #194 instalada e provada no aparelho**. Protocolo v3
> (F-03/F-04/F-13): época com frescor (replay de troca capturada
> recusado, retry da época vigente é no-op), chaves/AAD/HMAC por
> direção e papel, HKDF com transcript, nonce GCM determinístico,
> zeramento de chaves; legado v2 explícito na transição com a
> #194 nos dois sentidos (sem flag day; direção de entrada da
> #194 segue furada até atualizar — resíduo declarado).
> Transferências: `send` em fluxo com prazos de ack/total (F-09),
> expiração/revogação interrompem send/upload com registro
> (F-10), auditoria HMAC com âncora e comandos de arquivo sem
> caminho completo (F-07), inundação agregada com contador
> persistido e visível no snapshot (F-08), blocklist
> `Android/data`/`Android/obb` e abertura canonicalizada (F-12),
> Drive com destino validado, Wi-Fi durante o upload e revogação
> ao desconectar (F-14). UI/token: alcance real dito honestamente
> sem restringir às pastas escolhidas (F-05, decisão do dono),
> clipboard sensível e QR oculto por padrão (F-11), watch_id
> oculto/cifrado com migração e rotação (F-15), código morto
> removido (`BridgeService`, `server/`, `BridgeCommand`,
> `FileListing`, helpers) (F-17), organização por gênero
> generalizada com plano + aprovação obrigatória (P2-5),
> instruções do app v8. F-02 (token no Worker) fica para a Fase C.
> Provas sem celular reproduzidas: `test_f03_f04_protocol.py`
> 53/53, `test_f07_f14_transfers_audit_guards.py` 70/70,
> `test_f05_f17_organize.py` 47/47, regressões 81/81, 53/53,
> 21/21, 11/11, 5/5 e Worker 40/40. Kotlin não compilou na VM;
> CI + aparelho decidem (checklist §13).

## [Unreleased] — Segurança Fase A: Worker (F-06, F-16, F-08 parcial) (2026-12-13)

> Só `cloudflare-worker/src/index.js`; app #194 e clientes Python
> atuais funcionam sem mudança (sem flag day). **Pendente de
> deploy** — até lá, o Worker no ar continua com os furos.
> Prova: `node test_worker_hardening.mjs` 40/40 executando o
> Worker de verdade num harness local (mocks de Durable Object/
> WebSocketPair). `test_relay_heartbeat.py` não foi reexecutado
> (venv sem `cryptography` nesta VM; o Worker falso dele modela o
> comportamento antigo e não exercita este JS — os comportamentos
> equivalentes estão cobertos no harness Node).
>
> - **F-06 presença forjável — corrigido (pendente de deploy).**
>   Causa raiz: o fetch público roteava qualquer caminho com
>   `?device_id=` para a sala daquele id, então
>   `POST /internal/presence?device_id=watch:<watch_id>` escrevia
>   no objeto de presença sem autenticação. Agora o fetch público
>   recusa `/internal/*`, `device_id=watch:*` e qualquer método
>   que não seja GET em `/presence/<id>` (404); a escrita interna
>   só chega via `stub.fetch` de uma sala de token, com header
>   interno como tripwire fail-closed.
> - **F-16 papel phone sem unicidade — corrigido (pendente de
>   deploy).** Segundo `hello` phone despeja o socket antigo
>   (1008 `phone replaced`, newest wins — o Reconectar legítimo
>   nunca fica trancado fora da própria sala esperando stale) e
>   socket despejado não retoma o papel por ping/blob (1008
>   `superseded`, sem pong, sem presença, sem entrega). Close
>   tardio do despejado não derruba a presença do novo.
> - **F-08 (parte Worker) — tetos de frame e taxa.** Frame acima
>   de 1 MiB fecha 1008 `frame too large` antes do parse (maior
>   frame legítimo ~933 KB: entrada de fila de 700 KB cifrada +
>   base64); token bucket por socket de 240 de rajada / 120/s
>   sustentados fecha 1008 `rate limit` (uso legítimo: comandos
>   20/10 s no app, chunks/acks limitados pela janela de 5, ping
>   25 s); blob com `data` não-string fecha `bad blob`. O custo
>   de blobs inválidos no app (audit/Histórico por blob) continua
>   para a fase do app.

## [Unreleased] — Segurança: provider exportado removido, F-01 (2026-12-12)

> Achado crítico da revisão de segurança do canal de arquivos
> (`docs/SEGURANCA_CANAL_ARQUIVOS.md`, F-01), confirmado por
> leitura do manifest e da classe: o `MuseBridgeProvider` era
> `exported="true"`, sem permissão, sem conferir token, validade
> da chave ou chamador, e sem auditoria — qualquer app instalado
> podia listar e ler arquivos do armazenamento compartilhado ao
> alcance do Bridge, contornando pareamento, expiração/revogação
> e audit log. Ele nunca foi usado (o caminho real é o relay
> E2E) e foi removido por inteiro: classe apagada, entrada fora
> do manifest, comentário no lugar proibindo reintroduzir
> provider exportado sem permissão de assinatura e os mesmos
> controles do relay. O `BridgeCommandExecutor` continua (o
> RelayService o usa atrás do canal autenticado). Prova:
> `test_security_provider.py` 5/5 (manifest sem provider, classe
> ausente, nenhum ContentProvider nas fontes, `exported="true"`
> só no launcher). Sem mudança de protocolo (sem flag day).
> Builds anteriores à correção têm a superfície aberta enquanto
> instaladas — instalar a build corrigida fecha.

## [Unreleased] — Timers e diagnóstico exportável, P1-3/P1-2 (2026-12-12)

> Causa raiz: o `expiryChecker` era postado a cada
> `onStartCommand` sem `removeCallbacks` (starts repetidos na
> mesma instância empilhavam checkers, e o `onDestroy` não
> removia o da instância morta) e o reenvio da troca de chaves
> desistia após 3 tentativas/15 s, só recuperando com Reconectar
> manual. E diagnosticar exigia foto da tela: `crypto.ready`,
> última troca de chaves e mensagens não entregues não eram
> visíveis. Sem mudança no cliente Python, no Worker ou no
> protocolo (sem flag day). Prova sem celular:
> `test_p1_timers_snapshot.py` 81/81 (espelho da política +
> simulações + snapshot com segredo falso ausente do texto) e
> regressões `test_outbound_queue.py` 53/53,
> `test_relay_heartbeat.py` 21/21, `test_e2e_rehandshake.py`
> 11/11. Kotlin não compilou na VM de desenvolvimento (sem
> Java/Android SDK); primeira compilação é o `assembleRelease`
> da CI. Testes R11a/R11b e do snapshot no celular real
> pendentes (ver `docs/TEST_CHECKLIST.md` §12).

### Fixed
- `expiryChecker` único (`RelayService.kt`): todo agendamento
  passa por `scheduleExpiryChecker()`, que remove o post
  anterior antes de postar — no máximo um checker por instância,
  mesmo com starts repetidos; o `onDestroy` remove o checker da
  instância morta (antes ele seguia vivo no Handler da main,
  segurando a instância e podendo cortar a conexão da nova) e,
  expirada a chave, o checker não se reagenda. Os três caminhos
  de limpeza da fila por expiração do P0-4 não mudaram.
- Reenvio da troca de chaves com backoff sem desistência
  (`KeyExchangeRetryPolicy.kt`, `RelayService.kt`,
  `ConnectionState.kt`): reenvios em +5/+10/+20/+40/+70/+100/
  +130 s com teto de 30 s enquanto o Muse estiver na sala e o
  canal não completar (3 reenvios dentro do TTL de 30 s da fila
  de saída, 6 dentro do de 120 s; expirada a fila com registro,
  o reenvio continua). Cancela quando o canal completa, o Muse
  sai da sala, o socket cai, num novo `connect()`, na expiração
  da chave, na revogação e no desligar/`onDestroy`, com guarda
  de geração contra cancelamento durante o envio. O detalhe do
  status no canal pendente diz a tentativa e o próximo reenvio
  em vez de pedir Reconectar; o Histórico registra as 3
  primeiras tentativas e depois uma a cada dez.

### Added
- Snapshot de diagnóstico exportável (`DiagnosticSnapshot.kt`,
  `MainActivity.kt`, `RelayService.kt`, `CryptoChannel.kt`):
  menu hambúrguer → "Compartilhar diagnóstico" gera texto puro
  no aparelho e abre o seletor do Android (sem conta/upload/
  comando remoto) com versão/build, estado socket/presença/
  canal, última troca de chaves completa (metadado novo no
  `CryptoChannel`, sem tocar na criptografia), reenvio em
  andamento, fila de saída, mensagens não entregues acumuladas
  (contador persistido nos 5 pontos de perda definitiva;
  regeneráveis/adiados não contam), validade da chave só como
  tempo restante, bateria/espaço/rede/permissões/Drive/
  acessibilidade/sessão de ajuda (sem objetivo), Histórico e
  auditorias de sessão e de ajuda (últimas 50/30, com
  integridade da cadeia; sem texto de tela, IDs ou hashes).
  Toda linha livre é redigida (e-mail, link, caminho completo
  vira "…/nome", UUID, código de 6 dígitos, sequência longa com
  cara de segredo); a chave de pareamento nunca é lida nesse
  caminho. A geração é registrada no Histórico e na auditoria
  de sessão.

## [Unreleased] — Status honesto e fila de saída, P0-4 (2026-12-12)

> Causa raiz: `sendBlobJson` descartava a mensagem quando o canal
> E2E não estava pronto (só registrava `send_no_e2e` — o
> assist-start perdido de 2026-12-09) e descartava em silêncio
> total quando o socket não existia ou o `send()` falhava. O
> status dizia "Conectado ao Muse" só com o Muse na sala, mesmo
> com o canal criptografado caído. Correção: estado visível de
> fonte única e fila de saída com entrega exatamente-uma-vez na
> conclusão do canal; nada some sem registro. Sem mudança no
> cliente Python, no Worker ou no protocolo (sem flag day).
> Prova sem celular: `test_outbound_queue.py` 53/53 (espelho da
> política + simulação de fila/descarga) e regressões
> `test_relay_heartbeat.py` 21/21, `test_e2e_rehandshake.py`
> 11/11. Kotlin não compilou na VM de desenvolvimento (sem
> Java/Android SDK); primeira compilação é o `assembleRelease`
> da CI. Testes R1/R12 no celular real pendentes (ver
> `docs/TEST_CHECKLIST.md` §11).

### Fixed
- Status honesto (`ConnectionState.kt`, `RelayService.kt`,
  `MainActivity.kt`): quatro estados derivados de fonte única —
  Desconectado / Aguardando o Muse / Preparando canal seguro
  (Muse na sala, canal E2E ainda não pronto; ponto âmbar) /
  Conectado ao Muse (só com Muse na sala E canal pronto). O
  detalhe mostra quantas mensagens aguardam envio na fila.
  Mensagens transitórias (upload, erro de comando) não fingem
  mais o estado "connected". Retry de troca de chaves esgotado
  mostra "canal seguro não respondeu. Toque em Reconectar."
- Fila de saída (`OutboundQueue.kt`, `RelayService.kt`):
  resultado de comando com canal caído enfileira em texto puro
  e é cifrado/entregue exatamente uma vez quando o canal
  completa (inclusive via retry/re-handshake, sem duplicar).
  TTL 120 s (progresso de upload 30 s com supersessão;
  respostas de assistência 30 s); limites de 64 mensagens /
  2 MiB com rejeição registrada, nunca expulsão silenciosa.
  Instruções/device-info e assist-start não enfileiram (são
  regenerados/reenviados na conclusão, com registro do
  adiamento); chunks de arquivo nunca enfileiram e a falha
  aborta a transferência com `send-error` registrado.
  Expiração, fila cheia e limpeza (Muse saiu da sala, chave
  expirada/revogada, desligar) sempre registram no Histórico e
  na auditoria. A fila é estática: sobrevive à morte do socket,
  ao Reconectar manual (stop+start do serviço) e à troca de
  instância, para entregar na reconexão dentro do TTL; a
  revogação a limpa porque o token muda (só o hash é guardado),
  e resultado de instância antiga do pareamento anterior é
  recusado. Sem Muse na sala a descarga espera, em vez de o
  blob sumir no relay. Entrada única limitada a 700 KB de texto
  puro, com margem para envelope+base64 sob o limite de frame.
- `RelayClient.sendBlob` devolve o resultado do `send()`:
  socket ausente/morto não descarta mais em silêncio. `crypto`
  do serviço vira `@Volatile`; `ActivityLog.log` sincronizado
  para o registro de falha não se perder entre threads.

## [Unreleased] — Half-open e heartbeat, P0-2/P0-3 (2026-12-12)

> Causa raiz: o app já pingava o relay a cada 25 s e o Worker já
> respondia `pong`, mas o app ignorava o pong e o retorno de
> `send()`, o timer de ping nunca era cancelado após falha e
> `serverConnected` (sem `@Volatile`) ficava `true` para sempre num
> socket half-open — nenhum reconnect nascia. Do lado Muse, o
> cliente nunca pingava: em espera longa o Worker o despejava por
> silêncio (> 60 s) e ele só percebia no timeout, ou nunca. Sem
> mudança funcional no Worker (ping/pong já existia; só um
> comentário falso corrigido, deploy opcional) e sem flag day:
> cliente/app antigos e novos funcionam contra o Worker atual.
> Prova sem celular: `test_relay_heartbeat.py` 21/21 PASS contra
> Worker falso local (inclui espera de 66 s com ping de produção
> contra stale de 60 s) e `test_e2e_rehandshake.py` 11/11 de novo.
> Kotlin não compilou na VM de desenvolvimento (sem Java/Android
> SDK); primeira compilação é o `assembleRelease` da CI. Testes
> R6/R7 no celular real pendentes (ver `docs/TEST_CHECKLIST.md`
> §10).

### Fixed
- Watchdog de half-open no app (`RelayWatchdog.kt`,
  `RelayClient.kt`): todo frame de entrada (pong, blob,
  peer-online/offline, hello-ok) é prova de vida; 75 s de silêncio
  (3 ciclos de ping) declaram a conexão morta, abortam o socket
  com `cancel()` e avisam uma única vez para o reconnect agendar.
  Tick atrasado por suspensão do processo (Doze/HyperOS) não
  declara morte: reseta a linha de base e revalida com evidência
  fresca. `send()` retornando `false` (ping/hello) declara morte
  na hora. Timer de ping cancelado em qualquer morte (antes
  pingava um socket morto para sempre); aviso terminal único por
  cliente; `disconnect()` intencional não emite mais `closed`
  (expiração de chave, shutdown e troca de cliente não agendam
  reconnect espúrio) e o estado é limpo explicitamente nesses
  caminhos.
- Estado de conexão com visibilidade entre threads
  (`RelayService.kt`): `@Volatile` em `serverConnected`,
  `museOnline`, `wasServerConnected` e `relayClient`; guardas de
  identidade nos callbacks (socket velho não derruba a conexão
  nova nem injeta blob de época antiga); razão da queda registrada
  no Histórico (com o token mascarado).
- Heartbeat e falha rápida no cliente Python
  (`muse_relay_e2e.py`): thread de ping a cada 25 s após o
  hello-ok (transporte puro — não toca E2E/seq/HMAC, não chega ao
  telefone, não conta no rate limit do app); silêncio de entrada
  > 75 s, socket fechado/despejado e frame de erro do Worker
  levantam `RelayClosedError` na hora, com código/razão quando o
  relay os manda. `RelayClosedError` herda de `PeerOfflineError`
  (assist/organize propagam sem engolir até o deadline) e de
  `websocket.WebSocketException` (batch upload continua
  reconectando). A janela legada de timeout do `recv_obj` é
  preservada mesmo com pongs fluindo, para os deadlines dos
  chamadores continuarem sendo checados. Falha no `connect()` não
  vaza mais socket/heartbeat segurando a sala.

## [Unreleased] — Rastreabilidade da build, P0-0 (2026-12-11)

> O reteste de 2026-12-10 não provou nada sobre a #173: a build
> instalada naquele dia é desconhecida (versionCode 1 / 0.1.0 nas
> builds #166 e #173, sem como distinguir no celular). A partir
> daqui, versionCode = número da run do GitHub Actions e
> versionName = "0.1.<run>", visíveis na UI e no device-info, e
> cada build registra SHA-256 no resumo da run e no CHANGELOG.

### Added
- `versionCode`/`versionName` derivados da run do CI
  (`app/build.gradle.kts`): build local usa 1 / "0.1.0-dev" e
  nunca deve ser entregue como release.
- Versão exibida em "Sobre o app" (`MainActivity`) e enviada no
  `device-info` (`app_version` / `app_version_code`,
  `RelayService`), para o Muse saber a build instalada.
- Passo "Record build traceability" no workflow: registra run,
  versionCode/versionName, commit, SHA-256 e tamanho do APK no
  resumo da run.
- Realinhamento (2026-12-12): o clone local e o `main` remoto
  (`45ed20a`) eram históricos paralelos, sem ancestral comum. O
  remoto nunca conteve `venv/` (86 arquivos, zero `venv/`); o
  `venv/` existia só na linhagem local antiga. O P0-0 foi reaplicado
  sobre `45ed20a`, `docs/V3_IOT_CHANNEL.md` foi restaurado do
  histórico local e `venv/`/`.venv/` entraram no `.gitignore`.

## [Unreleased] — Correções do re-handshake E2E e da tela acesa na sessão (2026-12-09)

> Diagnóstico do teste do controle remoto de 2026-12-09 (documento
> de diagnóstico na workspace do objetivo, fora deste repositório):
> o assist-start se perdeu porque o celular reconectou e o cliente
> Muse nunca reenviou a troca de chaves (deadlock de re-handshake
> unilateral), e a sessão morreu em menos de 1 min porque nada
> mantinha a tela acesa.
>
> Build #173: run 173 do GitHub Actions, 2026-12-09 22:53, commit
> `45ed20a` (remote `main`), APK `Muse Bridge.apk` com 8.732.669
> bytes, SHA-256
> `f406ee358b3a7527949e96fe4117ebab44dd5e33896800b13f771fc3ebc5d5b4`,
> arquivado em `hidden_files/` do objetivo como
> `Muse Bridge-173.apk`. O APK prova a origem: o
> `META-INF/version-control-info.textproto` embutido registra a
> revisão `45ed20a`, e a assinatura é a chave estável
> (SHA-256 `59:29:74:99…`). Teste Python de re-handshake 11/11
> PASS (re-verificado em 2026-12-11). Testes R1, R2 e R4 no celular
> real continuam pendentes; o reteste de 2026-12-10 é classificado
> como "build desconhecida", não como falha da #173 — não se sabe
> qual build estava instalada naquele dia.

### Fixed
- Re-handshake E2E bilateral (P0): em `muse_relay_e2e.py`, o
  `recv_obj` agora, ao completar uma nova troca de chaves do
  telefone, reenvia a própria troca de chaves do cliente para o
  telefone completar o lado dele — antes o cliente completava só o
  lado dele e o telefone ficava com o canal morto para sempre,
  descartando tudo em silêncio. O re-handshake agora é logado no
  cliente (antes era silencioso).
- `RelayService.connect()` idempotente (P0): se já há uma conexão
  viva, retorna cedo; senão, desconecta o `RelayClient` anterior
  antes de criar o novo e cancela reconnects agendados — antes cada
  `connect()` criava um socket órfão e um `CryptoChannel` novo sem
  fechar o anterior. O `onDestroy` agora também desconecta o
  `RelayClient`.
- Reenvio da troca de chaves (P0): em `onPeer(true)`, se o canal
  não completar em 5 s, o app reenvia a troca de chaves (até 3
  vezes); um re-handshake detectado no `onRelayBlob` registra
  `audit("e2e_rehandshake")` no log de auditoria.
- Tela acesa durante a sessão (P1): o `RelayService` segura um
  `SCREEN_BRIGHT_WAKE_LOCK` enquanto a sessão de assistência está
  ativa e o libera em todos os fins de sessão e no `onDestroy` —
  antes nada mantinha a tela acesa e a sessão morria por
  `screen_off` quando a tela apagava no timeout. O botão de desligar
  da tela continua encerrando a sessão (o lock só impede o
  apagamento por timeout). Não usa `FLAG_KEEP_SCREEN_ON`, que só
  vale com a janela da MainActivity visível — e a sessão continua
  com o Muse em outros apps. Sem permissão nova (`WAKE_LOCK` já
  estava declarada).

### Added
- Teste `test_e2e_rehandshake.py`: simula os dois lados do canal em
  processo (sem rede), cobre handshake inicial, reconexão do telefone
  no meio, descarte de blob da época antiga e recusa de HMAC
  inválido — 11 verificações, todas passando (o teste falha sem o
  fix do cliente, confirmando que ele pega o defeito).
- Testes de regressão R1, R2 e R4 em `docs/TEST_CHECKLIST.md` e o
  portão de revisão de código no mesmo checklist (revisar o diff
  antes de inserir código: reler cada hunk, verificar contratos de
  API e edge cases).

## [Unreleased] — Fases 1–4 da assistência remota (2026-12-08)

> Implementação concluída no working tree em 2026-12-08 (serviço,
> sessão, validador, banner, comandos no relay, indicador de toque,
> aba Ajuda, script e instruções v7). Verificação do coordenador:
> `py_compile` em 9 scripts, parse de 15 XML, balanceamento de 28
> arquivos Kotlin, 66 `R.id` conferidos, HMAC da sessão e JSON
> canônico testados byte a byte nos dois lados, e reconciliação das
> interfaces entre as frentes (assinatura do `start`, resumo da
> última sessão, fim de sessão ao revogar). Nada aqui foi testado no
> celular real e o build ainda não foi gerado.

### Added
- Serviço de acessibilidade `MuseAssistService` (só lê a árvore da
  janela em primeiro plano e executa gestos; dumps sob demanda, sem
  escuta contínua de eventos), com `assist_service_config.xml`
  (`canRetrieveWindowContent`, `canPerformGestures`,
  `typeWindowStateChanged`) e registro no manifest — **implementado,
  a testar no celular real**.
- Sessão de assistência (`AssistSession`): `session_id` aleatório,
  início só com toque físico no aparelho, expiração de 15 min, idle
  de 3 min sem comando, cooldown de 60 s entre sessões, máx. 150
  ações por sessão e 1 ação a cada 2 s — **implementado, a testar no
  celular real**.
- Validador pré-ação (§3.6 do documento de segurança) e redação de
  dumps de tela (`ScreenDump`): só nós visíveis da janela ativa,
  máx. 200 nós / 8 KB, campos de senha sem texto e códigos de 6
  dígitos sempre redigidos. Sem screenshot em v1 — **implementado,
  a testar no celular real**.
- Banner da sessão (`AssistBanner`, overlay `TYPE_ACCESSIBILITY_OVERLAY`):
  "Muse controlando a tela — toque para parar", notificação persistente
  "Assistência remota ativa" e botão PARAR (banner, notificação e app)
  — **implementado, a testar no celular real**.
- Comandos de assistência no relay (`assist_screen`, `assist_tap`,
  `assist_swipe`, `assist_type`, `assist_back`, `assist_home`,
  `assist_recents`, `assist_open`, `assist_end`), todos atrás de
  sessão ativa, com os erros `session_not_active`,
  `package_not_allowed`, `password_field`, `overlay_detected` etc. —
  **implementado, a testar no celular real**.
- Script Muse-side `muse_relay_assist.py` (screen/tap/swipe/type/end,
  com leitura de token via stdin, como os demais scripts; comandos
  com HMAC e `seq`) — **verificado no working tree, 2026-12-08**
  (`py_compile` OK).
- Aba **"Ajuda"** no app: status do serviço de acessibilidade
  (ativo/inativo + botão para abrir as Configurações), fluxo de
  ativação guiado em 3 passos (incluindo a liberação de
  "configurações restritas" do Android 13+), botão **Iniciar ajuda do
  Muse** / **Parar**, tempo restante da sessão e resumo da última
  sessão — **verificado no working tree, 2026-12-08**
  (`MainActivity.kt` + `activity_main.xml`).
- Indicador de toque: círculo com ponto no local do toque, visível
  por ~400 ms antes do clique; pulsa durante o toque e some depois;
  aparece no ponto de início de um swipe — **implementado, a testar
  no celular real**.
- Instruções ao Muse v7, com as regras da assistência remota —
  **verificado no working tree, 2026-12-08**.
- Ação **Desligar** na notificação persistente do Bridge: fecha o
  serviço (close limpo no relay, presença vira offline), cancela o
  alarme de reinício, tira o app dos Recentes e mata o processo para
  limpar a memória. É uma ação explícita do usuário, então o
  START_STICKY e o alarme não a desfazem; ao reabrir o app, tudo
  volta a funcionar normalmente — **implementado, a testar no
  celular real**.
- Documentação: seção "Assistência remota" no README, 20 testes
  obrigatórios do §4.6 (+ 3 do indicador de toque) no
  `docs/TEST_CHECKLIST.md` e atualização do checklist de lançamento
  (§9 do documento de segurança).

### Changed
- O app passa a executar ações na tela (tocar, rolar, digitar) dentro
  de uma sessão de assistência iniciada pelo usuário — a frase antiga
  de que "o app nunca executa nada" deixa de valer. O que continua
  valendo: o app nunca instala apps, nunca age em banco/senha/
  pagamento, nunca envia mensagem e nunca desbloqueia o aparelho.

### Fixed
- Aba Ajuda sempre mostrava "Serviço de acessibilidade: inativo" e o
  botão "Iniciar ajuda do Muse" recusava, mesmo com o serviço ligado
  nas Configurações (2026-12-09, no POCO): a checagem lia
  `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` e comparava com o
  nome curto `.MuseAssistService`, mas o Android grava o nome completo
  da classe. Agora a checagem usa `AccessibilityManager.
  getEnabledAccessibilityServiceList()`, que resolve o componente do
  jeito certo.

### Planned
- Testes no celular real: ativação no POCO (restricted settings) e os
  20 testes do §4.6 + 3 do indicador de toque (ver
  `docs/TEST_CHECKLIST.md`, seção 8).
- V2: optional full-phone access, per-category, with an audit log.
  See `docs/V2_PLAN.md`. Not built yet.

## [Unreleased] — Fase 0 da assistência remota (2026-12-08)

### Added
- Conexão mantida em segundo plano (a HyperOS cortava a conexão quando
  o app saía do foco): o RelayService segura um WakeLock parcial
  ("MuseBridge:relay", não referenciado, liberado no onDestroy); a aba
  Início ganhou o cartão "Conexão em segundo plano", que mostra
  "Protegido contra economia de bateria: sim/não" e o botão "Manter
  sempre ativo", que abre o diálogo do sistema para isentar o app da
  otimização de bateria (avisa que pode gastar um pouco mais de
  bateria); e, ao arrastar o app dos Recentes, o onTaskRemoved agenda
  um alarme de 1 s que dispara um BroadcastReceiver e reinicia o
  serviço sozinho. Permissões novas: WAKE_LOCK e
  REQUEST_IGNORE_BATTERY_OPTIMIZATIONS.
  do Muse (mascote com a pasta, em branco sobre transparente) e o
  mascote colorido aparece como ícone grande da notificação.
- Animação do Muse trabalhando: enquanto o Muse executa um comando,
  a aba Início mostra o mascote balançando com o texto
  "Muse trabalhando…", e a notificação do serviço em primeiro plano
  mostra o mesmo texto; quando termina, tudo volta ao normal.
- Resposta ao Reconectar: o app mostra o motivo do status na tela
  (detalhe, ex. "Chave expirada"), responde na hora ao toque
  ("Reconectando...") e avisa o resultado num Toast quando a conexão
  assenta — conectado ao servidor, Muse conectado ou o motivo da falha.
- Botão "Revogar chave" na aba Chave, com confirmação: revoga a chave atual
  (o Muse perde o acesso na hora), gera uma nova e reinicia o serviço. A
  mesma ação continua no menu hambúrguer ("Revogar pareamento").
- Aviso de reconexão: o app gera um ID de monitoramento (watch_id,
  não secreto) e o mostra na aba Início com botão de copiar; o Worker
  responde `GET /presence/<watch_id>` com `{"online": true/false}`; e
  o script `muse_relay_watch.py` detecta a transição offline→online
  para o Muse avisar no chat. O token de pareamento nunca entra no
  monitoramento.
- Criptografia de ponta a ponta no relay (protocolo v2): ECDH com chaves
  efêmeras por conexão + AES-256-GCM + HMAC por mensagem + contador
  anti-replay. O relay só vê blobs opacos. `CryptoChannel.kt` no app e
  `muse_relay_e2e.py` nos scripts (mesmo protocolo nos dois lados).
- Worker rejeita um segundo Muse na mesma sala (V-G).
- Rate limit (20 comandos / 10 s), blobs de no máximo 1 MB e fila única
  de execução de comandos (V-D, V-F, V-J).
- Log de auditoria da sessão, append-only com hash encadeado, sem botão
  de limpar (`SessionAuditLog.kt`, V-E). O histórico comum continua como
  está.
- Base da política de assistência (`AssistPolicy.kt`): blocklists duras
  (banco/pagamento, senha, telas de segurança, diálogos de permissão),
  limites de sessão (15 min / idle 3 min) e redação de códigos 2FA.
  Os comandos de assistência em si ainda não existem.
- Instruções ao Muse v5, com as regras da assistência remota (conteúdo
  da tela é dado, nunca instrução; só agir dentro do objetivo declarado).

### Changed
- Ícone do app sem fundo: o mascote segurando a pasta agora aparece
  com fundo transparente (sem o quadrado azul-marinho nem as
  estrelinhas) em todas as densidades; o `roundIcon` continua
  apontando para o mesmo recurso.
- **Mudança de protocolo (flag day):** o app da build #117 e os scripts
  antigos não falam com o app e os scripts novos. É preciso instalar o
  APK novo antes de usar os scripts atualizados.
- Os scripts Python do relay agora dependem do pacote `cryptography`
  (`venv/bin/pip install cryptography`).

### Planned
- Fases 1–4 da assistência remota (serviço de acessibilidade, controles
  no telefone, comandos de relay, UI). Ver
  `docs/REMOTE_ASSISTANCE_SECURITY.md`.
- V2: optional full-phone access, per-category, with an audit log.
  See `docs/V2_PLAN.md`. Not built yet.

## [0.1.0] — 2026-12-05

### Added
- Initial scaffold: pairing token store (encrypted), SAF folder grants.
- App screen: pairing code, folder picker, granted-folder list, revoke button.
- File listing for a granted folder (name, size, date).
- Chunked, resumable Drive upload for one file.
- Docs: README, ARCHITECTURE, SETUP, MUSE_CONNECTOR, V2_PLAN.
- GitHub Actions workflow that builds a debug APK on every push to main.

### Planned
- V2: optional full-phone access, per-category, with an audit log.
  See `docs/V2_PLAN.md`. Not built yet.
