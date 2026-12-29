package io.horizontalsystems.stellarkit

/**
 * Signs Stellar transactions on behalf of the kit, so that the kit never holds a secret seed or a
 * private key.
 *
 * - [publicKey]: the raw 32-byte ed25519 public key of the signing account (not the `G...` account
 *   id; use `StellarKit.accountId(publicKey)` to get it).
 * - [sign]: receives the 32-byte transaction hash, which is the SHA-256 of the XDR-encoded
 *   `TransactionSignaturePayload` (network id + envelope type + transaction). It must return the
 *   raw 64-byte ed25519 signature (`R | S`) made over these 32 bytes as the message, without any
 *   further hashing.
 *
 * The kit builds the decorated signature (the hint is the last 4 bytes of [publicKey]) and verifies
 * the returned signature against [publicKey] and the hash before the transaction is returned or
 * broadcast. An exception thrown by the signer (including `CancellationException`) is rethrown
 * unchanged.
 */
interface ISigner {
    val publicKey: ByteArray
    suspend fun sign(hash: ByteArray): ByteArray
}
