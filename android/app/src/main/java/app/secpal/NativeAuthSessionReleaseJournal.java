// SPDX-FileCopyrightText: 2026 SecPal Contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package app.secpal;

import android.content.SharedPreferences;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Authentication-owned, encrypted requests for releasing exact session authorities. */
final class NativeAuthSessionReleaseJournal {
    private static final String PREFIX = "native_auth_session_release_v1_";
    private final SharedPreferences preferences;
    private final TokenCipher cipher;

    NativeAuthSessionReleaseJournal(SharedPreferences preferences) {
        this(preferences, new KeystoreTokenCipher(
            "secpal_native_auth_session_release",
            "Android deferred session release"
        ));
    }

    NativeAuthSessionReleaseJournal(SharedPreferences preferences, TokenCipher cipher) {
        this.preferences = preferences;
        this.cipher = cipher;
    }

    /**
     * Adds a release to the edit that retires its push registration. A request
     * already retained by authentication also covers this cleanup.
     */
    void append(SharedPreferences.Editor editor, String origin, String authority)
        throws TokenStorageException {
        append(editor, origin, authority, null);
    }

    private void append(SharedPreferences.Editor editor, String origin, String authority, String revision)
        throws TokenStorageException {
        if (pending().stream().anyMatch(release -> release.origin.equals(origin)
            && release.authority.equals(authority) && java.util.Objects.equals(release.revision, revision))) {
            return;
        }
        UUID id = UUID.randomUUID();
        try {
            Release release = new Release(id, origin, authority, revision);
            JSONObject payload = new JSONObject().put("id", release.id.toString())
                .put("origin", release.origin).put("authority", release.authority);
            if (release.revision != null) {
                payload.put("revision", release.revision);
            }
            EncryptedTokenPayload encrypted = cipher.encrypt(payload.toString());
            editor.putString(PREFIX + id, new JSONObject()
                .put("ciphertext", encrypted.getCiphertext())
                .put("iv", encrypted.getInitializationVector())
                .toString());
        } catch (JSONException | IllegalArgumentException exception) {
            throw new TokenStorageException("Unable to encode a deferred session release", null);
        }
    }

    void request(String origin, String authority) throws TokenStorageException {
        SharedPreferences.Editor editor = preferences.edit();
        append(editor, origin, authority);
        if (!editor.commit()) {
            throw new TokenStorageException("Unable to retain a deferred session release", null);
        }
    }

    void requestAdoptionRelease(KeystoreTokenStorage.PendingMembershipRotation pending)
        throws TokenStorageException {
        SharedPreferences.Editor editor = preferences.edit();
        append(editor, pending.origin(), pending.token(), null);
        if (pending.candidate() != null) {
            append(editor, pending.origin(), pending.candidate(), pending.revision());
        }
        if (!editor.commit()) {
            throw new TokenStorageException("Unable to retain the native membership release", null);
        }
    }

    boolean contains(String origin, String authority) throws TokenStorageException {
        return origin != null && authority != null && pending().stream()
            .anyMatch(release -> release.origin.equals(origin) && release.authority.equals(authority));
    }

    boolean hasEntries() {
        return preferences.getAll().keySet().stream().anyMatch(key -> key.startsWith(PREFIX));
    }

    List<Release> pending() throws TokenStorageException {
        List<Release> releases = new ArrayList<>();
        for (Map.Entry<String, ?> entry : preferences.getAll().entrySet()) {
            String key = entry.getKey();
            if (key.startsWith(PREFIX)) {
                releases.add(decode(key, entry.getValue()));
            }
        }
        return List.copyOf(releases);
    }

    void acknowledge(UUID id) throws TokenStorageException {
        if (!preferences.edit().remove(PREFIX + id).commit()) {
            throw new TokenStorageException("Unable to acknowledge the deferred session release", null);
        }
    }

    private Release decode(String key, Object value) throws TokenStorageException {
        try {
            if (!(value instanceof String ciphertext)) {
                throw new IllegalArgumentException();
            }
            JSONObject envelope = new JSONObject(ciphertext);
            if (envelope.length() != 2) {
                throw new IllegalArgumentException();
            }
            JSONObject data = new JSONObject(cipher.decrypt(new EncryptedTokenPayload(
                envelope.getString("ciphertext"),
                envelope.getString("iv")
            )));
            UUID id = UUID.fromString(data.getString("id"));
            boolean adoption = data.has("revision");
            if (data.length() != (adoption ? 4 : 3) || !key.equals(PREFIX + id)) {
                throw new IllegalArgumentException();
            }
            return new Release(id, data.getString("origin"), data.getString("authority"),
                adoption ? NativeAuthHttpClient.membershipUuid(data.get("revision")) : null);
        } catch (JSONException | IllegalArgumentException exception) {
            throw new TokenStorageException("Malformed deferred session release", null);
        }
    }

    static final class Release {
        final UUID id;
        final String origin;
        final String authority;
        final String revision;

        private Release(UUID id, String origin, String authority, String revision) {
            if (origin == null || !origin.equals(AndroidPushIdentityStorage.normalizeApiOrigin(origin))
                || authority == null || authority.isBlank() || !authority.equals(authority.trim())
                || authority.length() > AndroidPushIdentityStorage.MAX_AUTH_TOKEN_CHARACTERS) {
                throw new IllegalArgumentException();
            }
            this.id = id;
            this.origin = origin;
            this.authority = authority;
            this.revision = revision;
        }
    }
}
