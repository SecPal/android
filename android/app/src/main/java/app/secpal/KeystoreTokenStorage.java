/*
 * SPDX-FileCopyrightText: 2026 SecPal Contributors
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

package app.secpal;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONException;

class KeystoreTokenStorage implements TokenStorage {
    private static final String PREFERENCES_NAME = "secpal_native_auth";
    private static final String TOKEN_VALUE_KEY = "token_ciphertext";
    private static final String TOKEN_IV_KEY = "token_iv";
    private static final String MEMBERSHIP_ROTATION_VALUE = "membership_rotation_ciphertext";
    private static final String MEMBERSHIP_ROTATION_IV = "membership_rotation_iv";

    private final SharedPreferences preferences;
    private final TokenCipher tokenCipher;
    private PendingMembershipRotation failedRotationWrite;
    private boolean unreadableResetFailed;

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
        if (hasMembershipRotation()) {
            throw new TokenStorageException("A native membership transition is fenced", null);
        }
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

    void beginMembershipRotation(String origin, String token, String revision, String target)
        throws TokenStorageException {
        if (hasMembershipRotation() || token == null || !token.equals(readStoredToken())) {
            throw new TokenStorageException("Native membership rotation context is unavailable", null);
        }
        var pending = new PendingMembershipRotation(origin, token, revision, target, null, false);
        storeRotation(pending, pending);
    }

    void retainMembershipCandidate(PendingMembershipRotation pending, String candidate)
        throws TokenStorageException {
        if (pending.retiring() || pending.candidate() != null || !pending.equals(pendingMembershipRotation())) {
            throw new TokenStorageException("Native membership preparation is no longer current", null);
        }
        storeRotation(new PendingMembershipRotation(
            pending.origin(), pending.token(), pending.revision(), pending.target(), candidate, false
        ), pending);
    }

    void markMembershipRotationForRelease(PendingMembershipRotation pending) throws TokenStorageException {
        if (!pending.equals(pendingMembershipRotation())) {
            throw new TokenStorageException("Native membership preparation is no longer current", null);
        }
        var retiring = new PendingMembershipRotation(
            pending.origin(), pending.token(), pending.revision(), pending.target(), pending.candidate(), true
        );
        storeRotation(retiring, pending);
    }

    void restoreMembershipPredecessor(PendingMembershipRotation pending) throws TokenStorageException {
        if (pending.retiring() || pending.candidate() != null || !pending.equals(pendingMembershipRotation())) {
            throw new TokenStorageException("Native membership preparation is no longer current", null);
        }
        commitRotation(tokenCipher.encrypt(pending.token()), pending);
    }

    void promoteMembershipCandidate(PendingMembershipRotation pending) throws TokenStorageException {
        if (pending.retiring() || pending.candidate() == null || !pending.equals(pendingMembershipRotation())) {
            throw new TokenStorageException("Native membership candidate is unavailable", null);
        }
        commitRotation(tokenCipher.encrypt(pending.candidate()), pending);
    }

    void clearReleasedMembershipRotation(PendingMembershipRotation pending) throws TokenStorageException {
        if (!pending.retiring() || !pending.equals(pendingMembershipRotation())) {
            throw new TokenStorageException("Native membership cleanup is unavailable", null);
        }
        commitRotation(null, pending);
    }

    private void storeRotation(PendingMembershipRotation value, PendingMembershipRotation fallback)
        throws TokenStorageException {
        var encrypted = tokenCipher.encrypt(
            value.origin() + "\n" + AndroidPushRegistrationCoordinator.sha256(value.token())
                + "\n" + value.revision() + "\n" + value.target() + "\n"
                + (value.candidate() == null ? "" : value.candidate()) + "\n" + (value.retiring() ? "1" : "0")
        );
        var predecessor = tokenCipher.encrypt(value.token());
        verifyRotationWrite(preferences.edit()
            .putString(TOKEN_VALUE_KEY, predecessor.getCiphertext())
            .putString(TOKEN_IV_KEY, predecessor.getInitializationVector())
            .putString(MEMBERSHIP_ROTATION_VALUE, encrypted.getCiphertext())
            .putString(MEMBERSHIP_ROTATION_IV, encrypted.getInitializationVector())
            .commit(), fallback);
    }

    private void commitRotation(EncryptedTokenPayload active, PendingMembershipRotation fallback)
        throws TokenStorageException {
        SharedPreferences.Editor change = preferences.edit()
            .remove(MEMBERSHIP_ROTATION_VALUE).remove(MEMBERSHIP_ROTATION_IV);
        if (active == null) {
            change.remove(TOKEN_VALUE_KEY).remove(TOKEN_IV_KEY);
        } else {
            change.putString(TOKEN_VALUE_KEY, active.getCiphertext())
                .putString(TOKEN_IV_KEY, active.getInitializationVector());
        }
        verifyRotationWrite(change.commit(), fallback);
    }

    private void verifyRotationWrite(boolean committed, PendingMembershipRotation fallback)
        throws TokenStorageException {
        // SharedPreferences can apply a failed synchronous write to memory.
        // Retain the last known fence and its exact credentials in that case.
        failedRotationWrite = committed ? null : fallback;
        if (!committed) {
            throw new TokenStorageException("Unable to persist the native membership transition", null);
        }
    }

    PendingMembershipRotation pendingMembershipRotation() throws TokenStorageException {
        if (failedRotationWrite != null) {
            return failedRotationWrite;
        }
        if (!hasMembershipRotation()) {
            return null;
        }
        String ciphertext = preferences.getString(MEMBERSHIP_ROTATION_VALUE, null);
        String iv = preferences.getString(MEMBERSHIP_ROTATION_IV, null);
        if (unreadableResetFailed || ciphertext == null || iv == null) {
            throw new UnreadableMembershipRotation();
        }
        try {
            String[] parts = tokenCipher.decrypt(new EncryptedTokenPayload(ciphertext, iv)).split("\n", -1);
            String token = readStoredToken();
            if (parts.length != 6 || token == null || !parts[1].equals(AndroidPushRegistrationCoordinator.sha256(token))
                || !("1".equals(parts[5]) || "0".equals(parts[5]))) {
                throw new UnreadableMembershipRotation();
            }
            return new PendingMembershipRotation(
                parts[0], token, parts[2], parts[3], parts[4].isEmpty() ? null : parts[4], "1".equals(parts[5])
            );
        } catch (IllegalArgumentException | TokenStorageException exception) {
            throw new UnreadableMembershipRotation();
        }
    }

    void replaceUnreadableMembershipCredential(String authenticatedReplacement) throws TokenStorageException {
        try {
            pendingMembershipRotation();
        } catch (UnreadableMembershipRotation exception) {
            try {
                commitRotation(tokenCipher.encrypt(authenticatedReplacement), null);
                unreadableResetFailed = false;
                return;
            } catch (TokenStorageException failure) {
                unreadableResetFailed = true;
                throw failure;
            }
        }
        throw new TokenStorageException("Unreadable native membership state is unavailable", null);
    }

    static final class UnreadableMembershipRotation extends TokenStorageException {
        UnreadableMembershipRotation() {
            super("Native membership rotation is unreadable", null);
        }
    }

    record PendingMembershipRotation(
        String origin, String token, String revision, String target, String candidate, boolean retiring
    ) {
        PendingMembershipRotation {
            try {
                NativeAuthHttpClient.membershipUuid(revision);
                NativeAuthHttpClient.membershipUuid(target);
            } catch (JSONException exception) {
                throw new IllegalArgumentException("Invalid Android membership rotation");
            }
            if (origin == null || !origin.equals(AndroidPushIdentityStorage.normalizeApiOrigin(origin))
                || !validBearer(token)
                || (candidate != null && (!validBearer(candidate) || candidate.equals(token)))) {
                throw new IllegalArgumentException("Invalid Android membership rotation");
            }
        }

        private static boolean validBearer(String value) {
            return value != null && !value.isBlank() && value.equals(value.trim())
                && value.length() <= AndroidPushIdentityStorage.MAX_AUTH_TOKEN_CHARACTERS
                && value.indexOf('\n') == -1 && value.indexOf('\r') == -1;
        }

        @Override public String toString() { return "PendingMembershipRotation"; }
    }

    private boolean hasMembershipRotation() {
        return failedRotationWrite != null || unreadableResetFailed || preferences.contains(MEMBERSHIP_ROTATION_VALUE)
            || preferences.contains(MEMBERSHIP_ROTATION_IV);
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
            if (!hasMembershipRotation()) {
                clearToken();
            }
            throw exception;
        }
    }

    @Override
    public void clearToken() {
        if (hasMembershipRotation()) {
            return;
        }
        preferences.edit()
            .remove(TOKEN_VALUE_KEY)
            .remove(TOKEN_IV_KEY)
            .remove(MEMBERSHIP_ROTATION_VALUE)
            .remove(MEMBERSHIP_ROTATION_IV)
            .apply();
    }
}
