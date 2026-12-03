package com.expressradar.hyper

import com.expressradar.hyper.data.local.WebAccountPreferences
import com.expressradar.hyper.tracking.WebAccount
import com.expressradar.hyper.ui.WebAccountPageStatus.*
import com.expressradar.hyper.ui.WebAccountVerification
import com.expressradar.hyper.ui.hasAccountAuthCookie
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class WebAccountStatusTest {
    @Test fun requiresExactNonEmptyCainiaoCookieKeys() {
        val fixtures = mapOf(
            WebAccount.CAINIAO to ("cookie2" to listOf("unb", "sgcookie", "munb"))
        )
        for ((account, pair) in fixtures) {
            val (credential, identities) = pair
            val wrongCaseCredential = credential.uppercase()
            for (identity in identities) {
                val wrongCaseIdentity = identity.uppercase()
                assertTrue(hasAccountAuthCookie(account, "cna=guest; $identity=fixture; $credential=credential"))
                for (header in listOf(null, "", "$credential=old", "$identity=old", "guest=old",
                    "$credential=old; $identity=\" \"", "$credential=; $identity=old",
                    "x$credential=old; $identity=old", "$credential=old; $identity",
                    "$credential=\"\"; $identity=old", "$wrongCaseCredential=old; $identity=old",
                    "$credential=old; $wrongCaseIdentity=old")) {
                    assertFalse("$account: $header", hasAccountAuthCookie(account, header))
                }
            }
            assertFalse(hasAccountAuthCookie(account, "pt_key=fixture; pt_pin=fixture"))
            assertFalse(hasAccountAuthCookie(account, "PDDAccessToken=fixture; pdd_user_id=fixture"))
        }
    }

    @Test fun authenticatedEmptyOrderWaitsForRepositoryConfirmation() = runTest {
        val verification = WebAccountVerification(WebAccountPreferences(false, false, 7))
        val requestedGeneration = CompletableDeferred<Long>()
        val confirmation = CompletableDeferred<Boolean>()
        val feedback = async {
            verification.check(1, SIGNED_IN_EMPTY, hasCookie = true, onSaved = { generation ->
                requestedGeneration.complete(generation)
                confirmation.await()
            }, onLoggedOut = { error("Authenticated empty order cannot log out") })
        }
        assertEquals(7L, requestedGeneration.await())
        assertFalse(feedback.isCompleted)
        confirmation.complete(true)
        assertEquals("已自动保存登录 Cookie（当前暂无待收包裹）", feedback.await())

        val rejected = WebAccountVerification(WebAccountPreferences(true, true, 3))
        assertEquals("待验证 · 请重新打开账号页面",
            rejected.check(1, SIGNED_IN_EMPTY, true, { false }, { error("Unexpected logout") }))
    }

    @Test fun residentCookiesAndGuestEmptyShellCannotSaveAndChallengeInvalidatesSavedAccount() = runTest {
        val verification = WebAccountVerification(WebAccountPreferences(true, false, 8))
        val cookie = hasAccountAuthCookie(WebAccount.CAINIAO, "cookie2=resident; unb=fixture")
        val invalidated = mutableListOf<Long>()
        for (state in listOf(PENDING, CHALLENGE, SIGNED_OUT)) {
            verification.check(1, state, cookie, onSaved = { error("Guest or challenge cannot save") },
                onLoggedOut = { invalidated.add(it); it + 1 })
        }
        assertEquals(listOf(8L), invalidated)
    }

    @Test fun unchangedDomStillInvalidatesMissingCookieAndCanSaveAgainAtTheNewGeneration() = runTest {
        val verification = WebAccountVerification(WebAccountPreferences(true, false, 9))
        val saved = mutableListOf<Long>()
        val invalidated = mutableListOf<Long>()
        suspend fun poll(header: String?, navigation: Int = 1): String? {
            val cookie = hasAccountAuthCookie(WebAccount.CAINIAO, header)
            return verification.check(navigation, SIGNED_IN, cookie, { saved.add(it); true },
                { invalidated.add(it); it + 1 })
        }
        val header = "cookie2=fixture; unb=fixture"
        assertEquals("账号已登录 · 已保存 Cookie", poll(header))
        assertNull(poll(header))
        assertEquals("待验证 · 登录 Cookie 缺失，请重新登录", poll("unb=fixture"))
        assertNull(poll(null))
        assertEquals("待验证 · 登录 Cookie 缺失，请重新登录", poll(null, navigation = 2))
        assertEquals("账号已登录 · 已保存 Cookie", poll(header, navigation = 2))
        assertEquals(listOf(9L, 10L), saved)
        assertEquals(listOf(9L), invalidated)
    }
}
