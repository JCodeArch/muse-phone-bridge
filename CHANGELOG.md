# Changelog

All notable changes to Muse Phone Bridge.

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
