package com.xern.xrnrule.app.hardcore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DeviceAdminPoliciesTest {
    @Test
    fun theDeviceAdminAsksForNothingItDoesNotUse() {
        // Being an active admin is what keeps xrnrule from being uninstalled; nothing locks the
        // screen or reads unlock attempts. The activation screen still listed "lock the screen"
        // and "monitor screen unlock attempts" (force-lock, watch-login).
        val xml = File("../hardcore/src/main/res/xml/hardcore_device_admin.xml").readText()
        assertTrue("the admin's policy list is gone", Regex("""<uses-policies\s*/>|<uses-policies>""").containsMatchIn(xml))
        val policies = Regex("""<uses-policies>(.*?)</uses-policies>""", RegexOption.DOT_MATCHES_ALL).find(xml)?.groupValues?.get(1).orEmpty()
        val asked = Regex("""<([a-z-]+)\s*/>""").findAll(policies.replace(Regex("""<!--.*?-->""", RegexOption.DOT_MATCHES_ALL), "")).map { it.groupValues[1] }.toList()
        assertEquals(emptyList<String>(), asked)
    }
}
