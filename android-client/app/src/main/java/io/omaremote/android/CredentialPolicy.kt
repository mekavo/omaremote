package io.omaremote.android

internal fun validDeviceToken(value:String)=value.length==48 && value.all { it in "0123456789abcdef" }

internal fun validLinuxLogin(username:String,password:String):Boolean =
    username.length in 1..64 && username.all { (it.isLetterOrDigit() && it.code<128) || it in "._-" } &&
        password.isNotEmpty() && password.toByteArray(Charsets.UTF_8).size<=1024 && '\u0000' !in password

/** A saved Linux password can never become a Bearer credential. */
internal fun deviceAuthorization(server:ServerProfile,credential:CredentialProfile?):String? {
    if(credential==null || credential.id!=server.credentialId)return null
    val token=if(credential.isLinuxLogin)server.deviceToken else credential.secret
    return token.takeIf(::validDeviceToken)
}
