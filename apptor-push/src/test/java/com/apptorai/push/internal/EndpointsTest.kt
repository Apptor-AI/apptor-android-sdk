package com.apptorai.push.internal

import com.apptorai.push.ApptorEnvironment
import com.apptorai.push.ApptorOptions
import org.junit.Assert.assertEquals
import org.junit.Test

class EndpointsTest {
    @Test
    fun everyEnvironmentUsesThePublicGateway() {
        for (environment in ApptorEnvironment.values()) {
            assertEquals(environment.name, "https://apptor-apim.azure-api.net/push/v1", Endpoints.url(environment))
            assertEquals(environment.name, Endpoints.GATEWAY, Endpoints.baseUrl(ApptorOptions(environment = environment)))
        }
    }

    @Test
    fun anExplicitBaseUrlOverridesTheGateway() {
        assertEquals("http://10.0.2.2:3000/push/v1", Endpoints.baseUrl(ApptorOptions(baseUrl = " http://10.0.2.2:3000/push/v1 ")))
    }

    @Test
    fun aBlankBaseUrlFallsBackToTheGateway() {
        assertEquals(Endpoints.GATEWAY, Endpoints.baseUrl(ApptorOptions(baseUrl = "  ")))
    }
}
