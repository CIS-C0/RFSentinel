package com.rfsentinel.app.link

import java.security.MessageDigest

/**
 * The messages two phones exchange to show the same 6-digit code, for either side. Plain JVM, so it's tested against a
 * phone in the middle.
 *
 * Version 2 is Bluetooth's numeric comparison: both public keys go out first, the host with a commitment to its random
 * number; the joiner sends its own; only then does the host show the number it committed to. Whoever stands in the middle
 * has fixed its keys and numbers before it can know either code, so it gets one guess in a million per try.
 *
 *     joiner -> host  PAIR_HELLO   key, old number, version
 *     host -> joiner  PAIR_COMMIT  key, HMAC(host number, hello + host key)
 *     joiner -> host  PAIR_NONCE   joiner number
 *     host -> joiner  PAIR_OPEN    host number: checked against the commitment
 *
 * Version 1 (before 2.57) answers the hello with PAIR_REPLY, key and number at once: a phone in the middle can then try
 * numbers until the joiner's code matches the host's. Still accepted for phones not updated, but [old] says so on screen.
 */
class PairExchange(private val host: Boolean) {
    private val kp = LinkCrypto.ecKeyPair()
    private val pub = LinkCrypto.publicBytes(kp)
    private val nonce = LinkCrypto.random(LinkCrypto.NONCE_BYTES)
    /** Version 1's number goes out before the host's commitment, so it's never the one version 2 uses. */
    private val oldNonce = LinkCrypto.random(LinkCrypto.NONCE_BYTES)
    /** Joiner's first message as sent: key, old number and version, all bound by the commitment, the code and the keys. */
    private var hello: ByteArray? = null
    private var hostPub = pub
    private var commit: ByteArray? = null
    private var secret: ByteArray? = null

    /** What to compare on both screens; set once the exchange is done. */
    var code: String? = null; private set
    /** The other phone answered as an older version, or something between the two made it look so. */
    var old = false; private set
    var toPeer: ByteArray? = null; private set
    var fromPeer: ByteArray? = null; private set

    /** The joiner's first message. */
    fun hello(): ByteArray = LinkCodec.pairHello(LinkCodec.PAIR_HELLO, pub, oldNonce, VERSION).also { hello = it }

    /** Takes a message; what to answer, if anything. Throws on one that is broken, out of turn or fails the commitment. */
    fun take(m: ByteArray): ByteArray? {
        check(code == null) { "linking message after the code" }
        val type = m[0].toInt()
        return when {
            host && type == LinkCodec.PAIR_HELLO && secret == null -> {
                val theirs = LinkCodec.readPairHello(m)
                val s = agree(theirs.pub)
                if (theirs.version < VERSION) {
                    finishOld(s, theirs.pub, theirs.nonce, oldNonce)
                    LinkCodec.pairHello(LinkCodec.PAIR_REPLY, pub, oldNonce)
                } else {
                    hello = m
                    LinkCodec.pairHello(LinkCodec.PAIR_COMMIT, pub, commitment(nonce, m, pub))
                }
            }
            host && type == LinkCodec.PAIR_NONCE && hello != null -> {
                finish(joinerNonce = LinkCodec.readPairNonce(m), hostNonce = nonce)
                LinkCodec.pairNonce(LinkCodec.PAIR_OPEN, nonce)
            }
            !host && type == LinkCodec.PAIR_REPLY && hello != null && secret == null -> {
                val theirs = LinkCodec.readPairHello(m)
                hostPub = theirs.pub
                finishOld(agree(theirs.pub), pub, oldNonce, theirs.nonce)
                null
            }
            !host && type == LinkCodec.PAIR_COMMIT && hello != null && secret == null -> {
                val theirs = LinkCodec.readPairHello(m)
                agree(theirs.pub)
                hostPub = theirs.pub
                commit = theirs.nonce
                LinkCodec.pairNonce(LinkCodec.PAIR_NONCE, nonce)
            }
            !host && type == LinkCodec.PAIR_OPEN && commit != null -> {
                val hostNonce = LinkCodec.readPairNonce(m)
                check(MessageDigest.isEqual(commit, commitment(hostNonce, hello!!, hostPub))) { "the commitment doesn't match" }
                finish(joinerNonce = nonce, hostNonce = hostNonce)
                null
            }
            else -> error("linking message $type out of turn")
        }
    }

    private fun agree(theirPub: ByteArray): ByteArray {
        require(!theirPub.contentEquals(pub)) { "our own key came back" }
        return LinkCrypto.ecdh(kp, LinkCrypto.publicFrom(theirPub)).also { secret = it }
    }

    /** The number is the key (always 16 bytes), so it stays hidden until sent and no other fits. */
    private fun commitment(hostNonce: ByteArray, hello: ByteArray, hostPub: ByteArray) =
        LinkCrypto.hmac(hostNonce, "rfs-pair2-commit".toByteArray(), hello, hostPub)

    private fun finish(joinerNonce: ByteArray, hostNonce: ByteArray) {
        val s = secret!!
        val transcript = hello!! + hostPub + joinerNonce + hostNonce
        keys(LinkCrypto.hkdf(s, transcript, "rfs-pair2-j2h"), LinkCrypto.hkdf(s, transcript, "rfs-pair2-h2j"))
        code = LinkCrypto.digits(LinkCrypto.hmac(s, "rfs-pair2-code".toByteArray(), transcript))
    }

    private fun finishOld(s: ByteArray, joinerPub: ByteArray, joinerNonce: ByteArray, hostNonce: ByteArray) {
        old = true
        keys(LinkCrypto.pairKey(s, joinerNonce, hostNonce, toHost = true), LinkCrypto.pairKey(s, joinerNonce, hostNonce, toHost = false))
        code = LinkCrypto.code(s, joinerPub, hostPub, joinerNonce, hostNonce)
    }

    private fun keys(toHost: ByteArray, toJoiner: ByteArray) {
        toPeer = if (host) toJoiner else toHost
        fromPeer = if (host) toHost else toJoiner
    }

    companion object { const val VERSION = 2 }
}
