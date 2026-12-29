package io.horizontalsystems.stellarkit

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.stellar.sdk.AbstractTransaction
import org.stellar.sdk.KeyPair
import org.stellar.sdk.Network
import org.stellar.sdk.xdr.DecoratedSignature
import org.stellar.sdk.xdr.Signature
import org.stellar.sdk.xdr.SignatureHint

internal object TransactionSigner {
    private const val PUBLIC_KEY_SIZE = 32
    private const val SIGNATURE_SIZE = 64
    private const val SIGNATURE_HINT_SIZE = 4

    fun network(testNet: Boolean): Network {
        return if (testNet) Network.TESTNET else Network.PUBLIC
    }

    fun publicKey(publicKey: ByteArray): KeyPair {
        if (publicKey.size != PUBLIC_KEY_SIZE) throw StellarKit.SignError.InvalidPublicKey

        return try {
            KeyPair.fromPublicKey(publicKey.copyOf())
        } catch (e: Exception) {
            throw StellarKit.SignError.InvalidPublicKey
        }
    }

    fun publicKey(signer: ISigner): KeyPair = publicKey(signer.publicKey)

    fun accountId(signer: ISigner): String = publicKey(signer).accountId

    fun check(signer: ISigner, accountId: String) {
        if (accountId(signer) != accountId) throw StellarKit.SignError.InvalidPublicKey
    }

    // The network is part of the transaction: the SDK takes it when the transaction is built or
    // parsed, and hashes the network id with the transaction.
    fun hash(transaction: AbstractTransaction): ByteArray = transaction.hash()

    fun signature(hash: ByteArray, keyPair: KeyPair): ByteArray = keyPair.sign(hash)

    // The signer's key is read once: the key checked against [accountId] is the key the signature
    // is verified with. A null [accountId] accepts any signer.
    suspend fun sign(transaction: AbstractTransaction, signer: ISigner, accountId: String? = null) {
        val publicKey = publicKey(signer)
        if (accountId != null && publicKey.accountId != accountId) throw StellarKit.SignError.InvalidPublicKey

        val hash = hash(transaction)
        // The signer gets its own copy, so the signature is checked against the bytes the kit hashed
        val signature = signer.sign(hash.copyOf())

        // A caller cancelled while the signer was asked gets no signature on its transaction
        currentCoroutineContext().ensureActive()

        add(signature, publicKey, hash, transaction)
    }

    fun sign(transaction: AbstractTransaction, keyPair: KeyPair) {
        val hash = hash(transaction)
        val signature = signature(hash, keyPair)

        add(signature, keyPair, hash, transaction)
    }

    private fun add(signature: ByteArray, publicKey: KeyPair, hash: ByteArray, transaction: AbstractTransaction) {
        if (signature.size != SIGNATURE_SIZE) throw StellarKit.SignError.InvalidSignatureLength

        val verified = try {
            publicKey.verify(hash, signature)
        } catch (e: Exception) {
            false
        }
        if (!verified) throw StellarKit.SignError.InvalidSignature

        val publicKeyBytes = publicKey.publicKey
        val hint = publicKeyBytes.copyOfRange(publicKeyBytes.size - SIGNATURE_HINT_SIZE, publicKeyBytes.size)
        transaction.addSignature(DecoratedSignature(SignatureHint(hint), Signature(signature.copyOf())))
    }
}
