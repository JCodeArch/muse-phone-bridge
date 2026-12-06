package com.jonathas.musebridge

import java.security.SecureRandom

/**
 * Pairing with three methods (V3) — QR code is only one of them.
 *
 * All three derive the same shared secret from the pairing token:
 * 1. QR code — the app shows it, Muse scans it.
 * 2. 6-digit code — shown on screen, the user types it in chat.
 * 3. Pairing link — musebridge://pair?token=... , opened or pasted.
 *
 * The token itself is never the encryption key: it is used to derive
 * the shared secret (ECDH + AES-GCM) on both sides.
 */
class PairingMethods(private val pairingStore: PairingStore) {

    /** Short code the user can type in chat (derived from the token). */
    fun shortCode(): String {
        val bytes = pairingStore.token().toByteArray()
        val code = (bytes.fold(0) { acc, b -> acc * 31 + b.toInt() } and 0x7fffffff) % 900000 + 100000
        return code.toString()
    }

    /** Link the user can open or paste in chat. */
    fun pairingLink(): String =
        "musebridge://pair?token=${pairingStore.token()}"

    fun newToken(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
