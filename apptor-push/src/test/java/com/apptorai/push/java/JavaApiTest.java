package com.apptorai.push.java;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;

import com.apptorai.push.Apptor;
import com.apptorai.push.ApptorAuthHandler;
import com.apptorai.push.ApptorEnvironment;
import com.apptorai.push.ApptorOptions;
import com.apptorai.push.ApptorUrlHandler;
import com.apptorai.push.LogLevel;
import com.apptorai.push.TokenType;
import com.google.firebase.messaging.RemoteMessage;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

/**
 * The call shapes a Java host writes. That this file compiles is most of the
 * test: static calls on {@code Apptor} (no {@code INSTANCE}), the optional
 * arguments left out, and {@link ApptorOptions.Builder}.
 */
@RunWith(RobolectricTestRunner.class)
public class JavaApiTest {

    /** Compiled, never run: it would start the SDK. */
    @SuppressWarnings("unused")
    static void hostCalls(Context context, RemoteMessage message, Intent intent, Activity activity) {
        ApptorAuthHandler auth = customerId -> "a-jwt-from-your-backend";
        ApptorUrlHandler urls = (handlerContext, url) -> false;

        Apptor.initialize(context, "app-key");
        Apptor.initialize(context, "app-key", new ApptorOptions());
        Apptor.initialize(context, "app-key", new ApptorOptions.Builder()
                .baseUrl("https://example.com/push/v1")
                .authHandler(auth)
                .urlHandler(urls)
                .logLevel(LogLevel.NONE)
                .build());

        Apptor.setPushToken("token");
        Apptor.setPushToken("token", TokenType.FID);
        Apptor.setCustomer("customer-123");
        Apptor.setPushConsent(true);
        Apptor.logout();
        Apptor.refreshPermission();
        boolean ours = Apptor.isApptorMessage(message);
        boolean handled = Apptor.handleMessage(context, message);
        boolean tapped = Apptor.handleNotificationIntent(intent);
        String installationId = Apptor.installationId();
    }

    @Test
    public void theBuilderKeepsDefaultsForWhatIsNotSet() {
        ApptorAuthHandler auth = customerId -> null;
        ApptorOptions options = new ApptorOptions.Builder()
                .environment(ApptorEnvironment.STAGING)
                .authHandler(auth)
                .notificationChannelId("offers")
                .build();

        assertEquals(ApptorEnvironment.STAGING, options.getEnvironment());
        assertSame(auth, options.getAuthHandler());
        assertEquals("offers", options.getNotificationChannelId());
        assertEquals("Promotions", options.getNotificationChannelName());
        assertNull(options.getBaseUrl());
        assertNull(options.getUrlHandler());
        assertEquals(LogLevel.WARN, options.getLogLevel());
    }

    @Test
    public void theConstructorOverloadsMatchTheKotlinDefaults() {
        assertEquals(new ApptorOptions.Builder().build(), new ApptorOptions());
        ApptorOptions withBase = new ApptorOptions(ApptorEnvironment.PRODUCTION, "https://example.com/push/v1");
        assertEquals("https://example.com/push/v1", withBase.getBaseUrl());
    }

    @Test
    public void isApptorMessageIsAStaticCall() {
        RemoteMessage notOurs = new RemoteMessage.Builder("to@gcm").addData("alert", "hi").build();
        assertFalse(Apptor.isApptorMessage(notOurs));
        assertTrue(Apptor.isApptorMessage(new RemoteMessage.Builder("to@gcm")
                .addData("apptor", "{\"v\":1,\"sid\":\"s\",\"did\":\"d\",\"title\":\"t\",\"body\":\"b\"}")
                .build()));
    }
}
