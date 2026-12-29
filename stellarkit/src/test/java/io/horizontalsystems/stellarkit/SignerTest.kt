package io.horizontalsystems.stellarkit

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.stellar.sdk.Account
import org.stellar.sdk.AssetTypeNative
import org.stellar.sdk.KeyPair
import org.stellar.sdk.Memo
import org.stellar.sdk.Server
import org.stellar.sdk.Transaction
import org.stellar.sdk.TransactionBuilder
import org.stellar.sdk.TransactionPreconditions
import org.stellar.sdk.operations.PaymentOperation
import org.stellar.sdk.xdr.DecoratedSignature
import org.stellar.sdk.xdr.Signature
import org.stellar.sdk.xdr.SignatureHint
import java.math.BigDecimal
import java.net.URLDecoder
import java.util.Collections
import org.stellar.sdk.Network as StellarNetwork

class SignerTest {
    private val keyPair = KeyPair.fromSecretSeed(SECRET_SEED)
    private val otherKeyPair = KeyPair.fromSecretSeed(OTHER_SECRET_SEED)

    private val requests = Collections.synchronizedList(mutableListOf<String>())
    private val submitted = Collections.synchronizedList(mutableListOf<String>())

    private fun payment() = PaymentOperation.builder()
        .destination(DESTINATION_ACCOUNT_ID)
        .asset(AssetTypeNative())
        .amount(BigDecimal("1.5"))
        .build()

    // No time bounds, so the bytes are the same on every run.
    private fun makeTransaction(network: StellarNetwork = StellarNetwork.PUBLIC): Transaction {
        return TransactionBuilder(Account(keyPair.accountId, 1234L), network)
            .addOperation(payment())
            .addMemo(Memo.text("memo"))
            .setTimeout(TransactionPreconditions.TIMEOUT_INFINITE)
            .setBaseFee(Transaction.MIN_BASE_FEE)
            .build()
    }

    private fun unsignedEnvelope() = makeTransaction().toEnvelopeXdrBase64()

    private fun parse(envelope: String, network: StellarNetwork = StellarNetwork.PUBLIC): Transaction {
        return Transaction.fromEnvelopeXdr(envelope, network) as Transaction
    }

    private fun signer(sign: suspend (ByteArray) -> ByteArray) = TestSigner(keyPair.publicKey, sign)

    private fun keyPairSigner(keyPair: KeyPair): suspend (ByteArray) -> ByteArray = { hash -> keyPair.sign(hash) }

    private fun errorOf(block: suspend () -> Any?): Throwable? = runBlocking {
        try {
            block()
            null
        } catch (e: Throwable) {
            e
        }
    }

    // A Horizon that knows the signer's account and accepts every transaction. No request leaves
    // the process: the HTTP client answers by itself.
    private fun horizon(): Server {
        val interceptor = Interceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            requests.add("${request.method} $path")

            val (status, response) = when {
                request.method == "POST" && path == "/transactions" -> {
                    val body = Buffer().also { request.body?.writeTo(it) }.readUtf8()
                    submitted.add(URLDecoder.decode(body.substringAfter("tx=").substringBefore("&"), "UTF-8"))
                    200 to """{"hash":"$SUBMITTED_HASH","successful":true}"""
                }

                path == "/accounts/${keyPair.accountId}" ->
                    200 to """{"id":"${keyPair.accountId}","account_id":"${keyPair.accountId}","sequence":"1234"}"""

                else -> 404 to """{"status":404,"title":"Resource Missing"}"""
            }

            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(status)
                .message(if (status == 200) "OK" else "Not Found")
                .body(response.toResponseBody("application/json".toMediaType()))
                .build()
        }
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()

        return Server("http://horizon.invalid", client, client)
    }

    private fun sender() = TransactionSender(horizon(), StellarNetwork.PUBLIC)

    @Test
    fun accountIdFromPublicKey() {
        assertEquals(ACCOUNT_ID, keyPair.accountId)
        assertEquals(keyPair.accountId, StellarKit.accountId(keyPair.publicKey))
        assertSame(StellarKit.SignError.InvalidPublicKey, runCatching { StellarKit.accountId(ByteArray(31) { 1 }) }.exceptionOrNull())
        assertSame(StellarKit.SignError.InvalidPublicKey, runCatching { StellarKit.accountId(ByteArray(33) { 1 }) }.exceptionOrNull())
        assertSame(StellarKit.SignError.InvalidPublicKey, runCatching { StellarKit.accountId(ByteArray(0)) }.exceptionOrNull())
    }

    // The SDK signs with a KeyPair. Signing the hash outside and attaching the decorated signature
    // gives the envelope Transaction.sign(KeyPair) gives, byte for byte, on both networks.
    @Test
    fun signatureMadeOutsideAndAttached_givesTheEnvelopeOfTheSdk() {
        for (network in listOf(StellarNetwork.PUBLIC, StellarNetwork.TESTNET)) {
            val reference = makeTransaction(network)
            reference.sign(keyPair)

            val transaction = makeTransaction(network)
            val hash = transaction.hash()
            val signature = keyPair.sign(hash)
            val publicKey = keyPair.publicKey
            val hint = publicKey.copyOfRange(publicKey.size - 4, publicKey.size)
            transaction.addSignature(DecoratedSignature(SignatureHint(hint), Signature(signature)))

            assertEquals(32, hash.size)
            assertEquals(64, signature.size)
            assertArrayEquals(reference.toEnvelopeXdr().toXdrByteArray(), transaction.toEnvelopeXdr().toXdrByteArray())
            assertEquals(reference.toEnvelopeXdrBase64(), transaction.toEnvelopeXdrBase64())
        }
    }

    @Test
    fun sameEnvelopeThroughKeyPairAndSigner() = runBlocking {
        val envelope = unsignedEnvelope()

        for (testNet in listOf(false, true)) {
            val network = TransactionSigner.network(testNet)

            val reference = parse(envelope, network)
            reference.sign(keyPair)
            val expected = reference.toEnvelopeXdrBase64()

            val old = parse(envelope, network).also { TransactionSigner.sign(it, keyPair) }.toEnvelopeXdrBase64()
            val new = StellarKit.sign(envelope, signer(keyPairSigner(keyPair)), testNet)
            val wrapped = StellarKit.sign(envelope, KeyPairSigner(keyPair), testNet)

            assertEquals(expected, old)
            assertEquals(expected, new)
            assertEquals(expected, wrapped)
            assertNotEquals(envelope, new)
        }

        assertNotEquals(
            StellarKit.sign(envelope, signer(keyPairSigner(keyPair)), false),
            StellarKit.sign(envelope, signer(keyPairSigner(keyPair)), true),
        )
    }

    @Test
    fun signedEnvelopeEqualsTheOneComputedOutsideTheSdk() = runBlocking {
        val hashes = mutableListOf<String>()
        val signer = signer { hash ->
            hashes += hash.joinToString("") { "%02x".format(it) }
            keyPair.sign(hash)
        }

        assertEquals(UNSIGNED_ENVELOPE, unsignedEnvelope())
        assertEquals(SIGNED_ENVELOPE, StellarKit.sign(UNSIGNED_ENVELOPE, signer))
        assertEquals(TEST_NET_SIGNED_ENVELOPE, StellarKit.sign(UNSIGNED_ENVELOPE, signer, testNet = true))
        assertEquals(listOf(HASH, TEST_NET_HASH), hashes)
    }

    @Test
    fun signerReceivesTransactionHash() = runBlocking {
        val envelope = unsignedEnvelope()
        var received: ByteArray? = null

        StellarKit.sign(envelope, signer { hash ->
            received = hash
            keyPair.sign(hash)
        })

        assertArrayEquals(parse(envelope).hash(), received)
        assertEquals(32, received?.size)
    }

    @Test
    fun signerCannotChangeTheHashTheSignatureIsCheckedAgainst() {
        val error = errorOf {
            StellarKit.sign(unsignedEnvelope(), signer { hash ->
                hash[0] = (hash[0].toInt() xor 0x01).toByte()
                keyPair.sign(hash)
            })
        }

        assertSame(StellarKit.SignError.InvalidSignature, error)
    }

    @Test
    fun signedEnvelopeHasVerifiableDecoratedSignature() = runBlocking {
        val signed = StellarKit.sign(unsignedEnvelope(), signer(keyPairSigner(keyPair)))

        val transaction = parse(signed)
        val signatures = transaction.signatures
        assertEquals(1, signatures.size)
        assertArrayEquals(keyPair.publicKey.copyOfRange(28, 32), signatures[0].hint.signatureHint)
        assertTrue(keyPair.verify(transaction.hash(), signatures[0].signature.signature))
    }

    @Test
    fun keepsExistingSignatures() = runBlocking {
        val transaction = makeTransaction()
        transaction.sign(otherKeyPair)

        val signed = StellarKit.sign(transaction.toEnvelopeXdrBase64(), signer(keyPairSigner(keyPair)))

        val signatures = parse(signed).signatures
        assertEquals(2, signatures.size)
        assertArrayEquals(otherKeyPair.publicKey.copyOfRange(28, 32), signatures[0].hint.signatureHint)
        assertArrayEquals(keyPair.publicKey.copyOfRange(28, 32), signatures[1].hint.signatureHint)
    }

    @Test
    fun rejectsSignatureFromAnotherKey() {
        val error = errorOf { StellarKit.sign(unsignedEnvelope(), signer(keyPairSigner(otherKeyPair))) }

        assertSame(StellarKit.SignError.InvalidSignature, error)
    }

    @Test
    fun rejectsSignatureOverOtherBytes() {
        val error = errorOf {
            StellarKit.sign(unsignedEnvelope(), signer { hash ->
                val other = hash.copyOf()
                other[0] = (other[0].toInt() xor 0x01).toByte()
                keyPair.sign(other)
            })
        }

        assertSame(StellarKit.SignError.InvalidSignature, error)
    }

    @Test
    fun rejectsSignatureForAnotherNetwork() {
        val envelope = unsignedEnvelope()
        val testNetHash = parse(envelope, StellarNetwork.TESTNET).hash()
        assertFalse(testNetHash.contentEquals(parse(envelope).hash()))

        val error = errorOf { StellarKit.sign(envelope, signer { keyPair.sign(testNetHash) }, testNet = false) }

        assertSame(StellarKit.SignError.InvalidSignature, error)
    }

    @Test
    fun rejectsSignatureOfWrongLength() {
        val signers = listOf(
            signer { hash -> keyPair.sign(hash).copyOf(63) },
            signer { hash -> keyPair.sign(hash) + byteArrayOf(0) },
            signer { ByteArray(0) },
        )

        for (signer in signers) {
            val error = errorOf { StellarKit.sign(unsignedEnvelope(), signer) }

            assertSame(StellarKit.SignError.InvalidSignatureLength, error)
        }
    }

    @Test
    fun rejectsInvalidPublicKey() {
        var called = false
        val signers = listOf(31, 33, 0).map { size ->
            TestSigner(ByteArray(size) { keyPair.publicKey.getOrElse(it) { 0 } }) {
                called = true
                ByteArray(64)
            }
        }

        for (signer in signers) {
            val error = errorOf { StellarKit.sign(unsignedEnvelope(), signer) }

            assertSame(StellarKit.SignError.InvalidPublicKey, error)
        }
        assertFalse(called)
    }

    @Test
    fun rethrowsSignerError() {
        val declined = TestError()
        assertSame(declined, errorOf { StellarKit.sign(unsignedEnvelope(), signer { throw declined }) })

        val cancelled = CancellationException("cancelled")
        assertSame(cancelled, errorOf { StellarKit.sign(unsignedEnvelope(), signer { throw cancelled }) })
    }

    @Test
    fun signerOfAnotherAccountIsRefusedForTheAccountOfTheKit() {
        TransactionSigner.check(signer(keyPairSigner(keyPair)), keyPair.accountId)

        var called = false
        val other = TestSigner(otherKeyPair.publicKey) {
            called = true
            otherKeyPair.sign(it)
        }

        assertSame(
            StellarKit.SignError.InvalidPublicKey,
            runCatching { TransactionSigner.check(other, keyPair.accountId) }.exceptionOrNull(),
        )
        assertFalse(called)
    }

    @Test
    fun sendSubmitsTheEnvelopeTheKeyPairPathSubmits() = runBlocking {
        val sender = sender()

        val expected = makeTransaction().also { it.sign(keyPair) }.toEnvelopeXdrBase64()

        assertEquals(SUBMITTED_HASH, sender.send(signer(keyPairSigner(keyPair)), makeTransaction()))
        assertEquals(SUBMITTED_HASH, sender.send(KeyPairSigner(keyPair), makeTransaction()))
        assertEquals(SUBMITTED_HASH, sender.send(keyPair, makeTransaction()))

        assertEquals(listOf(expected, expected, expected), submitted.toList())
    }

    @Test
    fun sendBuildsTheTransactionFromTheAccountOfTheSigner() = runBlocking {
        val sender = sender()

        assertEquals(SUBMITTED_HASH, sender.send(signer(keyPairSigner(keyPair)), listOf(payment()), Memo.text("memo")))

        val transaction = parse(submitted.single())
        assertEquals(keyPair.accountId, transaction.sourceAccount)
        assertEquals(1235L, transaction.sequenceNumber)
        assertEquals(Transaction.MIN_BASE_FEE, transaction.fee)
        assertEquals(Memo.text("memo"), transaction.memo)
        assertEquals(listOf(payment()), transaction.operations.toList())
        assertEquals(1, transaction.signatures.size)
        assertTrue(keyPair.verify(transaction.hash(), transaction.signatures[0].signature.signature))
    }

    @Test
    fun sendFailsBeforeSubmittingWhenSignerFails() {
        val sender = sender()
        val transaction = makeTransaction()
        val cancelled = CancellationException("cancelled")
        val declined = TestError()

        assertSame(cancelled, errorOf { sender.send(signer { throw cancelled }, transaction) })
        assertSame(declined, errorOf { sender.send(signer { throw declined }, transaction) })
        assertSame(
            StellarKit.SignError.InvalidSignature,
            errorOf { sender.send(signer(keyPairSigner(otherKeyPair)), transaction) },
        )
        assertSame(
            StellarKit.SignError.InvalidSignatureLength,
            errorOf { sender.send(signer { ByteArray(63) }, transaction) },
        )
        assertSame(
            StellarKit.SignError.InvalidPublicKey,
            errorOf { sender.send(TestSigner(ByteArray(31)) { ByteArray(64) }, transaction) },
        )
        assertSame(
            StellarKit.SignError.InvalidPublicKey,
            errorOf { sender.send(TestSigner(ByteArray(31)) { ByteArray(64) }, listOf(payment()), null) },
        )
        assertSame(
            declined,
            errorOf { sender.send(signer { throw declined }, listOf(payment()), null) },
        )

        assertTrue(transaction.signatures.isEmpty())
        assertTrue(submitted.isEmpty())
        // Only the last send asked Horizon, for the sequence number of the account
        assertEquals(listOf("GET /accounts/${keyPair.accountId}"), requests.toList())
    }

    @Test
    fun sendCancelledWhileSigningIsNotSubmitted() = runBlocking {
        val sender = sender()
        val transaction = makeTransaction()
        var error: Throwable? = null

        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                sender.send(signer { hash ->
                    // The signer does not notice the cancellation and returns a valid signature
                    currentCoroutineContext().cancel()
                    keyPair.sign(hash)
                }, transaction)
            } catch (e: Throwable) {
                error = e
            }
        }
        job.join()

        assertTrue(error is CancellationException)
        assertTrue(transaction.signatures.isEmpty())
        assertTrue(submitted.isEmpty())
        assertTrue(requests.isEmpty())
    }

    @Test
    fun signCancelledWhileSigningAddsNoSignature() = runBlocking {
        val transaction = makeTransaction()
        var error: Throwable? = null

        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                TransactionSigner.sign(transaction, signer { hash ->
                    currentCoroutineContext().cancel()
                    keyPair.sign(hash)
                })
            } catch (e: Throwable) {
                error = e
            }
        }
        job.join()

        assertTrue(error is CancellationException)
        assertTrue(transaction.signatures.isEmpty())
    }

    @Test
    fun signerThatChangesItsKeyIsRefusedForTheAccount() {
        val other = KeyPair.random()
        var reads = 0
        // Shows the key of the account to the first read and its own key afterwards
        val signer = object : ISigner {
            override val publicKey: ByteArray
                get() = if (reads++ == 0) keyPair.publicKey else other.publicKey

            override suspend fun sign(hash: ByteArray): ByteArray = other.sign(hash)
        }
        val transaction = makeTransaction()

        val error = errorOf { sender().send(signer, transaction, keyPair.accountId) }

        assertSame(StellarKit.SignError.InvalidSignature, error)
        assertEquals(1, reads)
        assertTrue(transaction.signatures.isEmpty())
        assertTrue(submitted.isEmpty())
    }

    @Test
    fun signerThatChangesItsKeyAfterTheTransactionWasBuiltIsRefused() {
        val other = KeyPair.random()
        var reads = 0
        // Shows the key of the account while the transaction is built and its own key afterwards
        val signer = object : ISigner {
            override val publicKey: ByteArray
                get() = if (reads++ == 0) keyPair.publicKey else other.publicKey

            override suspend fun sign(hash: ByteArray): ByteArray = other.sign(hash)
        }

        val error = errorOf { sender().send(signer, listOf(payment()), null) }

        assertSame(StellarKit.SignError.InvalidPublicKey, error)
        assertTrue(submitted.isEmpty())
    }

    @Test
    fun transactionOfAnotherNetworkIsNotSigned() {
        val transaction = makeTransaction(StellarNetwork.TESTNET)
        var asked = 0
        val signer = signer { hash -> asked++; keyPair.sign(hash) }

        val error = errorOf { sender().send(signer, transaction) }

        assertTrue("$error", error is IllegalArgumentException)
        assertEquals(0, asked)
        assertTrue(transaction.signatures.isEmpty())
        assertTrue(submitted.isEmpty())
    }

    @Test
    fun keyPairWithoutPrivateKeyStillThrows() {
        val publicOnly = KeyPair.fromAccountId(keyPair.accountId)
        val transaction = makeTransaction()

        val error = runCatching { TransactionSigner.sign(transaction, publicOnly) }.exceptionOrNull()

        assertNull(error as? StellarKit.SignError)
        assertTrue(error != null)
        assertTrue(transaction.signatures.isEmpty())
    }

    private class TestSigner(
        override val publicKey: ByteArray,
        private val handler: suspend (ByteArray) -> ByteArray,
    ) : ISigner {
        override suspend fun sign(hash: ByteArray) = handler(hash)
    }

    private class TestError : Exception("declined")

    companion object {
        private const val SECRET_SEED = "SDJHRQF4GCMIIKAAAQ6IHY42X73FQFLHUULAPSKKD4DFDM7UXWWCRHBE"
        private const val OTHER_SECRET_SEED = "SCZANGBA5YHTNYVVV4C3U252E2B6P6F5T3U6MM63WBSBZATAQI3EBTQ4"
        private const val ACCOUNT_ID = "GCZHXL5HXQX5ABDM26LHYRCQZ5OJFHLOPLZX47WEBP3V2PF5AVFK2A5D"
        private const val DESTINATION_ACCOUNT_ID = "GDW6AUTBXTOC7FIKUO5BOO3OGLK4SF7ZPOBLMQHMZDI45J2Z6VXRB5NR"
        private const val SUBMITTED_HASH = "5f2a3c0d9b1e4f60718293a4b5c6d7e8f90112233445566778899aabbccddeef"

        // The payment of makeTransaction() and its signed envelopes, computed outside the SDK:
        // SHA-256 of (SHA-256 of the network passphrase + envelope type 2 + transaction XDR),
        // signed with another ed25519 implementation.
        private const val UNSIGNED_ENVELOPE = "AAAAAgAAAACye6+nvC/QBGzXlnxEUM9ckp1uevN+fsQL9108vQVKrQAAAGQAAAAAAAAE0wAAAAEAAAAAAAAAAAAAAAAAAAAAAAAAAQAAAARtZW1vAAAAAQAAAAAAAAABAAAAAO3gUmG83C+VCqO6FztuMtXJF/l7grZA7MjRzqdZ9W8QAAAAAAAAAAAA5OHAAAAAAAAAAAA="
        private const val HASH = "e38936e84d90d80d6d35a9d618e15c03ed8cfde7be355c87ee2e9abf581ccdc8"
        private const val TEST_NET_HASH = "6050679fd02f1c3737e438611f8c349e2228fcd77c07e101656c26288d708186"
        private const val SIGNED_ENVELOPE = "AAAAAgAAAACye6+nvC/QBGzXlnxEUM9ckp1uevN+fsQL9108vQVKrQAAAGQAAAAAAAAE0wAAAAEAAAAAAAAAAAAAAAAAAAAAAAAAAQAAAARtZW1vAAAAAQAAAAAAAAABAAAAAO3gUmG83C+VCqO6FztuMtXJF/l7grZA7MjRzqdZ9W8QAAAAAAAAAAAA5OHAAAAAAAAAAAG9BUqtAAAAQCj5YPZIOV01eWVNjiWR6tCr+S1kH6Bygg9ULZ8Dbr+bHOa3qHUTgz+210bpfd9NfjsyuxcHjmSNXP6vSIxiEAk="
        private const val TEST_NET_SIGNED_ENVELOPE = "AAAAAgAAAACye6+nvC/QBGzXlnxEUM9ckp1uevN+fsQL9108vQVKrQAAAGQAAAAAAAAE0wAAAAEAAAAAAAAAAAAAAAAAAAAAAAAAAQAAAARtZW1vAAAAAQAAAAAAAAABAAAAAO3gUmG83C+VCqO6FztuMtXJF/l7grZA7MjRzqdZ9W8QAAAAAAAAAAAA5OHAAAAAAAAAAAG9BUqtAAAAQLXFGilY5CHd9UtrOQxTrdLLoEa4jI31tTcfuEspi81qfeW7XpCiKhu39myHuj1lH16P3bgHOD/Ivy21CAsp5AA="
    }
}
