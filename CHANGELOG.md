# Changelog

All notable changes to Muse Phone Bridge.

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
