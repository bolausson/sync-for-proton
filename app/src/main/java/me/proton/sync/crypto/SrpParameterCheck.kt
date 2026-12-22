package me.proton.sync.crypto

import java.math.BigInteger

/**
 * go-srp's checks on the SRP parameters of a sign-in, the same checks in the same order (github.com/ProtonMail/go-srp
 * v0.0.7, srp.go: checkParams, and the bounds check in computeMultiplier). Added in 2.2.10 (B-043).
 *
 * Since 2.0.0 the app checks that Proton's modulus key signed the modulus (SrpCrypto.readSignedModulus); these check
 * the values themselves, as Proton's own clients do at every sign-in (go-srp's GenerateProofs starts with checkParams;
 * go-proton-api's manager_auth.go, Proton Mail Bridge's sign-in, calls it). They matter if a modulus Proton should not
 * have signed ever passes the signature check, by a mistake or a stolen key: in a group that is not a safe prime's, or
 * where 2 does not generate the whole group, whoever answers in Proton's place could test password guesses offline
 * against the proof the app sends. The server ephemeral comes unsigned, so its range check guards every sign-in.
 *
 * Pure, BigInteger only: the unit tests run this code as the phone does, though the JVM's isProbablePrime is not
 * Android's ([SAFE_PRIME_CERTAINTY]).
 */
internal object SrpParameterCheck {

    /** The modulus size Proton's clients pass to GenerateProofs (go-proton-api manager_auth.go: 2048). */
    const val BIT_LENGTH = 2048

    /** go-srp's GenerateProofs passes 2 and checkParams refuses anything else: Proton's servers send no generator. */
    val GENERATOR: BigInteger = BigInteger.valueOf(2)

    /**
     * The certainty for (N - 1) / 2 (2.2.10, B-043): the app's own number, not a copy of go-srp's, whose test differs.
     *
     * go-srp asks Go's ProbablyPrime(10): eleven Miller-Rabin rounds, ten with bases Go derives from the number itself
     * (a generator seeded with its lowest word) and one with base 2, then a Lucas test; base 2 and the Lucas test make
     * a Baillie-PSW test. Go's bound of 4^-10 holds only for a composite chosen at random, and Go calls the test
     * unsuitable for a number crafted to fool it: against a crafted modulus, go-srp rests on Baillie-PSW, which no
     * known composite passes.
     *
     * Android's BigInteger hands isProbablePrime to BoringSSL: a Miller-Rabin round with a random base for each unit of
     * certainty, and no Lucas test. Any composite, crafted or not, passes 20 such rounds at most 4^-20 = 2^-40 of the
     * time, with bases drawn afresh at each sign-in. On a phone that bound is the whole guard against a crafted half
     * (behind the signature of Proton's modulus key; the last check in [checkParams] is about N only), so
     * SrpParameterCheckTest keeps the certainty at 20 or more. The JVM of the unit tests runs two random-base rounds
     * and a Lucas test (Selfridge's parameters) for a number of this size instead.
     *
     * A round costs one modular exponentiation of this size: milliseconds on a current phone, some tens on a slow one,
     * so the test costs the same order as go-srp's, at each sign-in only. The srp_modulus debug probe logs the time the
     * checks take on a phone.
     */
    internal const val SAFE_PRIME_CERTAINTY = 20

    /** A parameter failed one of go-srp's checks: the sign-in stops before any proof is computed or sent. */
    class RefusedException(message: String) : SecurityException(message)

    /**
     * go-srp's checkParams, in its order: the generator, the modulus's size and residue mod 8, the server ephemeral's
     * range, (N - 1) / 2 a probable prime, and 2^((N - 1) / 2) = -1 mod N, which proves N prime once (N - 1) / 2 is
     * and shows that 2 generates the whole group (it is no square mod N). The messages are go-srp's.
     *
     * @throws RefusedException at the first check that fails.
     */
    fun checkParams(bitLength: Int, serverEphemeral: BigInteger, generator: BigInteger, modulus: BigInteger) {
        if (generator != GENERATOR) refuse("SRP generator must always be 2")
        if (modulus.bitLength() != bitLength) {
            refuse("SRP modulus has incorrect size (${modulus.bitLength()} bits, not $bitLength)")
        }
        // go-srp: 2 is a square mod N exactly when N is 1 or 7 mod 8, and then it would generate only half the group;
        // N prime rules out even N, and (N - 1) / 2 prime rules out 1 mod 4. That leaves 3 mod 8.
        if (!modulus.testBit(0) || !modulus.testBit(1) || modulus.testBit(2)) refuse("SRP modulus is not 3 mod 8")
        val modulusMinusOne = modulus.subtract(BigInteger.ONE)
        if (serverEphemeral <= BigInteger.ONE || serverEphemeral >= modulusMinusOne) {
            refuse("SRP server ephemeral is out of bounds")
        }
        // N is odd (checked above), so this is (N - 1) / 2.
        val halfModulus = modulus.shiftRight(1)
        if (!halfModulus.isProbablePrime(SAFE_PRIME_CERTAINTY)) refuse("SRP modulus is not a safe prime")
        // One exponentiation instead of a second primality test (what go-srp calls its Lucas primality test with base
        // 2, Lucas's theorem, not the Lucas test inside ProbablyPrime): for a prime (N - 1) / 2 it proves N prime. For
        // a prime N that is 3 mod 8 it holds whatever the half is, which is why the half has its own test above.
        if (generator.modPow(halfModulus, modulus) != modulusMinusOne) refuse("SRP modulus is not prime")
    }

    /**
     * go-srp's computeMultiplier refuses a multiplier k = H(g || N) mod N of 0, 1 or N - 1.
     *
     * @throws RefusedException when [multiplier] is out of those bounds.
     */
    fun checkMultiplier(multiplier: BigInteger, modulus: BigInteger) {
        if (multiplier <= BigInteger.ONE || multiplier >= modulus.subtract(BigInteger.ONE)) {
            refuse("SRP multiplier is out of bounds")
        }
    }

    private fun refuse(message: String): Nothing = throw RefusedException(message)
}
