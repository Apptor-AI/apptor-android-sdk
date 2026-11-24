package com.apptorai.push.internal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RegistrationStateTest {
    private val state = RegistrationState(
        token = "tok",
        tokenType = "fcm_token",
        customerId = "c-1",
        pushConsent = true,
        osPushAllowed = true,
        appVersion = "1.0",
        sdkVersion = "0.1.0",
        osVersion = "14",
        locale = "en-US",
        timezone = "Europe/Paris",
    )

    @Test
    fun identicalStatesDoNotDiffer() {
        assertFalse(state.differsFrom(state.copy()))
    }

    @Test
    fun onlyPushConsentChangingDiffers() {
        assertTrue(state.differsFrom(state.copy(pushConsent = false)))
    }

    @Test
    fun noLastStateDiffers() {
        assertTrue(state.differsFrom(null))
    }

    @Test
    fun jsonRoundTripKeepsEveryField() {
        assertEquals(state, RegistrationState.fromJson(state.toJson()))
        val noToken = state.copy(token = null, tokenType = null, customerId = null)
        assertEquals(noToken, RegistrationState.fromJson(noToken.toJson()))
    }
}
