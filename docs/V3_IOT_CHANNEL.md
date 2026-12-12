# V3 — Canal único e criptografado Muse ↔ Muse Bridge (IoT)

Melhoria da ideia do Jonathas (2026-12-06): servidor-cliente por um canal
único e criptografado, sem Drive como intermediário e sem o app mandar
nada sozinho.

## O problema que isso resolve

Hoje o Muse não consegue falar com o celular: o celular está atrás de
NAT, o app do Muse não tem comando de arquivos, e o Bridge não tem como
receber um pedido do Muse. O canal resolve isso: o Bridge abre uma
conexão de saída para um servidor de relay e fica escutando; o Muse
manda o comando por esse relay, e o Bridge responde pelo mesmo canal.

## Arquitetura

```
Muse (nuvem) ──TLS──> Relay (servidor) ──TLS──> Muse Bridge (celular)
   │                        │                         │
   │  comando criptografado │  só encaminha blobs     │  executa no
   │  de ponta a ponta      │  opacos, não lê nada    │  diretório
   │                        │                         │  liberado
   └──────── arquivo volta pelo mesmo canal ──────────┘
   Muse faz o upload para o Drive com a própria conta.
```

## 1. Canal único por aparelho

- Um canal por pareamento, identificado por um `device_id` aleatório.
- Transporte: WebSocket seguro (WSS) ou MQTT sobre TLS. O Bridge
  sempre inicia a conexão (saída), então não precisa abrir porta nem
  depender de IP do celular.
- O servidor é só um relay: ele encaminha mensagens entre Muse e o
  aparelho daquele canal. Ele nunca guarda arquivos.

## 2. Criptografia de ponta a ponta

- Na hora do pareamento, o app mostra um QR code com uma chave pública.
  O Muse lê o QR e os dois derivam uma chave secreta compartilhada
  (ECDH). A partir daí, cada comando e cada arquivo é cifrado com
  AES-256-GCM com essa chave.
- O relay vê apenas blobs cifrados: ele não lê o nome do arquivo, o
  diretório, nem o conteúdo.
- Cada mensagem tem um `nonce` único e um contador, para impedir
  replay (reenviar um comando antigo não funciona).

## 3. Pareamento e revogação

O pareamento não depende só do QR code — ele é só uma das formas,
porque QR exige câmera, proximidade e tela legível, e isso limita.
São três formas, todas gerando a mesma chave secreta:

1. **QR code** — o app mostra o QR, o Muse lê e deriva a chave.
2. **Código de 6 dígitos** — o app mostra um código curto na tela;
   o usuário digita o código aqui no chat, e o Muse deriva a mesma
   chave a partir dele. Funciona sem câmera e à distância.
3. **Link de pareamento** — o app gera um link
   `musebridge://pair?token=...` que o usuário pode abrir ou colar
   no chat; o Muse usa o token do link para derivar a chave.

- Token de 256 bits guardado criptografado no celular.
- Revogar no app apaga a chave: o canal morre na hora e comandos
  antigos passam a ser rejeitados.
- A chave pode ser rodada (trocada) sem reinstalar o app.

## 4. Comandos (allowlist, nada fora dela)

Só estes comandos existem, e só em diretórios que o usuário liberou:

- `count(path)` — quantos arquivos há num diretório.
- `list(path)` — nome, tamanho e data dos arquivos.
- `exists(path)` — se um arquivo existe.
- `send(path)` — o Bridge envia o arquivo ao Muse, em pedaços.
- `upload_to(path, drive_folder_id)` — o Bridge envia o arquivo ao
  Muse e o Muse sobe para a pasta do Drive indicada. O Bridge nunca
  recebe credencial do Drive, só o ID da pasta de destino.

Proteções: o Bridge rejeita `..` e caminhos fora dos diretórios
liberados, rejeita comandos sem assinatura válida e registra tudo
num log de auditoria dentro do app (o que foi pedido, quando, e se
foi atendido).

## 5. Transferência de arquivos

- Em pedaços de 256 KB, cada um com SHA-256, para retomar de onde
  parou se a conexão cair.
- O Muse confirma cada pedaço; no fim, confere o hash do arquivo
  inteiro antes de subir ao Drive.
- Limite por comando e cancelamento a qualquer momento, pelo app ou
  pelo Muse.
- Arquivos grandes não passam pela memória do celular de uma vez:
  são lidos e enviados em fluxo (streaming).

## 6. Acordar o app quando o Muse chama

- O Bridge mantém a conexão WSS viva com heartbeat a cada 30 s e
  reconexão com espera crescente.
- Se o Android matar o app, uma notificação push silenciosa (FCM)
  acorda o Bridge para reconectar. O push carrega só "há um comando
  esperando", nenhum dado do arquivo.

## 7. Aprovação do usuário

- O Muse sempre pede permissão ao usuário no chat antes de acessar
  um diretório novo, como já acontece hoje.
- No app, cada pedido aparece numa notificação; para diretórios já
  liberados, o Bridge atende sozinho; para um diretório novo, ele
  espera o usuário tocar em "Permitir" no celular.
- O usuário pode desligar o canal a qualquer momento no app, sem
  desinstalar nada.

## 8. O que o Muse envia, e o que nunca envia

- O Muse envia: o comando, o caminho, e o destino (por exemplo, o
  ID da pasta "Eden Emulador" no Drive).
- O Muse nunca envia: senha, token do Drive ou credencial ao Bridge.
  O upload ao Drive é feito pelo Muse, com a conta dele, depois de
  receber o arquivo pelo canal criptografado.

## Passos para construir

1. Relay WSS mínimo (um servidor pequeno, com salas por `device_id`).
2. Pareamento por QR code, código de 6 dígitos ou link — os três
   derivam a mesma chave (ECDH + AES-GCM).
3. Protocolo de comandos em JSON cifrado (`count`, `list`, `exists`,
   `send`, `upload_to`).
4. Transferência em pedaços com hash e retomada.
5. Push silencioso para acordar o Bridge + log de auditoria no app.
6. Teste de ponta a ponta: Muse pede a contagem da pasta do Eden,
   o Bridge responde, e o Muse sobe um arquivo de teste ao Drive.

## O que fica fora, de propósito

- Nada de Drive como mensageiro: o Drive só recebe o arquivo no fim,
  pelo Muse.
- Nada de servidor de terceiro lendo arquivos: o relay só encaminha
  blobs cifrados.
- Nada de acesso sem pareamento: sem a chave do QR code, o canal não
  existe.
