package io.horizontalsystems.stellarkit

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.stellar.sdk.KeyPair
import org.stellar.sdk.Memo
import org.stellar.sdk.Network
import org.stellar.sdk.Server
import org.stellar.sdk.Transaction
import org.stellar.sdk.TransactionBuilder
import org.stellar.sdk.operations.Operation

internal class TransactionSender(
    private val server: Server,
    private val network: Network,
) {

    // Asks Horizon for the account's sequence number.
    fun transaction(accountId: String, operations: List<Operation>, memo: Memo?): Transaction {
        val sourceAccount = server.accounts().account(accountId)

        val transactionBuilder = TransactionBuilder(sourceAccount, network)
            .addOperations(operations)
            .setTimeout(TIMEOUT_SECONDS)
            .setBaseFee(Transaction.MIN_BASE_FEE)

        memo?.let {
            transactionBuilder.addMemo(memo)
        }

        return transactionBuilder.build()
    }

    fun transaction(transactionEnvelope: String): Transaction {
        val transaction = Transaction.fromEnvelopeXdr(transactionEnvelope, network)
        check(transaction is Transaction)

        return transaction
    }

    suspend fun send(signer: ISigner, operations: List<Operation>, memo: Memo?): String {
        val accountId = TransactionSigner.accountId(signer)
        val transaction = withContext(Dispatchers.IO) {
            transaction(accountId, operations, memo)
        }

        return send(signer, transaction)
    }

    suspend fun send(signer: ISigner, transaction: Transaction, accountId: String? = null): String {
        TransactionSigner.sign(transaction, signer, accountId)

        // A send cancelled while the signer was asked is not submitted
        currentCoroutineContext().ensureActive()

        return withContext(Dispatchers.IO) {
            submit(transaction)
        }
    }

    fun send(keyPair: KeyPair, transaction: Transaction): String {
        TransactionSigner.sign(transaction, keyPair)

        return submit(transaction)
    }

    // Returns the hash Horizon reports for the submitted transaction.
    private fun submit(transaction: Transaction): String {
        try {
            val response = server.submitTransaction(transaction)
            Log.e("AAA", "Success! $response")
            return response.hash
        } catch (e: Exception) {
            Log.e("AAA", "Something went wrong!", e)
            throw e
        }
    }

    companion object {
        private const val TIMEOUT_SECONDS = 180L
    }
}
