package com.xern.xrnrule.app.data

import java.io.IOException
import java.util.Base64

/**
 * The login every request to the home server sends: a device login (`xrndev_<id>_<secret>`, made
 * on the server with `xrn-device` as `phone-xrnrule` for xrnrule and xrnloop) as `Bearer`, typed
 * into Settings' password field in place of the sync password; else the user name and password as
 * Basic. A device login opens only the services it names, and only as this phone (X-Device:
 * phone), where the sync password opens every service.
 */
object SyncLogin {
    const val PREFIX = "xrndev_"

    fun isToken(secret: String): Boolean = secret.startsWith(PREFIX)

    /** The Authorization header for [user] and [secret]: the user name isn't needed with a device login. */
    fun authorization(user: String, secret: String): String =
        if (isToken(secret)) "Bearer $secret" else "Basic " + Base64.getEncoder().encodeToString("$user:$secret".toByteArray())

    /** Whether a login can be tried: a device login alone, or a user name and a password. */
    fun complete(user: String, secret: String): Boolean = secret.isNotEmpty() && (isToken(secret) || user.isNotBlank())

    /**
     * A device login the server knows but refuses here (403, with its reason): it doesn't reach
     * this service, or it was made for another device. Not a wrong password, so not said as one.
     */
    class Refused(why: String) : IOException(
        when {
            "another device" in why -> "Device login made for another device: name it phone-…"
            "doesn't reach" in why -> "Device login doesn't reach ${why.substringAfter("doesn't reach").trim()}"
            else -> "Device login refused ($why)"
        },
    )

    /** [Refused] for a device login's 403, with the server's reason; nothing otherwise. */
    fun checkRefused(secret: String, code: Int, body: () -> String) {
        if (code == 403 && isToken(secret)) throw Refused(body().trim().take(200))
    }
}
