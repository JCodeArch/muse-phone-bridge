package com.jonathas.musebridge

/**
 * Link de pareamento para o QR code da aba Chave.
 *
 * O link contém a chave de pareamento, então a tela só o desenha
 * (QR) depois de um toque explícito de "Mostrar QR code" e apaga o
 * desenho ao ocultar (F-11, MainActivity.setQrVisible).
 *
 * A chave em si nunca é a chave de cifra: ela autentica a troca de
 * chaves efêmeras (ECDH + AES-GCM) dos dois lados.
 *
 * Removidos em F-17: shortCode() (código de 6 dígitos sem nenhum
 * caminho que o aceitasse como credencial) e newToken() (gerador
 * sem chamador; quem gera a chave é o PairingStore). Código morto
 * aqui confundia a fronteira de autenticação.
 */
class PairingMethods(private val pairingStore: PairingStore) {

    /** Link que o QR code carrega; contém a chave — tratar como segredo. */
    fun pairingLink(): String =
        "musebridge://pair?token=${pairingStore.token()}"
}
