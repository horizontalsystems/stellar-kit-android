package io.horizontalsystems.stellarkit

import org.stellar.sdk.KeyPair

internal class KeyPairSigner(private val keyPair: KeyPair) : ISigner {

    override val publicKey: ByteArray
        get() = keyPair.publicKey

    override suspend fun sign(hash: ByteArray): ByteArray {
        return TransactionSigner.signature(hash, keyPair)
    }
}
