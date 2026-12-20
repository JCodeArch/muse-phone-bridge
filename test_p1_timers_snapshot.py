#!/usr/bin/env python3
"""Teste dos timers e do snapshot de diagnóstico (P1-3/P1-2).

IMPORTANTE — o que este teste prova e o que não prova: ele é um
ESPELHO fiel, em Python, da política de KeyExchangeRetryPolicy.kt,
do detalhe de ConnectionState.kt e da montagem/redação de
DiagnosticSnapshot.kt, mais simulações do Handler do
expiryChecker e do ciclo de vida do reenvio, e uma varredura das
fontes Kotlin (unicidade do post do expiryChecker, pontos de
cancelamento, ausência de leitura da chave no caminho do
snapshot). Ele prova o DESENHO: curva/teto do backoff, relação
com os TTLs da fila, cancelamentos, unicidade do timer, campos
do snapshot e ausência de segredo no texto gerado mesmo com
segredo presente no estado simulado. Ele NÃO prova o Kotlin:
sintaxe, threads reais, lifecycle do Android e o seletor de
compartilhamento só o CI e o aparelho provam. Se a política
mudar no Kotlin, este espelho precisa mudar junto — constantes
e textos são os mesmos dos dois lados de propósito.

O "token" aqui é uma string falsa conhecida, só para provar que
ela NÃO aparece no snapshot. Nenhum dado sai da máquina.

Uso: venv/bin/python test_p1_timers_snapshot.py (saída 0 = passou).
"""
import pathlib
import re
import sys

RESULTS = []
ROOT = pathlib.Path(__file__).resolve().parent
KT = ROOT / "app/src/main/java/com/jonathas/musebridge"


def check(name, cond, detail=""):
    RESULTS.append(bool(cond))
    print("%s %s%s" % ("PASS" if cond else "FAIL", name,
                       (" — " + detail) if detail and not cond else ""),
          flush=True)


# ---------------------------------------------------------------------------
# Espelho de KeyExchangeRetryPolicy.kt
# ---------------------------------------------------------------------------

def delay_before_retry_ms(retry_number):
    if retry_number <= 2:
        return 5_000
    if retry_number == 3:
        return 10_000
    if retry_number == 4:
        return 20_000
    return 30_000


def should_log_retry(retry_number):
    return 1 <= retry_number <= 3 or (
        retry_number > 0 and retry_number % 10 == 0)


# ---------------------------------------------------------------------------
# Espelho do detalhe de ConnectionState.kt (só o ramo relevante)
# ---------------------------------------------------------------------------

DETAIL_BASE_PENDING = ("Muse na sala, mas o canal criptografado "
                       "ainda não está pronto.")


def detail_pending(queued, attempt, active, next_delay_ms):
    base = DETAIL_BASE_PENDING
    if queued > 0:
        noun = "mensagem" if queued == 1 else "mensagens"
        base = "%s • %d %s aguardando envio" % (base, queued, noun)
    if not active:
        return base + " O reenvio automático parou. Toque em Reconectar."
    next_s = max(1, next_delay_ms // 1000)
    if attempt <= 0:
        return (base + " Aguardando a resposta do Muse; se ela não "
                "vier, a troca de chaves é reenviada automaticamente "
                "em até %ds." % next_s)
    return (base + " Reenviando a troca de chaves automaticamente "
            "(tentativa %d; próxima em até %ds)." % (attempt, next_s))


# ---------------------------------------------------------------------------
# Espelho de DiagnosticSnapshot.sanitize
# ---------------------------------------------------------------------------

MAX_LINE_CHARS = 240
_SECRET_PAIR = re.compile(
    r"\b(token|chave|senha|password|secret|device_id|watch_id|"
    r"session_id|goal|objetivo)\s*[:=]\s*\S+", re.I)
_URL = re.compile(r"https?://\S+", re.I)
_EMAIL = re.compile(r"[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}")
_ABS_PATH = re.compile(
    r"/(?:storage|sdcard|data|mnt|system|proc|dev|etc|var|home|root|"
    r"emulated)(?:/[^\s(),;\"'/]+(?: [^\s(),;\"'/]+)* ?(?=/))*"
    r"(?:/[^\s(),;\"'/]+)?")
_CONTENT_URI = re.compile(r"content://\S+")
_REL_PATH = re.compile(r"(?:[A-Za-z0-9._~%+\-]+/){2,}[A-Za-z0-9._~%+\-]*")
_UUID = re.compile(
    r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", re.I)
_LONG_SECRET = re.compile(r"[A-Za-z0-9_\-]{32,}")
_SIX_DIGIT = re.compile(r"\b\d{6}\b")


def sanitize(raw):
    text = _SECRET_PAIR.sub(
        lambda m: "%s=[redigido]" % re.split(r"[:=]", m.group(0))[0].strip(),
        raw)
    text = _URL.sub("[link redigido]", text)
    text = _EMAIL.sub("[e-mail redigido]", text)
    text = _CONTENT_URI.sub("[caminho redigido]", text)
    text = _ABS_PATH.sub(
        lambda m: "…/" + m.group(0).rstrip("/").rsplit("/", 1)[-1], text)
    text = _REL_PATH.sub(
        lambda m: "…/" + m.group(0).rstrip("/").rsplit("/", 1)[-1], text)
    text = _UUID.sub("[id redigido]", text)
    text = _LONG_SECRET.sub("[redigido]", text)
    text = _SIX_DIGIT.sub("[código redigido]", text)
    text = re.sub(r"\s+", " ", text).strip()
    if len(text) > MAX_LINE_CHARS:
        text = text[:MAX_LINE_CHARS - 1] + "…"
    return text


def human_duration(ms):
    if ms < 0:
        return "desconhecido"
    total = ms // 1000
    days, hours = total // 86400, (total % 86400) // 3600
    minutes, seconds = (total % 3600) // 60, total % 60
    if days > 0:
        return "%dd %dh" % (days, hours)
    if hours > 0:
        return "%dh %dmin" % (hours, minutes)
    if minutes > 0:
        return "%dmin %ds" % (minutes, seconds)
    return "%ds" % seconds


# ---------------------------------------------------------------------------
# Simulação do Handler do expiryChecker (P1-3a)
# ---------------------------------------------------------------------------

class FakeHandler:
    """Fila de posts com a semântica do Handler do Android que
    importa aqui: postDelayed empilha; removeCallbacks(r) remove
    TODAS as instâncias daquele Runnable."""

    def __init__(self):
        self.queue = []  # (runnable_id, delay_ms)

    def post_delayed(self, runnable_id, delay_ms):
        self.queue.append((runnable_id, delay_ms))

    def remove_callbacks(self, runnable_id):
        self.queue = [q for q in self.queue if q[0] != runnable_id]

    def count(self, runnable_id):
        return sum(1 for q in self.queue if q[0] == runnable_id)


class ExpirySim:
    """Uma instância do serviço com o desenho novo: schedule
    remove antes de postar; checker se reagenda pelo mesmo
    caminho; expirado não reagenda; onDestroy remove."""

    def __init__(self, handler, name):
        self.handler = handler
        self.name = name
        self.expired = False
        self.cuts = 0

    def schedule(self):
        self.handler.remove_callbacks(self.name)
        self.handler.post_delayed(self.name, 60_000)

    def on_start_command(self):
        self.schedule()

    def run_checker(self):
        # O post que disparou sai da fila antes de rodar.
        self.handler.remove_callbacks(self.name)
        if self.expired:
            self.cuts += 1
            # Não reagenda.
        else:
            self.schedule()

    def on_destroy(self):
        self.handler.remove_callbacks(self.name)


def cenario_expiry():
    # Desenho antigo (referência do defeito): post direto a cada
    # start empilha.
    h = FakeHandler()
    for _ in range(5):
        h.post_delayed("expiry", 60_000)
    check("expiry: desenho antigo empilhava (5 starts = 5 checkers)",
          h.count("expiry") == 5)

    # Desenho novo: starts repetidos na mesma instância = 1.
    h = FakeHandler()
    svc = ExpirySim(h, "expiry")
    for _ in range(5):
        svc.on_start_command()
    check("expiry: 5 starts na mesma instância = 1 checker agendado",
          h.count("expiry") == 1)
    # Reagendamento próprio mantém 1, ciclo após ciclo.
    for _ in range(10):
        svc.run_checker()
        assert h.count("expiry") == 1
    check("expiry: reagendamento próprio mantém exatamente 1", True)
    # Start no meio do ciclo (MainActivity recriada) continua 1.
    svc.on_start_command()
    svc.run_checker()
    check("expiry: start no meio do ciclo não duplica",
          h.count("expiry") == 1)
    # Expirado: corta uma vez e não reagenda.
    svc.expired = True
    svc.run_checker()
    check("expiry: expirado corta e não reagenda",
          svc.cuts == 1 and h.count("expiry") == 0)
    # Nova instância (revogação/Reconectar): a velha morre sem
    # deixar checker; a nova agenda o dela.
    h = FakeHandler()
    old = ExpirySim(h, "expiry-old")
    old.on_start_command()
    old.on_destroy()
    new = ExpirySim(h, "expiry-new")
    new.on_start_command()
    check("expiry: onDestroy remove o checker da instância morta",
          h.count("expiry-old") == 0 and h.count("expiry-new") == 1)
    # Mesmo se um caminho futuro postar duplicado, o próximo
    # schedule volta a um só (removeCallbacks remove todas).
    h.post_delayed("expiry-new", 60_000)
    h.post_delayed("expiry-new", 60_000)
    new.schedule()
    check("expiry: schedule se recupera de posts duplicados",
          h.count("expiry-new") == 1)


# ---------------------------------------------------------------------------
# Simulação do reenvio com backoff (P1-3b)
# ---------------------------------------------------------------------------

class RetrySim:
    """Espelho do ciclo de vida no RelayService: geração, fatos
    (muse_online/server_connected/ready) e cancelamentos."""

    def __init__(self):
        self.muse_online = True
        self.server_connected = True
        self.ready = False
        self.active = False
        self.attempt = 0
        self.next_delay = 0
        self.generation = 0
        self.sent_at = []      # instantes (ms) dos reenvios
        self.logged = []       # tentativas com linha no Histórico
        self.now = 0
        self.on_send_hook = None  # para simular corrida no envio

    def schedule(self):
        self.generation += 1
        self.attempt = 0
        self.active = True
        self.next_delay = delay_before_retry_ms(1)
        self._gen = self.generation
        self._fire_at = self.now + self.next_delay

    def cancel(self, reset_count):
        self.generation += 1
        self.active = False
        if reset_count:
            self.attempt = 0

    def advance_to(self, target_ms):
        """Roda os reenvios vencidos até target_ms (relógio falso)."""
        while self.active and self._fire_at <= target_ms:
            self.now = self._fire_at
            self._run_once()
        self.now = target_ms

    def _run_once(self):
        if self._gen != self.generation or not self.active:
            return
        if not self.muse_online or not self.server_connected or self.ready:
            self.active = False
            return
        self.attempt += 1
        self.next_delay = delay_before_retry_ms(self.attempt + 1)
        self.sent_at.append(self.now)
        if should_log_retry(self.attempt):
            self.logged.append(self.attempt)
        if self.on_send_hook:
            hook, self.on_send_hook = self.on_send_hook, None
            hook()
        # Reagenda só se a época continua a mesma.
        if (self._gen == self.generation and self.active
                and self.muse_online and self.server_connected
                and not self.ready):
            self._fire_at = self.now + self.next_delay
        elif self._gen == self.generation:
            self.active = False


def cenario_backoff():
    delays = [delay_before_retry_ms(n) for n in range(1, 11)]
    check("backoff: curva 5/5/10/20/30(teto) s",
          delays == [5000, 5000, 10000, 20000] + [30000] * 6,
          str(delays))
    check("backoff: teto de 30s abaixo do watchdog de 75s",
          max(delays) == 30000 < 75000)
    check("backoff: log nas 3 primeiras e a cada 10",
          [n for n in range(1, 31) if should_log_retry(n)]
          == [1, 2, 3, 10, 20, 30])

    # Sem resposta por 10 min: nunca desiste, instantes exatos.
    sim = RetrySim()
    sim.schedule()
    sim.advance_to(600_000)
    check("backoff: reenvios em 5/10/20/40/70/100/130s...",
          sim.sent_at[:7] == [5000, 10000, 20000, 40000, 70000,
                              100000, 130000],
          str(sim.sent_at[:7]))
    check("backoff: sem desistência em 10 min (segue ativo no teto)",
          sim.active and sim.attempt >= 20
          and sim.next_delay == 30000)
    # Relação com os TTLs da fila (P0-4): 3 reenvios dentro do
    # TTL curto (30s), 6 dentro do TTL comum (120s).
    check("backoff: 3 reenvios dentro do TTL de 30s da fila",
          sum(1 for t in sim.sent_at if t < 30_000) == 3)
    check("backoff: 6 reenvios dentro do TTL de 120s da fila",
          sum(1 for t in sim.sent_at if t < 120_000) == 6)
    check("backoff: Histórico não inunda (log espaçado)",
          sim.logged == [1, 2, 3, 10, 20], str(sim.logged))

    # Detalhe do status em cada fase.
    check("status: aguardando 1ª resposta diz o reenvio automático",
          "reenviada automaticamente em até 5s"
          in detail_pending(0, 0, True, 5000))
    check("status: tentando diz tentativa e próxima",
          "tentativa 4; próxima em até 30s"
          in detail_pending(0, 4, True, 30000))
    check("status: fila e reenvio coexistem no detalhe",
          "2 mensagens aguardando envio" in detail_pending(2, 4, True, 30000)
          and "tentativa 4" in detail_pending(2, 4, True, 30000))
    check("status: reenvio parado sem mudar fatos pede Reconectar",
          "Toque em Reconectar" in detail_pending(0, 4, False, 30000))
    check("status: enquanto tenta, NÃO pede Reconectar",
          "Reconectar" not in detail_pending(0, 9, True, 30000))


def cenario_cancelamentos():
    # Canal completa: para, contagem zera.
    sim = RetrySim(); sim.schedule(); sim.advance_to(12_000)
    sim.ready = True; sim.cancel(reset_count=True)
    sent = len(sim.sent_at); sim.advance_to(300_000)
    check("cancel: canal completo para o reenvio",
          not sim.active and sim.attempt == 0
          and len(sim.sent_at) == sent)
    # Muse sai da sala: para, contagem fica p/ snapshot.
    sim = RetrySim(); sim.schedule(); sim.advance_to(25_000)
    sim.muse_online = False; sim.cancel(reset_count=False)
    sent = len(sim.sent_at); sim.advance_to(300_000)
    check("cancel: peer-offline para e guarda a contagem",
          not sim.active and sim.attempt == 3
          and len(sim.sent_at) == sent)
    # Socket cai: idem.
    sim = RetrySim(); sim.schedule(); sim.advance_to(6_000)
    sim.server_connected = False; sim.cancel(reset_count=False)
    sim.advance_to(300_000)
    check("cancel: queda do socket para o reenvio",
          not sim.active and len(sim.sent_at) == 1)
    # Novo connect / expiração / revogação / shutdown: reset.
    for nome in ("connect", "expiração", "revogação", "shutdown"):
        sim = RetrySim(); sim.schedule(); sim.advance_to(25_000)
        sim.cancel(reset_count=True)
        sim.advance_to(300_000)
        check("cancel: %s para e zera a contagem" % nome,
              not sim.active and sim.attempt == 0
              and len(sim.sent_at) == 3)
    # Corrida: cancelamento DURANTE o envio não ressuscita.
    sim = RetrySim(); sim.schedule()
    sim.on_send_hook = lambda: sim.cancel(reset_count=True)
    sim.advance_to(300_000)
    check("cancel: corrida no envio não reagenda (geração)",
          not sim.active and len(sim.sent_at) == 1)
    # Fatos mudam sem cancelamento explícito: para sozinho.
    sim = RetrySim(); sim.schedule()
    sim.ready = True
    sim.advance_to(300_000)
    check("cancel: canal pronto sem cancelamento para sozinho",
          not sim.active and len(sim.sent_at) == 0)
    # Peer volta: recomeça do zero na época nova.
    sim = RetrySim(); sim.schedule(); sim.advance_to(25_000)
    sim.muse_online = False; sim.cancel(reset_count=False)
    sim.now = 100_000; sim.muse_online = True; sim.schedule()
    check("cancel: peer de volta recomeça tentativa do zero",
          sim.active and sim.attempt == 0 and sim.next_delay == 5000)


# ---------------------------------------------------------------------------
# Snapshot (P1-2): montagem espelhada + ausência de segredo
# ---------------------------------------------------------------------------

FAKE_TOKEN = "TOKENFALSO_" + "A" * 32          # 43 chars, cara de token
FAKE_WATCH_ID = "123e4567-e89b-12d3-a456-426614174000"
FAKE_SESSION_ID = "123e4567-e89b-42d3-a456-426614174001"
FAKE_GOAL = "abrir o banco e pagar o boleto secreto"
FAKE_NODE_TEXT = "Saldo da conta 123456 reais"
FAKE_EMAIL = "jonathas.exemplo@gmail.com"
FAKE_PATH = "/storage/emulated/0/Emulador/Roms/SNES/Final Fantasy V.zip"
FAKE_HASH = "a" * 64
FAKE_DRIVE_ID = "1AbCdEfGhIjKlMnOpQrStUvWxYz012345"


def build_snapshot_mirror(history, session_audit, assist_audit):
    """Espelho estrutural de DiagnosticSnapshot.build com um
    estado rico (e sujo) — os campos e limites são os mesmos."""
    out = []
    out.append("Muse Bridge — diagnóstico")
    out.append("Gerado em: 12/12/2026 23:40:00 (no aparelho, pelo usuário)")
    out.append("Versão do app: 0.1.999 (build 999)")
    out.append("Aparelho: POCO X8 Pro Max — Android 15 (API 35)")
    out.append("")
    out.append("== Conexão agora ==")
    out.append("Status: channel_pending")
    out.append("Detalhe: " + sanitize(detail_pending(2, 4, True, 30000)))
    out.append("Status atualizado há: 5s")
    out.append("Socket com o servidor: sim")
    out.append("Muse na sala: sim")
    out.append("Canal criptografado pronto: não")
    out.append("Última troca de chaves completa: 12/12/2026 23:10:00 "
               "(há 30min 0s)")
    out.append("Reenvio da troca de chaves: ativo (tentativa 4; "
               "próxima em até 30s)")
    out.append("Fila de saída: 2 mensagem(ns), 1234 bytes")
    out.append("Mensagens não entregues (acumulado no aparelho): 7")
    out.append("Última não entrega: queue_expired — "
               "12/12/2026 23:00:00 (há 40min 0s)")
    out.append("Executando comando agora: não")
    out.append("Último comando: " + sanitize("upload_to_drive " + FAKE_PATH))
    out.append("")
    out.append("== Pareamento (só validade, nunca a chave) ==")
    out.append("Expira em 2d 3h (validade de 7d 0h)")
    out.append("")
    out.append("== Aparelho ==")
    out.append("Bateria: 82%")
    out.append("Espaço livre: 40.0 GB de 256.0 GB")
    out.append("Rede: Wi-Fi")
    out.append("Protegido contra economia de bateria: sim")
    out.append("Acesso a todos os arquivos: sim; pastas liberadas: 2")
    out.append("Google Drive conectado: sim")
    out.append("Serviço de acessibilidade (ajuda na tela): ativo")
    out.append("Sessão de ajuda ativa: não")
    out.append("")
    hist = history[:100]
    out.append("== Histórico (mais recente primeiro, %d linhas) =="
               % len(hist))
    out.extend(sanitize(h) for h in hist)
    out.append("")
    sess = session_audit[-50:]
    out.append("== Auditoria de sessão (últimas %d de %d; cadeia "
               "íntegra: sim) ==" % (len(sess), len(session_audit)))
    for ts, event, detail in sess:
        d = sanitize(detail)
        out.append("%s — %s%s" % (ts, sanitize(event),
                                  " (%s)" % d if d else ""))
    out.append("")
    assist = assist_audit[-30:]
    out.append("== Auditoria de ajuda na tela (últimas %d de %d; "
               "cadeia íntegra: sim; texto da tela e ID de sessão "
               "omitidos) ==" % (len(assist), len(assist_audit)))
    for ts, cmd, pkg, result in assist:
        out.append("%s — %s em %s: %s" % (ts, sanitize(cmd),
                                          sanitize(pkg), sanitize(result)))
    out.append("")
    out.append("Omitido de propósito: chave de pareamento, IDs, "
               "e-mail, conteúdo de mensagens, texto/dump de tela, "
               "objetivo da ajuda e caminhos completos de arquivo.")
    return "\n".join(out) + "\n"


def cenario_snapshot():
    history = [
        "12/12 23:39 — Troca de chaves sem resposta; reenviando "
        "(tentativa 4).",
        "12/12 23:38 — Comando recebido: enviar arquivo ao Drive "
        "(%s)." % FAKE_PATH,
        "12/12 23:30 — Google Drive conectado (%s)." % FAKE_EMAIL,
        "12/12 23:20 — Upload falhou: jogo.zip (erro em %s, "
        "token=%s, código 123456)." % (FAKE_PATH, FAKE_TOKEN),
        "12/12 23:10 — Canal criptografado estabelecido com o Muse.",
        "12/12 23:05 — sessão %s objetivo=%s watch %s drive %s "
        "hash %s" % (FAKE_SESSION_ID, FAKE_GOAL.replace(" ", "_"),
                     FAKE_WATCH_ID, FAKE_DRIVE_ID, FAKE_HASH),
    ] + ["12/12 22:%02d — atividade de rotina número %d" % (i % 60, i)
         for i in range(120)]
    session_audit = [("12/12/2026 23:10:00", "e2e_established", ""),
                     ("12/12/2026 23:20:00", "send_queue_expired",
                      "count=2 cmds=exists=1,list=1"),
                     ("12/12/2026 23:21:00", "key_exchange_rejected",
                      "hmac inválido")] * 30
    # A auditoria de ajuda simulada NÃO carrega node_text/session:
    # é o contrato da montagem (MainActivity não os passa).
    assist_audit = [("12/12/2026 23:15:00", "assist_tap",
                     "com.android.settings", "ok")] * 40

    text = build_snapshot_mirror(history, session_audit, assist_audit)

    for campo in ("Versão do app: 0.1.999 (build 999)",
                  "Status: channel_pending",
                  "Socket com o servidor: sim",
                  "Muse na sala: sim",
                  "Canal criptografado pronto: não",
                  "Última troca de chaves completa:",
                  "Reenvio da troca de chaves: ativo (tentativa 4",
                  "Fila de saída: 2 mensagem(ns), 1234 bytes",
                  "Mensagens não entregues (acumulado no aparelho): 7",
                  "Expira em 2d 3h",
                  "Bateria: 82%",
                  "Espaço livre:",
                  "Rede: Wi-Fi",
                  "cadeia íntegra: sim",
                  "Omitido de propósito:"):
        check("snapshot: campo presente: %s" % campo[:44], campo in text)

    segredos = {
        "token falso": FAKE_TOKEN,
        "watch_id": FAKE_WATCH_ID,
        "session_id": FAKE_SESSION_ID,
        "objetivo da ajuda": "boleto secreto",
        "texto de tela": FAKE_NODE_TEXT,
        "e-mail": FAKE_EMAIL,
        "caminho completo": "/storage/emulated/0",
        "hash da cadeia": FAKE_HASH,
        "drive file id": FAKE_DRIVE_ID,
        "código de 6 dígitos": "123456",
    }
    for nome, segredo in segredos.items():
        check("snapshot: AUSENTE %s" % nome, segredo not in text)
    check("snapshot: caminho reduzido a …/nome do arquivo",
          "…/Final" in text or "…/jogo.zip" in text, text[:400])
    check("snapshot: data do histórico sobrevive à redação",
          "12/12 23:39" in text)
    check("snapshot: histórico limitado a 100 linhas",
          "(mais recente primeiro, 100 linhas)" in text)
    check("snapshot: auditoria de sessão limitada a 50",
          "últimas 50 de 90" in text)
    check("snapshot: auditoria de ajuda limitada a 30",
          "últimas 30 de 40" in text)
    size = len(text.encode("utf-8"))
    check("snapshot: tamanho típico colável no chat (< 35 KB)",
          size < 35_000, "%d bytes" % size)
    print("     (snapshot simulado: %d bytes)" % size)

    # Redação unitária.
    check("sanitize: e-mail redigido",
          sanitize("contato " + FAKE_EMAIL) == "contato [e-mail redigido]")
    check("sanitize: link com device_id redigido",
          FAKE_TOKEN not in sanitize(
              "wss://exemplo/?device_id=" + FAKE_TOKEN)
          and "device_id=[redigido]" in sanitize(
              "device_id=" + FAKE_TOKEN))
    check("sanitize: linha longa truncada em 240",
          len(sanitize("x " * 300)) <= 240)
    check("sanitize: pacote de app sobrevive (diagnóstico de recusa)",
          sanitize("com.android.settings") == "com.android.settings")
    # Revisão 2026-12-13: pasta com espaço no caminho absoluto não
    # pode vazar o resto da árvore (a regex parava no espaço).
    check("sanitize: caminho com pasta com espaço reduz ao nome",
          sanitize("em /storage/emulated/0/Minha Pasta/segredo.txt fim")
          == "em …/segredo.txt fim",
          sanitize("em /storage/emulated/0/Minha Pasta/segredo.txt fim"))
    check("sanitize: pasta com espaço no fim do nome",
          sanitize("/storage/emulated/0/Emulador /Roms/jogo.zip")
          == "…/jogo.zip")
    check("humanDuration: formatos",
          [human_duration(v) for v in (5_000, 200_000, 7_500_000,
                                       259_200_000, -1)]
          == ["5s", "3min 20s", "2h 5min", "3d 0h", "desconhecido"])


# ---------------------------------------------------------------------------
# Varredura das fontes Kotlin (contratos que o espelho não prova)
# ---------------------------------------------------------------------------

def read_kt(name):
    return (KT / name).read_text(encoding="utf-8")


def cenario_fontes():
    relay = read_kt("RelayService.kt")
    snapshot = read_kt("DiagnosticSnapshot.kt")
    main = read_kt("MainActivity.kt")
    crypto = read_kt("CryptoChannel.kt")
    policy = read_kt("KeyExchangeRetryPolicy.kt")

    posts = [m.start() for m in
             re.finditer(r"postDelayed\(expiryChecker", relay)]
    check("fonte: expiryChecker postado num único lugar",
          len(posts) == 1, "%d posts" % len(posts))
    before = relay[max(0, posts[0] - 200):posts[0]] if posts else ""
    check("fonte: removeCallbacks antes do post do expiryChecker",
          "removeCallbacks(expiryChecker)" in before)
    check("fonte: onDestroy remove o expiryChecker",
          relay.count("removeCallbacks(expiryChecker)") >= 2)
    check("fonte: sem teto antigo de 3 tentativas",
          "KEY_EXCHANGE_MAX_RETRIES" not in relay
          and "KEY_EXCHANGE_RETRY_MS" not in relay)
    check("fonte: política de backoff com teto de 30s",
          "MAX_DELAY_MS = 30_000L" in policy
          and "FIRST_DELAY_MS = 5_000L" in policy)
    cancels = relay.count("cancelKeyExchangeRetry(")
    check("fonte: cancelamentos do reenvio em todos os caminhos "
          "(>=8 chamadas)", cancels >= 9, "%d chamadas" % cancels)
    for trecho, nome in (
            ("cancelKeyExchangeRetry(resetCount = true)\n                "
             "AssistSession.end", "expiração no checker/handleCommand"),
            ("cancelKeyExchangeRetry(resetCount = false)\n                        "
             "updateConnectionStatus", "queda do socket")):
        check("fonte: cancelamento em %s" % nome, trecho in relay)
    check("fonte: snapshot não lê chave nem PairingStore",
          ".token(" not in snapshot and "PairingStore(" not in snapshot)
    share = main[main.index("private fun shareDiagnostic"):]
    share = share[:share.index("\n    /** Revoga")]
    check("fonte: shareDiagnostic não chama token()",
          ".token(" not in share)
    check("fonte: shareDiagnostic não passa nodeText/sessionId",
          "it.nodeText" not in share and "it.sessionId" not in share
          and "AssistSession.goal" not in share
          and "AssistSession.sessionId" not in share)
    check("fonte: menu tem Compartilhar diagnóstico",
          '"Compartilhar diagnóstico"' in main
          and "Intent.ACTION_SEND" in main)
    check("fonte: timestamp da troca só no sucesso",
          crypto.index("ready = true")
          < crypto.index("lastCompletedElapsedMs = elapsedMs"))
    undelivered = len(re.findall(r"registerUndelivered\(\s*this,", relay))
    check("fonte: contador de não entregues nos pontos de perda",
          undelivered == 6, "%d pontos" % undelivered)
    # Revisão adversarial 2026-12-13 (frente serviço/notificações).
    watch = read_kt("WatchId.kt")
    # 2026-12-20: ID derivado do ANDROID_ID; leitura cifrada que
    # falha cai para epoca 0 / fallback aleatorio, nunca quebra.
    check("fonte: WatchId derivado com fallback se leitura cifrada "
          "falhar (não só a abertura)",
          "storedRandomId" in watch
          and watch.count("catch (_: Exception)") >= 2)
    pairing = read_kt("PairingStore.kt")
    check("fonte: PairingStore serializa token/expiração entre "
          "instâncias (lock estático)",
          "companion object" in pairing
          and pairing.count("synchronized(lock)") >= 4)
    activity = read_kt("ActivityLog.kt")
    check("fonte: ActivityLog.redact mata newline e sequência longa "
          "com cara de chave",
          "\\\\r\\\\n" in activity and "{40,}" in activity)
    check("fonte: snapshot sem serviço diz desconhecido, não 'não'",
          "desconhecido (serviço não rodou neste processo)" in snapshot)
    check("fonte: snapshot chama pasta escolhida de atalho (F-05)",
          "pastas escolhidas (atalhos" in snapshot
          and "pastas liberadas" not in snapshot)
    check("fonte: nenhum 'relay' novo em texto de usuário do snapshot",
          "relay" not in snapshot.lower().split("como relaywatchdog")[0]
          .split("snapshot de diagnóstico")[1])


def main():
    for cenario in (cenario_expiry, cenario_backoff,
                    cenario_cancelamentos, cenario_snapshot,
                    cenario_fontes):
        try:
            cenario()
        except BaseException as exc:  # noqa: BLE001
            check("%s sem exceção inesperada" % cenario.__name__, False,
                  "%s: %s" % (type(exc).__name__, exc))
    ok = all(RESULTS) and bool(RESULTS)
    print("\nRESULTADO: %s (%d/%d checks)"
          % ("PASS" if ok else "FAIL", sum(RESULTS), len(RESULTS)),
          flush=True)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
