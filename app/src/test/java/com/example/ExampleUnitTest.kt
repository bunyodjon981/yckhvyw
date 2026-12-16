package com.example

import com.example.data.model.IgProfile
import com.example.data.remote.FirebaseSyncService
import com.example.data.remote.InstagramApiClient
import com.example.data.remote.InstagramUrlParser
import com.example.data.remote.UzbekistanProfileFilter
import com.example.service.WorldAutoFollowUiState
import com.example.ui.viewmodel.ActionGateUiState
import com.example.util.safeRunCatching
import com.example.util.toUserFriendlyMessage
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExampleUnitTest {

    @Test
    fun `extractUsername parses plain username and @username`() {
        assertEquals("cristiano", InstagramUrlParser.extractUsername("cristiano"))
        assertEquals("cristiano", InstagramUrlParser.extractUsername(" @Cristiano "))
    }

    @Test
    fun `extractUsername parses full instagram profile urls`() {
        assertEquals(
            "natgeo",
            InstagramUrlParser.extractUsername("https://www.instagram.com/natgeo/?igsh=xyz123"),
        )
        assertEquals(
            "nasa",
            InstagramUrlParser.extractUsername("instagram.com/nasa/"),
        )
    }

    @Test
    fun `extractUsername rejects non-profile reserved paths`() {
        assertNull(InstagramUrlParser.extractUsername("https://www.instagram.com/reel/abc123/"))
        assertNull(InstagramUrlParser.extractUsername("https://www.instagram.com/p/xyz999/"))
        assertNull(InstagramUrlParser.extractUsername("   "))
    }

    @Test
    fun `extractShortCode parses reel, reels, p, and tv urls`() {
        assertEquals(
            "C5xYz12AbCd",
            InstagramUrlParser.extractShortCode("https://www.instagram.com/reel/C5xYz12AbCd/?igsh=abc"),
        )
        assertEquals(
            "D1aBcDeFgHi",
            InstagramUrlParser.extractShortCode("https://www.instagram.com/reels/D1aBcDeFgHi/"),
        )
        assertEquals(
            "B9pQrStUvWx",
            InstagramUrlParser.extractShortCode("https://www.instagram.com/user1/p/B9pQrStUvWx/"),
        )
        assertEquals(
            "A1b2C3d4E5",
            InstagramUrlParser.extractShortCode("instagram.com/tv/A1b2C3d4E5/"),
        )
        assertNull(InstagramUrlParser.extractShortCode("https://www.instagram.com/cristiano/"))
    }

    @Test
    fun `shortcodeToMediaId converts Instagram Base64 shortcodes accurately`() {
        val mediaId = InstagramUrlParser.shortcodeToMediaId("C5xYz12AbCd")
        assertNotNull(mediaId)
        assertTrue(mediaId!!.all { it.isDigit() })
        assertNull(InstagramUrlParser.shortcodeToMediaId("bad!code"))
    }

    @Test
    fun `action gate locks at 10 combined actions unless follow is verified`() {
        assertFalse(ActionGateUiState(completedActions = 9, isFollowVerified = false).isLocked)
        assertTrue(ActionGateUiState(completedActions = 10, isFollowVerified = false).isLocked)
        assertFalse(ActionGateUiState(completedActions = 10, isFollowVerified = true).isLocked)
    }

    @Test(expected = CancellationException::class)
    fun `safeRunCatching rethrows CancellationException`() {
        safeRunCatching {
            throw CancellationException("StandaloneCoroutine was cancelled")
        }
    }

    @Test
    fun `toUserFriendlyMessage hides coroutine cancellation internals`() {
        val err = IllegalStateException("StandaloneCoroutine was cancelled")
        assertEquals("Ma'lumotlarni yuklashda xatolik", err.toUserFriendlyMessage("Ma'lumotlarni yuklashda xatolik"))
        val realErr = IllegalStateException("Internet aloqasi uzildi")
        assertEquals("Internet aloqasi uzildi", realErr.toUserFriendlyMessage("Xatolik"))
    }

    @Test
    fun `firebase database url points to minicoin rtdb`() {
        assertEquals(
            "https://minicoin-91a80-default-rtdb.firebaseio.com",
            FirebaseSyncService.FIREBASE_DB_URL,
        )
    }

    @Test
    fun `uzbekistan filter accepts uzbek profile with healthy follow back ratio`() {
        val profile = IgProfile(
            userId = "101",
            username = "azizbek_toshkent",
            fullName = "Azizbek Karimov 🇺🇿",
            biography = "Toshkent, O'zbekiston • +998 90 123 45 67",
            profilePicUrl = "",
            isVerified = false,
            isPrivate = false,
            followersCount = 650,
            followingCount = 520,
            postsCount = 14,
        )
        val eval = UzbekistanProfileFilter.evaluate(profile)
        assertTrue(eval.isUzbekistan)
        assertTrue(eval.passesFollowBackCheck)
        assertTrue(eval.shouldFollow)
        assertNull(eval.skipReason)
    }

    @Test
    fun `uzbekistan filter rejects foreign profiles`() {
        val moscowProfile = IgProfile(
            userId = "202",
            username = "ivan_moscow",
            fullName = "Ivan Petrov 🇷🇺",
            biography = "Moscow, Russia +7 999 111 22 33",
            profilePicUrl = "",
            isVerified = false,
            isPrivate = false,
            followersCount = 400,
            followingCount = 350,
            postsCount = 10,
        )
        val eval = UzbekistanProfileFilter.evaluate(moscowProfile)
        assertFalse(eval.isUzbekistan)
        assertFalse(eval.shouldFollow)
    }

    @Test
    fun `uzbekistan filter rejects low follow back likelihood profiles`() {
        val celebrityUz = IgProfile(
            userId = "303",
            username = "uzbek_star",
            fullName = "Sardorbek 🇺🇿",
            biography = "Toshkent",
            profilePicUrl = "",
            isVerified = false,
            isPrivate = false,
            followersCount = 48_000,
            followingCount = 85,
            postsCount = 120,
        )
        val eval = UzbekistanProfileFilter.evaluate(celebrityUz)
        assertTrue(eval.isUzbekistan)
        assertFalse(eval.passesFollowBackCheck)
        assertFalse(eval.shouldFollow)
        assertNotNull(eval.skipReason)
    }

    @Test
    fun `parseCursorRoute splits mobile and graphql prefixes correctly`() {
        assertEquals("AUTO" to null, InstagramApiClient.parseCursorRoute(null))
        assertEquals("MOBILE" to "abc123", InstagramApiClient.parseCursorRoute("mob:abc123"))
        assertEquals("GRAPHQL" to "QVFB", InstagramApiClient.parseCursorRoute("gql:QVFB"))
        assertEquals("AUTO" to "987654", InstagramApiClient.parseCursorRoute("987654"))
    }

    @Test
    fun `world autofollow state defaults to off`() {
        assertFalse(WorldAutoFollowUiState().isEnabled)
    }

    @Test
    fun `uzbekistan filter recognizes uzbek nick and everyday uzbek bio`() {
        val profile = IgProfile(
            userId = "404",
            username = "dostonbek_07",
            fullName = "Dostonbek",
            biography = "Talaba | Oila va do'stlar bilan baxtli hayot",
            profilePicUrl = "",
            isVerified = false,
            isPrivate = false,
            followersCount = 410,
            followingCount = 380,
            postsCount = 9,
        )
        val eval = UzbekistanProfileFilter.evaluate(profile)
        assertTrue(eval.isUzbekistan)
        assertTrue(eval.passesFollowBackCheck)
        assertTrue(eval.shouldFollow)
    }
}
