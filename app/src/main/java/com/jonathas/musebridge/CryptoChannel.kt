package com.jonathas.musebridge

import android.util.Base64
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
 * Criptografia de ponta a ponta do canal com o relay (protocolo v2,
 * Fase 0). Espelho, no app, de `muse_relay_e2e.py` — as constantes e
 * os layouts de bytes são idênticos nos dois lados; mudar um sem o
 * outro quebra o canal.
 *
 * Desenho (docs/V3_IOT_CHANNEL.md, adaptado ao pareamento que existe
 * de fato — token colado no chat, e não QR):
 *
 * - O token de pareamento é um segredo de 256 bits compartilhado fora
 *   da banda. Ele é a RAIZ DE AUTENTICAÇÃO, nunca a chave de cifra:
 *   o relay vê o token na URL do WSS, então qualquer coisa derivada
 *   só dele seria legível pelo relay.
 * - A cada conexão, os dois lados geram um par de chaves EC P-256
 *   efêmero. As chaves públicas viajam em blobs de texto, cada uma
 *   com um HMAC-SHA256 calculado com uma chave derivada do token
 *   (authKey): quem não tem o token não consegue injetar uma chave.
 *   Os dois lados derivam o mesmo segredo com ECDH e, dele, as
 *   chaves da sessão. O relay vê as chaves públicas, mas não consegue
 *   calcular o segredo compartilhado. Chaves efêmeras por conexão
 *   dão forward secrecy: uma conexão comprometida não abre as outras.
 * - Chaves da sessão: encKey = SHA-256("muse-bridge-enc-v1" ||
 *   segredo), macKey = SHA-256("muse-bridge-mac-v1" || segredo).
 * - Envelope: nonce (12 bytes aleatórios) || AES-256-GCM(encKey,
 *   nonce, outer, aad="muse-bridge-e2e-v1"). O outer é o JSON
 *   {"v": 2, "seq": N, "hmac": "...", "msg": "<JSON interno>"},
 *   com hmac = HMAC-SHA256(macKey, seq_be8 || msg). O HMAC autentica
 *   o peer por mensagem; a tag GCM autentica o texto cifrado.
 * - Anti-replay: cada direção mantém um contador monotônico e rejeita
 *   seq <= último visto. O HMAC é verificado ANTES do seq, para um
 *   seq forjado não conseguir travar o contador. Os contadores
 *   zeram a cada (re-)handshake, porque as chaves são novas.
 * - Limite de blob: 1 MB decodificado (V-J).
 *
 * Uma instância vale para UMA conexão: o RelayService cria uma nova
 * a cada connect() e a descarta na desconexão. O PairingStore não
 * precisou mudar: o token continua sendo a raiz de autenticação e
 * nada de chave é persistido.
 */
class CryptoChannel {

    companion object {
        const val PROTOCOL_VERSION = 2
        const val MAX_BLOB_BYTES = 1_048_576
        private const val AAD = "muse-bridge-e2e-v1"
        private val secureRandom = SecureRandom()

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

        /** Chave que autentica a troca de chaves: derivada do token
         *  de pareamento (que só o Muse e o telefone conhecem). */
        fun authKey(token: String): ByteArray =
            sha256("muse-bridge-auth-v1", token.toByteArray(Charsets.UTF_8))
    }

    private val keyPair: KeyPair = run {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        gen.generateKeyPair()
    }

    @Volatile
    var ready: Boolean = false
        private set

    /** Quando a última troca de chaves completou neste canal
     *  (P1-2, observabilidade): relógio monotônico
     *  (elapsedRealtime, para idade sem sofrer ajuste de relógio)
     *  e relógio de parede (para leitura humana no snapshot de
     *  diagnóstico). -1 = nunca completou. Só metadado de tempo:
     *  não toca em chave, seq nem em nada da criptografia. Quem
     *  fornece os instantes é o RelayService, para este arquivo
     *  não depender de SystemClock. @Volatile porque a escrita é
     *  na thread do OkHttp (conclusão da troca) e a leitura é na
     *  main (montagem do snapshot). */
    @Volatile
    var lastCompletedElapsedMs: Long = -1L
        private set

    @Volatile
    var lastCompletedWallMs: Long = -1L
        private set

    private var encKey: ByteArray? = null
    private var macKey: ByteArray? = null
    private var outSeq: Long = 0
    private var lastInSeq: Long = 0

    /** Mensagem de troca de chaves (texto, não cifrada: são só a
     *  chave pública e um HMAC que prova posse do token). */
    fun keyExchangeMessage(token: String): JSONObject {
        val pub = keyPair.public.encoded
        val mac = hmacSha256(authKey(token), pub)
        return JSONObject().apply {
            put("v", PROTOCOL_VERSION)
            put("type", "key-exchange")
            put("role", "phone")
            put("pub", b64encode(pub))
            put("hmac", b64encode(mac))
        }
    }

    /** Verifica a chave pública do Muse e deriva as chaves da sessão.
     *  Devolve false se o HMAC não conferir (o peer não tem o token)
     *  ou se a chave for inválida. Os contadores zeram: chaves novas
     *  significam uma época nova, e seq antigo não vale mais.
     *  [elapsedMs]/[wallMs] são os instantes da conclusão, só para
     *  o metadado de observabilidade (ver lastCompletedElapsedMs);
     *  troca recusada não atualiza o metadado. */
    @Synchronized
    fun completeKeyExchange(
        obj: JSONObject,
        token: String,
        elapsedMs: Long,
        wallMs: Long
    ): Boolean {
        return try {
            val pub = b64decode(obj.getString("pub"))
            val expected = hmacSha256(authKey(token), pub)
            if (!MessageDigest.isEqual(expected, b64decode(obj.getString("hmac")))) {
                return false
            }
            val peerKey = KeyFactory.getInstance("EC")
                .generatePublic(X509EncodedKeySpec(pub))
            val agreement = KeyAgreement.getInstance("ECDH")
            agreement.init(keyPair.private)
            agreement.doPhase(peerKey, true)
            val shared = agreement.generateSecret()
            encKey = sha256("muse-bridge-enc-v1", shared)
            macKey = sha256("muse-bridge-mac-v1", shared)
            outSeq = 0
            lastInSeq = 0
            ready = true
            lastCompletedElapsedMs = elapsedMs
            lastCompletedWallMs = wallMs
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Cifra um JSON (comando ou resposta) num envelope v2.
     *  Devolve null se o canal ainda não está pronto. */
    @Synchronized
    fun encrypt(plaintextJson: String): ByteArray? {
        val enc = encKey ?: return null
        val mac = macKey ?: return null
        outSeq += 1
        val msgBytes = plaintextJson.toByteArray(Charsets.UTF_8)
        val macInput = ByteBuffer.allocate(8).putLong(outSeq).array() + msgBytes
        val tag = hmacSha256(mac, macInput)
        val outer = JSONObject().apply {
            put("v", PROTOCOL_VERSION)
            put("seq", outSeq)
            put("hmac", b64encode(tag))
            put("msg", plaintextJson)
        }.toString().toByteArray(Charsets.UTF_8)
        val nonce = ByteArray(12).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE, SecretKeySpec(enc, "AES"),
            GCMParameterSpec(128, nonce)
        )
        cipher.updateAAD(AAD.toByteArray(Charsets.UTF_8))
        return nonce + cipher.doFinal(outer)
    }

    /** Decifra um envelope v2 e devolve o JSON interno, ou null se
     *  qualquer verificação falhar (GCM, HMAC, versão ou replay). */
    @Synchronized
    fun decrypt(envelope: ByteArray): String? {
        val enc = encKey ?: return null
        val mac = macKey ?: return null
        if (envelope.size < 12 + 16) return null
        return try {
            val nonce = envelope.copyOfRange(0, 12)
            val ct = envelope.copyOfRange(12, envelope.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, SecretKeySpec(enc, "AES"),
                GCMParameterSpec(128, nonce)
            )
            cipher.updateAAD(AAD.toByteArray(Charsets.UTF_8))
            val outer = JSONObject(String(cipher.doFinal(ct), Charsets.UTF_8))
            if (outer.optInt("v", -1) != PROTOCOL_VERSION) return null
            val seq = outer.getLong("seq")
            val msg = outer.getString("msg")
            val macInput = ByteBuffer.allocate(8).putLong(seq).array() +
                msg.toByteArray(Charsets.UTF_8)
            val expected = hmacSha256(mac, macInput)
            if (!MessageDigest.isEqual(expected, b64decode(outer.getString("hmac")))) {
                return null
            }
            if (seq <= lastInSeq) return null
            lastInSeq = seq
            msg
        } catch (_: Exception) {
            null
        }
    }
}
