# Checklist de teste — Muse Bridge

Checklist de ponta a ponta para validar cada build no celular real, antes de
considerar qualquer entrega como concluída. Marque `[x]` com data e resultado
ao executar; deixe `[ ]` no que ainda não foi testado.

Legenda: ✅ passou · ❌ falhou · ⚠️ intermitente · ⏳ pendente

## 1. Conexão e presença

- [ ] App aberto: status na aba Início mostra "Aguardando o Muse..."
- [ ] Muse conecta: status vira "Conectado ao Muse" e aparece a notificação
      "O Muse conectou ao app."
- [ ] Presença no servidor: `GET /presence/<watch_id>` devolve `{"online": true}`
- [ ] Muse desconecta: status volta para "Aguardando o Muse..."
- [ ] Reconectar no app restabelece a conexão sem precisar de chave nova

## 2. Canal criptografado (protocolo v2)

- [ ] Troca de chaves completa: o app manda sua chave pública e aceita a do Muse
- [ ] Instruções v6 recebidas pelo Muse ao conectar
- [ ] Device-info recebido (bateria %, espaço livre/total)
- [ ] Chave antiga é recusada após revogar (HMAC inválido)

## 3. Comandos de arquivo

- `exists` responde true/false corretamente — 2026-12-08 ~18:12: ❌
  (hello-ok, mas nem as instruções chegaram; timeout em 30 s)
- [ ] `count` na pasta SNES (`/storage/emulated/0/Emulador /Roms/SNES/`) → 306
- [ ] `list` pagina 100 por vez, sempre na mesma ordem de nome — 2026-12-08
  ~18:14: ❌ (timeout esperando a troca de chaves; presença virou online:false
  durante o teste — o celular desconectou do relay)
- [ ] `search` encontra arquivo pelo nome na pasta inteira

## 4. Upload ao Drive

- [ ] `upload_to_drive` de um arquivo pequeno funciona e aparece no Drive
- [ ] Upload do Final Fantasy V (1.509.788 bytes) e verificação de nome+tamanho
      no Drive — meta: 306/306 arquivos SNES na pasta SNES do Drive
- [ ] Upload com dados móveis desligado recusa com `mobile_data_not_allowed`
      (Wi-Fi apenas, salvo se o usuário liberar dados móveis na aba Drive)

## 5. Revogar pareamento

- [x] Botão "Revogar chave" na aba Chave pede confirmação, revoga a chave
      atual, gera uma nova e reinicia o serviço — 2026-12-08, testado pelo
      Jonathas: ✅ sucesso total
- [ ] A chave antiga deixa de funcionar após revogar
- [ ] A nova chave conecta normalmente

## 6. Monitoramento de reconexão

- [ ] watch_id visível na aba Início, com botão de copiar
- [ ] `muse_relay_watch.py <watch_id> <state>` detecta TRANSITION_ONLINE
- [ ] Cron de aviso criado (só notifica quando o celular volta a ficar online)

## 7. Estabilidade

- [ ] O canal fica estável por 3 conexões seguidas (sem timeout no handshake)
- [ ] Comandos respondem em menos de 5 s cada
- [ ] O app continua em segundo plano (background) sem perder a conexão
- [ ] App em segundo plano por 5 min com a tela bloqueada: presença
      continua online e um `count` responde (WakeLock + isenção de
      bateria + reinício ao fechar nos Recentes)
- [ ] Cartão "Conexão em segundo plano" na aba Início mostra
      "Protegido contra economia de bateria: sim" depois de tocar em
      "Manter sempre ativo" e confirmar no diálogo do sistema
- [ ] Arrastar o app dos Recentes reinicia o serviço sozinho: a
      conexão volta em ~1 s, sem reabrir o app

## Resultados — build #132 (2026-12-08)

- Revogar chave: ✅ (usuário testou)
- Presença: ✅ online:true em todas as verificações
- Handshake E2E: ⚠️ intermitente — funcionou às 16:34 e 17:54, falhou às
  15:27, 17:53 e 16:38 (timeout esperando a troca de chaves)
- `count` SNES: ❌ nenhuma tentativa de hoje retornou o resultado (o
  handshake completa e as instruções chegam, mas o comando não responde).
  Última tentativa 20:21: mesmo padrão (handshake ok, instruções v6,
  device-info bateria 49%, sem RESULTADO). O `count` não tem limite de
  100 — ele devolve o total da pasta (306 na última contagem que funcionou,
  build #117); o limite de 100 é só por página do `list`.
- `exists` SNES: ❌ 18:12 — hello-ok, mas nem as instruções chegaram
  (o aperto de mão completou do meu lado e depois silêncio total)
- `list` SNES: ❌ 18:14 — timeout na troca de chaves; presença virou
  online:false durante o teste (celular desconectou do relay)
- Observação: a presença caiu para online:false às ~18:14 — o app pode ter
  fechado ou o serviço caído; próximo passo do checklist é o item
  "Reconectar no app restabelece a conexão"
- Observação: durante um teste de 75 s o app mandou a troca de chaves
  DUAS vezes com a mesma chave pública — sinal de `peer-online` duplicado
  ou de dois clientes conectados; investigar antes de considerar estável.
- Upload Final Fantasy V: ⏳ bloqueado pelo item `count`
- Diagnóstico 20:57 (Histórico do app, enviado pelo Jonathas): na
  execução de organizar às 20:44 o aperto de mão completou e as
  instruções foram enviadas, mas NENHUM "Comando recebido" aparece —
  os comandos chegaram como blobs e o telefone recusou todos com
  "Blob ignorado: falha na decifragem ou replay" (20:45, 20:49, 20:57).
  Causa: a conexão do celular caiu e ele reconectou com chaves de
  sessão novas; o script do Muse continuou mandando com as chaves
  antigas, que o telefone não consegue decifrar. O `list` das 20:29
  funcionou com a mesma chave porque a conexão estava saudável.
  Correção (commit local 87af487, ainda não no GitHub): o cliente
  Python trata `peer-offline` como sinal e falha rápido, e o script
  de organizar reconecta (até 3x) e repete o comando com chaves novas;
  se um `move` falhar com "source does not exist", verifica se o
  destino já existe antes de contar como erro.
