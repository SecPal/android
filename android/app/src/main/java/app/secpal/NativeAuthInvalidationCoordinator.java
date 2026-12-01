// SPDX-FileCopyrightText: 2026 SecPal Contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package app.secpal;

/** Orders push teardown and bearer removal while the authentication transition is exclusive. */
final class NativeAuthInvalidationCoordinator {
    interface PushInvalidator {
        void invalidate(String origin, String authority, NativeAuthHttpClient.CancellationSignal cancellation)
            throws TokenStorageException;
    }

    interface ReleaseRetainer {
        boolean request(String origin, String authority);
    }

    private final TokenStorage tokens;
    private final ReleaseRetainer releases;
    private final PushInvalidator push;
    private final Runnable deletePushToken;

    NativeAuthInvalidationCoordinator(
        TokenStorage tokens, ReleaseRetainer releases, PushInvalidator push, Runnable deletePushToken
    ) {
        this.tokens = tokens;
        this.releases = releases;
        this.push = push;
        this.deletePushToken = deletePushToken;
    }

    boolean invalidateRejected(String origin, NativeAuthHttpClient.CancellationSignal cancellation) {
        boolean pushStateInvalidated = false;
        boolean pushTokenDeleted = false;
        boolean releaseRetained = false;
        try {
            try {
                String authority = tokens.getToken();
                releaseRetained = authority == null || releases.request(origin, authority);
                push.invalidate(origin, authority, cancellation);
                pushStateInvalidated = true;
            } catch (TokenStorageException | RuntimeException exception) {
                // A failed push transition must not keep the rejected credential active.
            }
            try {
                deletePushToken.run();
                pushTokenDeleted = true;
            } catch (RuntimeException exception) {
                // The protected push state retains any required rotation and remote cleanup.
            }
        } finally {
            tokens.clearToken();
        }
        return releaseRetained && pushStateInvalidated && pushTokenDeleted;
    }
}
