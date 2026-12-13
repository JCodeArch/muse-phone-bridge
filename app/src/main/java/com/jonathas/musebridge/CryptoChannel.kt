package com.jonathas.musebridge

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Criptografia de ponta a ponta do canal com o relay (protocolo v3,
 * Fase B de segurança: F-03/F-04/F-13). Espelho, no app, de
 * `muse_relay_e2e.py` — as constantes, os layouts de bytes e as
 * strings de domínio são idênticos nos dois lados; mudar um sem o
 * outro quebra o canal.
 *
 * Desenho (docs/V3_IOT_CHANNEL.md, adaptado ao pareamento que existe
 * de fato — token colado no chat, e não QR):
 *
 * - O token de pareamento é um segredo de 256 bits compartilhado fora
 *   da banda. Ele é a RAIZ DE AUTENTICAÇÃO, nunca a chave de cifra:
 *   o relay vê o token na URL do WSS, então qualquer coisa derivada
 *   só dele seria legível pelo relay. O token nunca é registrado.
 * - A cada conexão, os dois lados geram um par de chaves EC P-256
 *   efêmero E um nonce de época de 32 bytes. A troca de chaves v3
 *   carrega papel, chave pública, nonce de época e as versões
 *   suportadas [3, 2], autenticados por hmac_v3 (chave derivada da
 *   authKey com domínio próprio). Ela também carrega o campo legado
 *   hmac = HMAC(authKey, pub), que é o único campo que um par v2
 *   (build #194 / scripts antigos) confere — é todo o mecanismo de
 *   transição, ver "Compatibilidade" abaixo.
 * - F-03 (replay por re-handshake): aceitar uma troca NUNCA zera os
 *   contadores com as mesmas chaves. O canal lembra o fingerprint de
 *   cada época do par aceita na sua vida: reenvio da época ATUAL
 *   (retry legítimo, P1-3) é no-op idempotente que não muda chave
 *   nem contador; reenvio de época ANTIGA é recusado. Época nova
 *   exige chave pública nova ou nonce de época novo, o que muda o
 *   transcript do HKDF e portanto todas as chaves da sessão —
 *   envelopes de épocas antigas nunca voltam a decifrar. Contador
 *   só zera junto com chave genuinamente nova.
 * - F-04 (direção/papel): chaves de sessão, AAD do GCM, HMAC do
 *   envelope e HMAC da troca são amarrados à direção/papel
 *   (phone-to-muse != muse-to-phone). O papel do par é conferido, a
 *   nossa própria chave pública refletida é recusada, e um envelope
 *   que nós enviamos refletido de volta é recusado por hash (esta
 *   última checagem também protege sessões legadas v2, onde as
 *   chaves são compartilhadas).
 * - F-13 (higiene): HKDF-SHA256 com o transcript (chaves públicas,
 *   papéis e nonces de época dos dois lados) como salt e em cada
 *   info, em vez de KDF de um hash; nonce GCM determinístico
 *   derivado de uma base por direção XOR o contador seq (único por
 *   chave por construção), com teto duro de mensagens por época;
 *   chaves de sessão zeradas ao trocar de época ou descartar o
 *   canal (a chave privada efêmera não é zerável pela API do JCA —
 *   a garantia é não persistir e soltar a referência com o canal).
 * - Envelope v3: seq_be8 || AES-256-GCM(encKey_dir, nonce_dir(seq),
 *   outer, aad="muse-bridge-e2e-v3:<dir>"). O outer é o JSON
 *   {"v": 3, "seq": N, "hmac": "...", "msg": "<JSON interno>"},
 *   com o HMAC sobre entrada enquadrada (domínio, direção, seq,
 *   msg). Anti-replay: seq monotônico por direção, rejeita
 *   seq <= último visto, HMAC verificado ANTES do seq para um seq
 *   forjado não travar o contador.
 * - Limite de blob: 1 MB decodificado (V-J).
 *
 * Compatibilidade (transição da build #194, ADR-05): um par v2 só lê
 * pub/hmac da troca e ignora os campos extras v3 (verificado no
 * CryptoChannel da #194 e no muse_relay_e2e.py antigo), então a
 * mensagem com HMAC duplo faz as quatro combinações convergirem:
 * novo x novo negocia v3; novo x #194 e #194 x novo negociam legado
 * v2 explicitamente (negotiatedVersion/lastRejectReason expõem o
 * estado; nunca silencioso por desenho, nunca texto puro); #194 x
 * atual continua v2. Regras anti-downgrade: mensagem v3 com
 * hmac_v3 inválido é recusada inteira (sem cair para o hmac legado
 * dentro da mesma mensagem) e, uma vez que o par anunciou v3 neste
 * canal, troca v2 dele é recusada. O resíduo é a direção de entrada
 * do par legado, que só a atualização do app fecha, e um atacante
 * removendo os campos v3 da primeira troca de um canal novo, que
 * cai em modo legado mas ainda enfrenta as mitigações unilaterais
 * F-03/F-04 acima neste lado. Não há fallback em claro em nenhum
 * caminho.
 *
 * Uma instância vale para UMA conexão: o RelayService cria uma nova
 * a cada connect() e a descarta na desconexão. O PairingStore não
 * precisou mudar: o token continua sendo a raiz de autenticação e
 * nada de chave é persistido.
 */
class CryptoChannel {

    companion object {
        const val PROTOCOL_VERSION = 3
        const val LEGACY_PROTOCOL_VERSION = 2
        const val MAX_BLOB_BYTES = 1_048_576

        // Tetos por época (F-13): o nonce GCM determinístico é único
        // enquanto o seq não repete sob a mesma chave; o teto fica
        // muito abaixo do limite de invocações do GCM determinístico
        // (2^32) e do seq de 64 bits. Atingir o teto exige época
        // nova — falhar fechado, nunca reusar nonce/seq.
        private const val MAX_MESSAGES_PER_EPOCH = 2_147_483_647L

        // Memória de épocas aceitas e de envelopes enviados
        // (F-03/F-04): só quem tem o token cria época nova, então o
        // crescimento é o ritmo legítimo de reconexão do par; os
        // tetos são fail-closed (recusar época nova / envio) em vez
        // de esquecer uma época antiga, porque esquecer reabriria o
        // replay dela sob o mesmo par efêmero local.
        private const val MAX_SEEN_EPOCHS = 100_000
        private const val MAX_SENT_ENVELOPE_HASHES = 262_144
        private const val EPOCH_NONCE_BYTES = 32

        // AAD do envelope legado v2 (só para falar com a build
        // #194/scripts antigos na transição). O v3 usa AAD por
        // direção, ver aad().
        private const val LEGACY_AAD = "muse-bridge-e2e-v1"

        private const val OWN_ROLE = "phone"
        private const val PEER_ROLE = "muse"

        private val secureRandom = SecureRandom()

        // Prefixo canônico SPKI (DER) de uma chave pública EC P-256:
        // SEQUENCE { SEQUENCE { OID ecPublicKey, OID prime256v1 },
        // BIT STRING 0x04 || X(32) || Y(32) } = 91 bytes. Exigir a
        // forma canônica fecha o bypass de re-codificar o mesmo
        // ponto de outro jeito para fugir do fingerprint de época
        // já vista. Hex: 3059301306072a8648ce3d020106082a8648ce3d
        // 03010703420004.
        private val P256_SPKI_PREFIX = intArrayOf(
            0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2a, 0x86, 0x48, 0xce,
            0x3d, 0x02, 0x01, 0x06, 0x08, 0x2a, 0x86, 0x48, 0xce, 0x3d,
            0x03, 0x01, 0x07, 0x03, 0x42, 0x00, 0x04
        ).map { it.toByte() }.toByteArray()
        private const val P256_SPKI_BYTES = 91

        /** base64url sem padding (o mesmo formato dos scripts Python). */
        fun b64encode(data: ByteArray): String =
            Base64.encodeToString(
                data, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
            )

        fun b64decode(s: String): ByteArray {
            // O decodificador do Android aceita entrada sem padding,
            // mas completar o padding deixa o comportamento explícito.
            val padded = s + "=".repeat((4 - s.length % 4) % 4)
            return Base64.decode(padded, Base64.URL_SAFE)
        }

        private fun sha256(data: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(data)

        private fun sha256(domain: String, secret: ByteArray): ByteArray {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(domain.toByteArray(Charsets.UTF_8))
            md.update(secret)
            return md.digest()
        }

        private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(data)
        }

        /** Enquadramento sem ambiguidade: cada campo vai como
         *  comprimento u32 big-endian + bytes. Sem isso, concatenar
         *  campos de tamanho variável permitiria colisões de
         *  fronteira entre transcript/HMACs diferentes. */
        private fun frame(vararg fields: ByteArray): ByteArray {
            var total = 0
            for (field in fields) total += 4 + field.size
            val out = ByteBuffer.allocate(total)
            for (field in fields) {
                out.putInt(field.size)
                out.put(field)
            }
            return out.array()
        }

        /** HKDF-SHA256 (RFC 5869) manual, espelho fiel do
         *  muse_relay_e2e.py (o Android não expõe HKDF em todas as
         *  APIs suportadas). O PRK é zerado antes de voltar. */
        private fun hkdfSha256(
            ikm: ByteArray,
            salt: ByteArray,
            info: ByteArray,
            length: Int
        ): ByteArray {
            val effectiveSalt = if (salt.isEmpty()) ByteArray(32) else salt
            val prk = hmacSha256(effectiveSalt, ikm)
            try {
                val out = ByteArray(length)
                var block = ByteArray(0)
                var offset = 0
                var counter = 1
                while (offset < length) {
                    val mac = Mac.getInstance("HmacSHA256")
                    mac.init(SecretKeySpec(prk, "HmacSHA256"))
                    mac.update(block)
                    mac.update(info)
                    mac.update(counter.toByte())
                    block = mac.doFinal()
                    val take = minOf(block.size, length - offset)
                    System.arraycopy(block, 0, out, offset, take)
                    offset += take
                    counter++
                }
                return out
            } finally {
                prk.fill(0)
            }
        }

        private fun direction(senderRole: String): String =
            if (senderRole == "phone") "phone-to-muse" else "muse-to-phone"

        private fun aad(senderRole: String): ByteArray =
            ("muse-bridge-e2e-v3:" + direction(senderRole))
                .toByteArray(Charsets.UTF_8)

        private fun isCanonicalP256Pub(pub: ByteArray): Boolean =
            pub.size == P256_SPKI_BYTES &&
                pub.copyOfRange(0, P256_SPKI_PREFIX.size)
                    .contentEquals(P256_SPKI_PREFIX)

        /** Chave que autentica a troca de chaves: derivada do token
         *  de pareamento (que só o Muse e o telefone conhecem).
         *  Mantida byte a byte: a sessão de assistência deriva a
         *  chave dela desta mesma authKey (AssistSession). */
        fun authKey(token: String): ByteArray =
            sha256("muse-bridge-auth-v1", token.toByteArray(Charsets.UTF_8))
    }

    private val keyPair: KeyPair = run {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        gen.generateKeyPair()
    }

    /** Nonce da época local: frescor que entra no transcript e no
     *  HMAC da troca. Novo a cada CryptoChannel (cada conexão). */
    private val epochNonce: ByteArray =
        ByteArray(EPOCH_NONCE_BYTES).also { secureRandom.nextBytes(it) }

    @Volatile
    var ready: Boolean = false
        private set

    /** Versão negociada nesta época: 0 = ainda não negociado,
     *  2 = legado (build #194/scripts antigos), 3 = atual. Exposto
     *  para o RelayService poder registrar o modo legado de forma
     *  explícita (legado nunca silencioso). */
    @Volatile
    var negotiatedVersion: Int = 0
        private set

    /** Motivo da última troca recusada ("hmac", "downgrade",
     *  "replay_epoch", "role", "reflection", "malformed", ...),
     *  sem nenhum segredo. Null após uma troca aceita. */
    @Volatile
    var lastRejectReason: String? = null
        private set

    /** True quando a última troca aceita foi reenvio da época atual
     *  (retry): nenhum contador zerou e nenhuma chave mudou. */
    @Volatile
    var lastCompleteWasDuplicate: Boolean = false
        private set

    /** Pin anti-downgrade: uma vez que o par anunciou v3 neste
     *  canal, troca v2 dele é recusada. */
    private var peerAnnouncedV3: Boolean = false

    /** Quando a última troca de chaves completou neste canal
     *  (P1-2, observabilidade): relógio monotônico
     *  (elapsedRealtime, para idade sem sofrer ajuste de relógio)
     *  e relógio de parede (para leitura humana no snapshot de
     *  diagnóstico). -1 = nunca completou. Só metadado de tempo:
     *  não toca em chave, seq nem em nada da criptografia. Quem
     *  fornece os instantes é o RelayService, para este arquivo
     *  não depender de SystemClock. @Volatile porque a escrita é
     *  na thread do OkHttp (conclusão da troca) e a leitura é na
     *  main (montagem do snapshot). Reenvio da mesma época (retry)
     *  não atualiza: não completou época nova. */
    @Volatile
    var lastCompletedElapsedMs: Long = -1L
        private set

    @Volatile
    var lastCompletedWallMs: Long = -1L
        private set

    private var outEncKey: ByteArray? = null
    private var inEncKey: ByteArray? = null
    private var outMacKey: ByteArray? = null
    private var inMacKey: ByteArray? = null
    private var outNonceBase: ByteArray? = null
    private var inNonceBase: ByteArray? = null
    private var outSeq: Long = 0
    private var lastInSeq: Long = 0
    private val seenEpochs = HashSet<String>()
    private var currentEpoch: String? = null
    private val sentEnvelopeHashes = HashSet<String>()
    private var discarded: Boolean = false

    private fun zeroSessionKeys() {
        outEncKey?.fill(0); outEncKey = null
        inEncKey?.fill(0); inEncKey = null
        outMacKey?.fill(0); outMacKey = null
        inMacKey?.fill(0); inMacKey = null
        outNonceBase?.fill(0); outNonceBase = null
        inNonceBase?.fill(0); inNonceBase = null
    }

    /** Descarta o canal: zera as chaves de sessão e recusa uso
     *  futuro. O RelayService cria um CryptoChannel novo a cada
     *  connect(); chamar discard() no canal substituído é a fiação
     *  que falta nele (hoje o canal velho só perde a referência). */
    @Synchronized
    fun discard() {
        zeroSessionKeys()
        sentEnvelopeHashes.clear()
        ready = false
        negotiatedVersion = 0
        discarded = true
    }

    private fun keyExchangeMac(
        auth: ByteArray,
        role: String,
        pub: ByteArray,
        nonce: ByteArray,
        versions: String
    ): ByteArray {
        // Chave própria para a troca v3, derivada da authKey com
        // domínio separado: a authKey também deriva a chave de
        // sessão da assistência, e os usos não podem se confundir.
        val key = hmacSha256(
            auth,
            "muse-bridge-key-exchange-auth-v3".toByteArray(Charsets.UTF_8)
        )
        try {
            return hmacSha256(
                key,
                frame(
                    "muse-bridge-key-exchange-v3".toByteArray(Charsets.UTF_8),
                    role.toByteArray(Charsets.UTF_8),
                    pub,
                    nonce,
                    versions.toByteArray(Charsets.UTF_8)
                )
            )
        } finally {
            key.fill(0)
        }
    }

    /** Mensagem de troca de chaves (texto, não cifrada: são só a
     *  chave pública, o nonce de época e HMACs que provam posse do
     *  token). HMAC duplo: hmac_v3 para o par novo, o campo hmac
     *  legado para a build #194 conferir e ignorar o resto. */
    @Synchronized
    fun keyExchangeMessage(token: String): JSONObject {
        check(!discarded) { "canal E2E descartado (discard)" }
        val pub = keyPair.public.encoded
        val auth = authKey(token)
        try {
            val legacyMac = hmacSha256(auth, pub)
            val macV3 = keyExchangeMac(auth, OWN_ROLE, pub, epochNonce, "3,2")
            return JSONObject().apply {
                put("v", PROTOCOL_VERSION)
                put("type", "key-exchange")
                put("role", OWN_ROLE)
                put("pub", b64encode(pub))
                put("nonce", b64encode(epochNonce))
                put("versions", JSONArray(listOf(3, 2)))
                put("hmac", b64encode(legacyMac))
                put("hmac_v3", b64encode(macV3))
            }
        } finally {
            auth.fill(0)
        }
    }

    private fun reject(reason: String): Boolean {
        lastRejectReason = reason
        lastCompleteWasDuplicate = false
        return false
    }

    /** Verifica a troca do Muse e deriva as chaves da época.
     *  Devolve true em dois casos: época nova aceita (chaves novas,
     *  contadores zerados JUNTO com as chaves) ou reenvio da época
     *  atual (retry legítimo: no-op idempotente, nada muda — nem o
     *  metadado de conclusão). Época antiga já vista, papel errado,
     *  a nossa própria chave refletida, HMAC inválido ou downgrade
     *  v2 após anúncio v3 devolvem false sem tocar na sessão
     *  vigente; o motivo fica em lastRejectReason.
     *  [elapsedMs]/[wallMs] são os instantes da conclusão, só para
     *  o metadado de observabilidade (ver lastCompletedElapsedMs). */
    @Synchronized
    fun completeKeyExchange(
        obj: JSONObject,
        token: String,
        elapsedMs: Long,
        wallMs: Long
    ): Boolean {
        return try {
            completeKeyExchangeChecked(obj, token, elapsedMs, wallMs)
        } catch (_: Exception) {
            reject("malformed")
        }
    }

    private fun completeKeyExchangeChecked(
        obj: JSONObject,
        token: String,
        elapsedMs: Long,
        wallMs: Long
    ): Boolean {
        if (discarded) return reject("malformed")
        if (obj.optString("type") != "key-exchange") {
            return reject("malformed")
        }
        val version = obj.get("v") as? Int ?: return reject("version")
        if (version != LEGACY_PROTOCOL_VERSION &&
            version != PROTOCOL_VERSION
        ) {
            return reject("version")
        }
        // Papel conferido sempre (F-04): no legado o HMAC não cobre
        // o papel, mas recusar papel errado e a nossa própria chave
        // fecha a reflexão da troca mesmo na sessão v2.
        if (obj.optString("role") != PEER_ROLE) return reject("role")
        val pub = b64decode(obj.getString("pub"))
        if (!isCanonicalP256Pub(pub)) return reject("pub")
        if (pub.contentEquals(keyPair.public.encoded)) {
            return reject("reflection")
        }

        val auth = authKey(token)
        try {
            val nonce: ByteArray?
            val fingerprint: String
            if (version == PROTOCOL_VERSION) {
                val peerNonce = b64decode(obj.getString("nonce"))
                if (peerNonce.size != EPOCH_NONCE_BYTES) {
                    return reject("nonce")
                }
                val versions = obj.getJSONArray("versions")
                val versionList = ArrayList<Int>()
                for (i in 0 until versions.length()) {
                    val item = versions.get(i) as? Int
                        ?: return reject("versions")
                    versionList.add(item)
                }
                if (versionList.isEmpty() || 3 !in versionList ||
                    versionList.any { it != 2 && it != 3 } ||
                    versionList.toSet().size != versionList.size
                ) {
                    return reject("versions")
                }
                val expected = keyExchangeMac(
                    auth, PEER_ROLE, pub, peerNonce,
                    versionList.joinToString(",")
                )
                // hmac_v3 inválido recusa a mensagem inteira: nada
                // de cair para o hmac legado dentro da mesma
                // mensagem.
                if (!MessageDigest.isEqual(
                        expected, b64decode(obj.getString("hmac_v3"))
                    )
                ) {
                    return reject("hmac")
                }
                // O pin anti-downgrade só liga quando a época v3
                // é ACEITA (instalação abaixo): troca autenticada
                // mas recusada (replay de época antiga, ponto
                // inválido, teto) não pode envenenar o pin e
                // prender o canal recusando o re-handshake
                // legítimo seguinte.
                nonce = peerNonce
                fingerprint = b64encode(
                    sha256(
                        frame(
                            "muse-bridge-epoch-v3"
                                .toByteArray(Charsets.UTF_8),
                            PEER_ROLE.toByteArray(Charsets.UTF_8),
                            pub,
                            peerNonce
                        )
                    ).copyOfRange(0, 16)
                )
            } else {
                // Legado v2: campos v3 presentes numa mensagem v2
                // são ambiguidade, não compatibilidade — recusar.
                if (obj.has("nonce") || obj.has("hmac_v3")) {
                    return reject("malformed")
                }
                if (peerAnnouncedV3 ||
                    negotiatedVersion == PROTOCOL_VERSION
                ) {
                    return reject("downgrade")
                }
                val expected = hmacSha256(auth, pub)
                if (!MessageDigest.isEqual(
                        expected, b64decode(obj.getString("hmac"))
                    )
                ) {
                    return reject("hmac")
                }
                nonce = null
                // Fingerprint legado sobre a coordenada X, não
                // sobre a pub inteira: o ponto negado -P tem o
                // mesmo X, deriva o mesmo segredo ECDH e as mesmas
                // chaves legadas — com fingerprint distinto ele
                // zeraria os contadores com as mesmas chaves e o
                // envelope antigo reexecutaria (F-03). P e -P são
                // a mesma época legada (duplicate). No v3 o
                // transcript inclui a pub inteira e separa.
                fingerprint = b64encode(
                    sha256(
                        frame(
                            "muse-bridge-epoch-v2"
                                .toByteArray(Charsets.UTF_8),
                            PEER_ROLE.toByteArray(Charsets.UTF_8),
                            pub.copyOfRange(
                                P256_SPKI_PREFIX.size,
                                P256_SPKI_PREFIX.size + 32
                            )
                        )
                    ).copyOfRange(0, 16)
                )
            }

            if (fingerprint == currentEpoch) {
                // Retry da época atual (P1-3): convergir sem zerar
                // contador nem trocar chave — é aqui que o F-03
                // morria antes, quando o reenvio resetava o
                // anti-replay.
                lastRejectReason = null
                lastCompleteWasDuplicate = true
                return true
            }
            if (fingerprint in seenEpochs) return reject("replay_epoch")
            if (seenEpochs.size >= MAX_SEEN_EPOCHS) {
                return reject("epoch_limit")
            }

            val peerKey = KeyFactory.getInstance("EC")
                .generatePublic(X509EncodedKeySpec(pub))
            // Re-codificação canônica: o mesmo ponto em outra
            // codificação não pode fugir do fingerprint nem derivar
            // o mesmo segredo com outra identidade de época.
            if (!peerKey.encoded.contentEquals(pub)) return reject("pub")
            val agreement = KeyAgreement.getInstance("ECDH")
            agreement.init(keyPair.private)
            agreement.doPhase(peerKey, true)
            val shared = agreement.generateSecret()
            try {
                if (shared.size != 32 || shared.all { it == 0.toByte() }) {
                    return reject("pub")
                }
                val keys = if (version == PROTOCOL_VERSION) {
                    deriveV3Keys(shared, pub, nonce!!)
                } else {
                    // Legado v2, byte a byte como a build #194
                    // deriva: enc/mac compartilhados nos dois
                    // sentidos (cópias separadas para zerar sem
                    // alias).
                    val enc = sha256("muse-bridge-enc-v1", shared)
                    val mac = sha256("muse-bridge-mac-v1", shared)
                    arrayOf<ByteArray?>(
                        enc, enc.copyOf(), mac, mac.copyOf(), null, null
                    )
                }
                // Época nova: zera as chaves antigas antes de
                // instalar as novas e só então zera os contadores.
                zeroSessionKeys()
                sentEnvelopeHashes.clear()
                outEncKey = keys[0]
                inEncKey = keys[1]
                outMacKey = keys[2]
                inMacKey = keys[3]
                outNonceBase = keys[4]
                inNonceBase = keys[5]
                outSeq = 0
                lastInSeq = 0
                seenEpochs.add(fingerprint)
                currentEpoch = fingerprint
                negotiatedVersion = version
                // Época v3 aceita: daqui em diante, troca v2
                // deste par é downgrade e é recusada.
                if (version == PROTOCOL_VERSION) {
                    peerAnnouncedV3 = true
                }
                ready = true
                lastRejectReason = null
                lastCompleteWasDuplicate = false
                lastCompletedElapsedMs = elapsedMs
                lastCompletedWallMs = wallMs
                return true
            } finally {
                shared.fill(0)
            }
        } finally {
            auth.fill(0)
        }
    }

    /** HKDF-SHA256 com transcript: papéis, chaves públicas e nonces
     *  de época dos dois lados, sempre na ordem phone-depois-muse
     *  para os dois lados derivarem igual. Devolve
     *  [outEnc, inEnc, outMac, inMac, outNonceBase, inNonceBase]. */
    private fun deriveV3Keys(
        shared: ByteArray,
        peerPub: ByteArray,
        peerNonce: ByteArray
    ): Array<ByteArray?> {
        val transcript = frame(
            "muse-bridge-transcript-v3".toByteArray(Charsets.UTF_8),
            "phone".toByteArray(Charsets.UTF_8),
            keyPair.public.encoded,
            epochNonce,
            "muse".toByteArray(Charsets.UTF_8),
            peerPub,
            peerNonce
        )
        val transcriptHash = sha256(transcript)
        fun expand(label: String, length: Int): ByteArray =
            hkdfSha256(
                shared,
                transcriptHash,
                frame(
                    "muse-bridge-e2e-v3".toByteArray(Charsets.UTF_8),
                    label.toByteArray(Charsets.UTF_8),
                    transcriptHash
                ),
                length
            )
        val outDir = direction(OWN_ROLE)
        val inDir = direction(PEER_ROLE)
        return arrayOf<ByteArray?>(
            expand("enc:$outDir", 32),
            expand("enc:$inDir", 32),
            expand("mac:$outDir", 32),
            expand("mac:$inDir", 32),
            expand("nonce:$outDir", 12),
            expand("nonce:$inDir", 12)
        )
    }

    /** Nonce determinístico: base da direção XOR seq nos últimos 8
     *  bytes. Único por (chave, seq); o seq nunca repete numa época
     *  e as chaves nunca repetem entre épocas. */
    private fun nonceFor(base: ByteArray, seq: Long): ByteArray {
        val nonce = base.copyOf()
        val seqBytes = ByteBuffer.allocate(8).putLong(seq).array()
        for (i in 0 until 8) {
            nonce[4 + i] =
                (nonce[4 + i].toInt() xor seqBytes[i].toInt()).toByte()
        }
        return nonce
    }

    private fun envelopeMac(
        macKey: ByteArray,
        senderRole: String,
        seq: Long,
        msg: ByteArray
    ): ByteArray = hmacSha256(
        macKey,
        frame(
            "muse-bridge-envelope-v3".toByteArray(Charsets.UTF_8),
            direction(senderRole).toByteArray(Charsets.UTF_8),
            ByteBuffer.allocate(8).putLong(seq).array(),
            msg
        )
    )

    /** Cifra um JSON (comando ou resposta) num envelope da versão
     *  negociada. Devolve null se o canal ainda não está pronto ou
     *  se a época esgotou o teto de mensagens/envelopes (requer
     *  época nova; nunca reusar seq/nonce). */
    @Synchronized
    fun encrypt(plaintextJson: String): ByteArray? {
        val enc = outEncKey ?: return null
        val mac = outMacKey ?: return null
        if (outSeq >= MAX_MESSAGES_PER_EPOCH) return null
        if (sentEnvelopeHashes.size >= MAX_SENT_ENVELOPE_HASHES) {
            return null
        }
        if (negotiatedVersion == PROTOCOL_VERSION &&
            outNonceBase == null
        ) {
            return null
        }
        outSeq += 1
        val seq = outSeq
        val msgBytes = plaintextJson.toByteArray(Charsets.UTF_8)
        val envelope: ByteArray
        if (negotiatedVersion == PROTOCOL_VERSION) {
            val nonceBase = outNonceBase ?: return null
            val tag = envelopeMac(mac, OWN_ROLE, seq, msgBytes)
            val outer = JSONObject().apply {
                put("v", PROTOCOL_VERSION)
                put("seq", seq)
                put("hmac", b64encode(tag))
                put("msg", plaintextJson)
            }.toString().toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE, SecretKeySpec(enc, "AES"),
                GCMParameterSpec(128, nonceFor(nonceBase, seq))
            )
            cipher.updateAAD(aad(OWN_ROLE))
            envelope = ByteBuffer.allocate(8).putLong(seq).array() +
                cipher.doFinal(outer)
        } else {
            // Legado v2, byte a byte como a build #194 espera.
            val macInput = ByteBuffer.allocate(8).putLong(seq).array() +
                msgBytes
            val tag = hmacSha256(mac, macInput)
            val outer = JSONObject().apply {
                put("v", LEGACY_PROTOCOL_VERSION)
                put("seq", seq)
                put("hmac", b64encode(tag))
                put("msg", plaintextJson)
            }.toString().toByteArray(Charsets.UTF_8)
            val nonce = ByteArray(12).also { secureRandom.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE, SecretKeySpec(enc, "AES"),
                GCMParameterSpec(128, nonce)
            )
            cipher.updateAAD(LEGACY_AAD.toByteArray(Charsets.UTF_8))
            envelope = nonce + cipher.doFinal(outer)
        }
        sentEnvelopeHashes.add(
            b64encode(sha256(envelope).copyOfRange(0, 16))
        )
        return envelope
    }

    /** Decifra um envelope da versão negociada e devolve o JSON
     *  interno, ou null se qualquer verificação falhar (reflexão do
     *  próprio envelope, GCM, HMAC, versão ou replay). */
    @Synchronized
    fun decrypt(envelope: ByteArray): String? {
        val enc = inEncKey ?: return null
        val mac = inMacKey ?: return null
        if (envelope.size < 12 + 16) return null
        return try {
            // Reflexão: envelope idêntico a um que nós enviamos
            // nunca é mensagem do par. No v3 as chaves/AAD de
            // direção já barram; no legado v2 esta é a barreira
            // deste lado.
            if (b64encode(sha256(envelope).copyOfRange(0, 16)) in
                sentEnvelopeHashes
            ) {
                return null
            }
            val outer: JSONObject
            val seq: Long
            val msg: String
            val expected: ByteArray
            if (negotiatedVersion == PROTOCOL_VERSION) {
                val nonceBase = inNonceBase ?: return null
                val headerSeq = ByteBuffer.wrap(
                    envelope.copyOfRange(0, 8)
                ).long
                if (headerSeq < 1 || headerSeq > MAX_MESSAGES_PER_EPOCH) {
                    return null
                }
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(
                    Cipher.DECRYPT_MODE, SecretKeySpec(enc, "AES"),
                    GCMParameterSpec(128, nonceFor(nonceBase, headerSeq))
                )
                cipher.updateAAD(aad(PEER_ROLE))
                outer = JSONObject(
                    String(
                        cipher.doFinal(
                            envelope.copyOfRange(8, envelope.size)
                        ),
                        Charsets.UTF_8
                    )
                )
                if (outer.optInt("v", -1) != PROTOCOL_VERSION) return null
                seq = outer.getLong("seq")
                if (seq != headerSeq) return null
                msg = outer.getString("msg")
                expected = envelopeMac(
                    mac, PEER_ROLE, seq,
                    msg.toByteArray(Charsets.UTF_8)
                )
            } else {
                val nonce = envelope.copyOfRange(0, 12)
                val ct = envelope.copyOfRange(12, envelope.size)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(
                    Cipher.DECRYPT_MODE, SecretKeySpec(enc, "AES"),
                    GCMParameterSpec(128, nonce)
                )
                cipher.updateAAD(LEGACY_AAD.toByteArray(Charsets.UTF_8))
                outer = JSONObject(
                    String(cipher.doFinal(ct), Charsets.UTF_8)
                )
                if (outer.optInt("v", -1) != LEGACY_PROTOCOL_VERSION) {
                    return null
                }
                seq = outer.getLong("seq")
                msg = outer.getString("msg")
                val macInput = ByteBuffer.allocate(8).putLong(seq)
                    .array() + msg.toByteArray(Charsets.UTF_8)
                expected = hmacSha256(mac, macInput)
            }
            if (!MessageDigest.isEqual(
                    expected, b64decode(outer.getString("hmac"))
                )
            ) {
                return null
            }
            if (seq < 1 || seq > MAX_MESSAGES_PER_EPOCH ||
                seq <= lastInSeq
            ) {
                return null
            }
            lastInSeq = seq
            msg
        } catch (_: Exception) {
            null
        }
    }
}
