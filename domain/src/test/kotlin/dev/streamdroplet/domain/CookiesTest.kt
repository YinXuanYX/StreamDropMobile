package dev.streamdroplet.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CookiesTest {
    private val now = 1_800_000_000L

    @Test
    fun domainCookieKeepsItsAttributes() {
        val cookie = Cookies.parseSetCookie(
            "www.youtube.com",
            "LOGIN_INFO=AFake:QUJD==; Domain=youtube.com; Path=/; Expires=Sun, 17 Jan 2027 08:00:00 GMT; Secure; HttpOnly; SameSite=None",
            now,
        )

        assertEquals(
            NetscapeCookie(".youtube.com", "/", secure = true, httpOnly = true, expiresEpochSec = 1_800_172_800, name = "LOGIN_INFO", value = "AFake:QUJD=="),
            cookie,
        )
        assertTrue(cookie!!.includesSubdomains)
    }

    @Test
    fun cookieWithoutDomainBelongsToTheHostOnly() {
        val cookie = Cookies.parseSetCookie("accounts.google.com", "ACCOUNT_CHOOSER=fake; path=/ServiceLogin", now)!!

        assertEquals("accounts.google.com", cookie.domain)
        assertFalse(cookie.includesSubdomains)
        assertEquals("/ServiceLogin", cookie.path)
        assertFalse(cookie.secure)
        assertEquals(0L, cookie.expiresEpochSec)
    }

    @Test
    fun maxAgeWinsOverExpires() {
        val cookie = Cookies.parseSetCookie("www.youtube.com", "PREF=f1; Max-Age=600; Expires=Sun, 17 Jan 2027 08:00:00 GMT", now)!!

        assertEquals(now + 600, cookie.expiresEpochSec)
    }

    @Test
    fun expiredCookiesAreDropped() {
        assertNull(Cookies.parseSetCookie("www.youtube.com", "OLD=x; Max-Age=0", now))
        assertNull(Cookies.parseSetCookie("www.youtube.com", "OLD=x; Expires=Thu, 01 Jan 1970 00:00:01 GMT", now))
    }

    @Test
    fun netscapeDashedDatesAreRead() {
        val cookie = Cookies.parseSetCookie("www.google.com", "NID=x; expires=Sun, 17-Jan-2027 08:00:00 GMT", now)!!

        assertEquals(1_800_172_800L, cookie.expiresEpochSec)
    }

    @Test
    fun unreadableDateKeepsTheCookieForTheSession() {
        assertEquals(0L, Cookies.parseSetCookie("www.google.com", "NID=x; Expires=soon", now)!!.expiresEpochSec)
    }

    @Test
    fun valueSplitsAtTheFirstEquals() {
        val cookie = Cookies.parseSetCookie("www.youtube.com", "SAPISID=abc=def=; Secure", now)!!

        assertEquals("SAPISID", cookie.name)
        assertEquals("abc=def=", cookie.value)
    }

    @Test
    fun rowsThatWouldBreakTheFileAreDropped() {
        assertNull(Cookies.parseSetCookie("www.youtube.com", "=nameless", now))
        assertNull(Cookies.parseSetCookie("www.youtube.com", "novalue", now))
        assertNull(Cookies.parseSetCookie("www.youtube.com", "A=tab\there", now))
    }

    @Test
    fun cookieHeaderGivesHostOnlySecureSessionRows() {
        val cookies = Cookies.parseCookieHeader("www.youtube.com", "LOGIN_INFO=a=b; SAPISID=c;broken; PREF=")

        assertEquals(
            listOf(
                NetscapeCookie("www.youtube.com", "/", true, false, 0, "LOGIN_INFO", "a=b"),
                NetscapeCookie("www.youtube.com", "/", true, false, 0, "SAPISID", "c"),
                NetscapeCookie("www.youtube.com", "/", true, false, 0, "PREF", ""),
            ),
            cookies,
        )
    }

    @Test
    fun fileHasTheHeaderTabSeparatedRowsAndHttpOnlyPrefix() {
        val file = Cookies.write(
            listOf(
                NetscapeCookie(".youtube.com", "/", secure = true, httpOnly = true, expiresEpochSec = 1_800_172_800, name = "LOGIN_INFO", value = "fake"),
                NetscapeCookie("www.youtube.com", "/", secure = false, httpOnly = false, expiresEpochSec = 0, name = "PREF", value = "f1=1"),
            )
        )

        assertEquals(
            "# Netscape HTTP Cookie File\n" +
                "#HttpOnly_.youtube.com\tTRUE\t/\tTRUE\t1800172800\tLOGIN_INFO\tfake\n" +
                "www.youtube.com\tFALSE\t/\tFALSE\t0\tPREF\tf1=1\n",
            file,
        )
    }

    @Test
    fun duplicatesByDomainPathAndNameKeepTheFirstRow() {
        val first = NetscapeCookie(".youtube.com", "/", true, false, 0, "SID", "first")
        val file = Cookies.write(
            listOf(
                first,
                first.copy(value = "second"),
                first.copy(path = "/feed", value = "other-path"),
                first.copy(domain = ".google.com", value = "other-domain"),
            )
        )

        val rows = file.lines().drop(1).filter(String::isNotEmpty)
        assertEquals(listOf("first", "other-path", "other-domain"), rows.map { it.substringAfterLast('\t') })
    }

    @Test
    fun youTubeLoginNeedsLoginInfoAndASapisidVariant() {
        fun named(vararg names: String) = names.map { NetscapeCookie(".youtube.com", "/", true, false, 0, it, "fake") }

        assertTrue(Cookies.hasYouTubeLogin(named("LOGIN_INFO", "SAPISID")))
        assertTrue(Cookies.hasYouTubeLogin(named("LOGIN_INFO", "__Secure-3PAPISID")))
        assertFalse(Cookies.hasYouTubeLogin(named("LOGIN_INFO", "SID")))
        assertFalse(Cookies.hasYouTubeLogin(named("SAPISID", "__Secure-3PAPISID")))
        // The mobile site never sets LOGIN_INFO, measured on the phone on 2026-12-16.
        assertTrue(Cookies.hasYouTubeLogin(named("SAPISID", "SID")))
        assertTrue(Cookies.hasYouTubeLogin(named("__Secure-3PAPISID", "__Secure-3PSID")))
    }
}
