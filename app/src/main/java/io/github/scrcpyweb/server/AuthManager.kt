package io.github.scrcpyweb.server

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class AuthManager(
    initialRequirePin: Boolean = true
) {
    companion object {
        private const val MAX_FAILURES_PER_WINDOW = 5
        private const val RATE_LIMIT_WINDOW_MS = 30_000L
        private const val TOKEN_BYTES = 24
    }

    private val random = SecureRandom()
    private val failedAttempts = ConcurrentHashMap<String, MutableList<Long>>()
    private val validTokens = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    var requirePin: Boolean = initialRequirePin

    @Volatile
    var currentPin: String = generatePin()
        private set

    @Volatile
    var quickToken: String = generateToken()
        private set

    init {
        validTokens.add(quickToken)
    }

    fun regeneratePin(): Pair<String, String> {
        currentPin = generatePin()
        validTokens.clear()
        val newQuick = generateToken()
        quickToken = newQuick
        validTokens.add(newQuick)
        return currentPin to newQuick
    }

    sealed class AuthResult {
        data class Success(val token: String) : AuthResult()
        object InvalidPin : AuthResult()
        object RateLimited : AuthResult()
    }

    fun authenticateWithPin(clientIp: String, submittedPin: String): AuthResult {
        if (!requirePin) {
            return AuthResult.Success(quickToken)
        }

        val now = System.currentTimeMillis()
        val attempts = failedAttempts.getOrPut(clientIp) { mutableListOf() }
        synchronized(attempts) {
            attempts.removeAll { now - it > RATE_LIMIT_WINDOW_MS }
            if (attempts.size >= MAX_FAILURES_PER_WINDOW) {
                return AuthResult.RateLimited
            }
        }

        val expected = currentPin.toByteArray(Charsets.UTF_8)
        val actual = submittedPin.trim().toByteArray(Charsets.UTF_8)
        if (!MessageDigest.isEqual(expected, actual)) {
            synchronized(attempts) {
                attempts.add(now)
            }
            return AuthResult.InvalidPin
        }

        synchronized(attempts) {
            attempts.clear()
        }
        val token = generateToken()
        validTokens.add(token)
        return AuthResult.Success(token)
    }

    fun isValidToken(token: String?): Boolean {
        if (!requirePin) return true
        if (token.isNullOrBlank()) return false
        return validTokens.contains(token)
    }

    private fun generatePin(): String {
        val code = random.nextInt(1_000_000)
        return String.format(Locale.US, "%06d", code)
    }

    private fun generateToken(): String {
        val bytes = ByteArray(TOKEN_BYTES)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
