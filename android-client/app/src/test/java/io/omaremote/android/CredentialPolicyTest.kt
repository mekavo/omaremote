package io.omaremote.android

import org.junit.Assert.*
import org.junit.Test

class CredentialPolicyTest {
    @Test fun passwordsNeverBecomeBearerTokensEvenWhenTheyLookLikeOne() {
        val password="a".repeat(48)
        val credential=CredentialProfile("login","Linux",password,"testuser")
        val host=ServerProfile("host","Laptop","127.0.0.1:47991","login")
        assertNull(deviceAuthorization(host,credential))
        assertEquals("b".repeat(48),deviceAuthorization(host.copy(deviceToken="b".repeat(48)),credential))
        assertNull(deviceAuthorization(host.copy(credentialId="different"),credential))
        assertFalse(credential.toString().contains(password))
        assertFalse(host.copy(deviceToken=password).toString().contains(password))
    }
    @Test fun preservesPasswordWhitespaceAndRejectsInvalidWireValues() {
        assertTrue(validLinuxLogin("testuser","  synthetic password  "))
        assertFalse(validLinuxLogin("wrong user","synthetic password"))
        assertFalse(validLinuxLogin("testuser","bad\u0000password"))
        assertFalse(validLinuxLogin("testuser","é".repeat(513)))
    }
    @Test fun backupRoundTripKeepsReusableLinuxCredentialsAndSeparateDeviceAccess() {
        val login=CredentialProfile("login","Personal","  synthetic password  ","testuser")
        val hosts=listOf(ServerProfile("one","One","10.0.0.1:47991","login",deviceToken="b".repeat(48)),ServerProfile("two","Two","10.0.0.2:47991","login"))
        val backup=BackupArchive.encode(hosts,listOf(login),"synthetic backup password")
        assertEquals(hosts to listOf(login),BackupArchive.decode(backup,"synthetic backup password"))
        assertFalse(String(backup,Charsets.ISO_8859_1).contains(login.secret))
        val detached=hosts.map { it.copy(credentialId="",deviceToken="") }
        BackupArchive.validate(detached,emptyList())
    }
}
