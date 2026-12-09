// SPDX-License-Identifier: Apache-2.0
package com.local.droidhand;

import android.content.SharedPreferences;
import java.security.SecureRandom;

/** The bridge is reachable on loopback, which is not an Android UID boundary. */
final class BridgeToken {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private BridgeToken() {}

    static synchronized String get(SharedPreferences prefs) {
        String token = prefs.getString(MainActivity.KEY_TOKEN, "");
        if (token != null && token.matches("[0-9a-f]{64}")) return token;
        // Also replaces the shared default on upgrades from older builds.
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        char[] encoded = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            encoded[2 * i] = HEX[(bytes[i] & 0xff) >>> 4];
            encoded[2 * i + 1] = HEX[bytes[i] & 0xf];
        }
        token = new String(encoded);
        prefs.edit().putString(MainActivity.KEY_TOKEN, token).apply();
        return token;
    }
}
