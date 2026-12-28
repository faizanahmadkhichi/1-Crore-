package com.example

import com.example.ui.auth.mapFirebaseAuthError
import com.google.firebase.auth.FirebaseAuthException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Login error wording (user order 28 Dec 2026): har error code par
// exact wajah user-friendly wording mein, raw Firebase text kabhi
// screen par nahi.
@RunWith(RobolectricTestRunner::class)
class AuthErrorMessageTest {

    private fun authError(code: String) =
        FirebaseAuthException(code, "raw technical text for $code")

    @Test
    fun `har mashhoor error code ki apni friendly wajah hai`() {
        val cases = mapOf(
            "ERROR_INVALID_EMAIL" to "email address does not look correct",
            "ERROR_USER_NOT_FOUND" to "No account was found",
            "ERROR_WRONG_PASSWORD" to "email or password is incorrect",
            "ERROR_INVALID_CREDENTIAL" to "email or password is incorrect",
            "ERROR_USER_DISABLED" to "account has been disabled",
            "ERROR_EMAIL_ALREADY_IN_USE" to "already exists with this email",
            "ERROR_WEAK_PASSWORD" to "password is too weak",
            "ERROR_TOO_MANY_REQUESTS" to "Too many attempts",
            "ERROR_NETWORK_REQUEST_FAILED" to "No internet connection",
            "ERROR_OPERATION_NOT_ALLOWED" to "not enabled right now",
            "ERROR_REQUIRES_RECENT_LOGIN" to "sign out and sign in again",
            "ERROR_USER_TOKEN_EXPIRED" to "session has expired",
            "ERROR_EXPIRED_ACTION_CODE" to "link has expired",
            "ERROR_INVALID_ACTION_CODE" to "already been used",
            "ERROR_QUOTA_EXCEEDED" to "Too many requests",
            "ERROR_INTERNAL_ERROR" to "went wrong on our side"
        )
        for ((code, expected) in cases) {
            val message = mapFirebaseAuthError(authError(code))
            assertTrue("$code -> $message", message.contains(expected))
            assertFalse(message.contains("raw technical"))
            assertFalse(message.contains(code))
        }
    }

    @Test
    fun `message ke andar wala token bhi pehchana jata hai`() {
        val message = mapFirebaseAuthError(
            Exception("Firebase: INVALID_LOGIN_CREDENTIALS")
        )
        assertTrue(message.contains("email or password is incorrect"))
    }

    @Test
    fun `ajnabi error par raw text leak nahi hota`() {
        val message = mapFirebaseAuthError(
            Exception("com.google.firebase.internal.SecretInternalDetail xyz")
        )
        assertEquals(
            "Sign-in could not be completed. Please check your internet connection and try again.",
            message
        )
    }
}
