/*
 * SPDX-FileCopyrightText: 2026 SecPal Contributors
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

package app.secpal;

import android.content.Context;
import android.content.SharedPreferences;

class KeystoreTokenStorage implements TokenStorage {
    private static final String PREFERENCES_NAME = "secpal_native_auth";
    private static final String TOKEN_VALUE_KEY = "token_ciphertext";
    private static final String TOKEN_IV_KEY = "token_iv";
    private static final String MEMBERSHIP_ROTATION_VALUE = "membership_rotation_ciphertext";
    private static final String MEMBERSHIP_ROTATION_IV = "membership_rotation_iv";

    private final SharedPreferences preferences;
    private final TokenCipher tokenCipher;

    KeystoreTokenStorage(Context context) {
        this(
            context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
            new KeystoreTokenCipher()
        );
    }

    KeystoreTokenStorage(SharedPreferences preferences, TokenCipher tokenCipher) {
        this.preferences = preferences;
        this.tokenCipher = tokenCipher;
    }

    @Override
    public void saveToken(String token) throws TokenStorageException {
        EncryptedTokenPayload payload = tokenCipher.encrypt(token);

        if (!preferences.edit()
            .putString(TOKEN_VALUE_KEY, payload.getCiphertext())
            .putString(TOKEN_IV_KEY, payload.getInitializationVector())
            .remove(MEMBERSHIP_ROTATION_VALUE)
            .remove(MEMBERSHIP_ROTATION_IV)
            .commit()) {
            clearToken();
            throw new TokenStorageException("Unable to persist the native credential", null);
        }
    }

    @Override
    public String getToken() throws TokenStorageException {
        return hasMembershipRotation() ? null : readStoredToken();
    }

    void beginMembershipRotation(String origin, String token) throws TokenStorageException {
        if (origin == null || !origin.equals(AndroidPushIdentityStorage.normalizeApiOrigin(origin))
            || token == null || hasMembershipRotation() || !token.equals(readStoredToken())) {
            throw new TokenStorageException("Native membership rotation context is unavailable", null);
        }
        EncryptedTokenPayload pending = tokenCipher.encrypt(
            origin + "\n" + AndroidPushRegistrationCoordinator.sha256(token)
        );
        if (!preferences.edit()
            .putString(MEMBERSHIP_ROTATION_VALUE, pending.getCiphertext())
            .putString(MEMBERSHIP_ROTATION_IV, pending.getInitializationVector())
            .commit()) {
            throw new TokenStorageException("Unable to fence the native credential before rotation", null);
        }
    }

    void cancelUnchangedMembershipRotation() throws TokenStorageException {
        if (!preferences.edit()
            .remove(MEMBERSHIP_ROTATION_VALUE)
            .remove(MEMBERSHIP_ROTATION_IV)
            .commit()) {
            clearToken();
            throw new TokenStorageException("Unable to restore the unchanged native credential", null);
        }
    }

    PendingMembershipRotation pendingMembershipRotation() throws TokenStorageException {
        if (!hasMembershipRotation()) {
            return null;
        }
        String ciphertext = preferences.getString(MEMBERSHIP_ROTATION_VALUE, null);
        String iv = preferences.getString(MEMBERSHIP_ROTATION_IV, null);
        if (ciphertext == null || iv == null) {
            throw new TokenStorageException("Native membership rotation is unreadable", null);
        }
        String pending = tokenCipher.decrypt(new EncryptedTokenPayload(ciphertext, iv));
        String token = readStoredToken();
        int separator = pending.indexOf('\n');
        if (token == null || separator < 0
            || !pending.substring(separator + 1).equals(AndroidPushRegistrationCoordinator.sha256(token))) {
            throw new TokenStorageException("Native membership rotation credential does not match", null);
        }
        String origin = pending.substring(0, separator);
        if (!origin.equals(AndroidPushIdentityStorage.normalizeApiOrigin(origin))) {
            throw new TokenStorageException("Native membership rotation origin is invalid", null);
        }
        return new PendingMembershipRotation(origin, token);
    }

    record PendingMembershipRotation(String origin, String token) {
        @Override public String toString() { return "PendingMembershipRotation"; }
    }

    private boolean hasMembershipRotation() {
        return preferences.contains(MEMBERSHIP_ROTATION_VALUE) || preferences.contains(MEMBERSHIP_ROTATION_IV);
    }

    private String readStoredToken() throws TokenStorageException {
        String encodedCiphertext = preferences.getString(TOKEN_VALUE_KEY, null);
        String encodedInitializationVector = preferences.getString(TOKEN_IV_KEY, null);

        if (encodedCiphertext == null || encodedInitializationVector == null) {
            return null;
        }

        try {
            return tokenCipher.decrypt(new EncryptedTokenPayload(encodedCiphertext, encodedInitializationVector));
        } catch (TokenStorageException exception) {
            clearToken();
            throw exception;
        }
    }

    @Override
    public void clearToken() {
        preferences.edit()
            .remove(TOKEN_VALUE_KEY)
            .remove(TOKEN_IV_KEY)
            .remove(MEMBERSHIP_ROTATION_VALUE)
            .remove(MEMBERSHIP_ROTATION_IV)
            .apply();
    }
}
