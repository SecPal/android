// SPDX-FileCopyrightText: 2026 SecPal Contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package app.secpal;

import org.json.JSONException;

import java.io.IOException;

/** Resumes the release of an exact authentication authority after its push cleanup. */
final class NativeAuthDeferredSessionRelease {
    interface PushCleanup {
        boolean complete(String origin, String authority, NativeAuthHttpClient.CancellationSignal cancellation)
            throws TokenStorageException;
    }

    interface Transport {
        void logout(String origin, String authority, NativeAuthHttpClient.CancellationSignal cancellation)
            throws IOException, JSONException, NativeAuthHttpException;
    }

    private final NativeAuthSessionReleaseJournal journal;
    private final PushCleanup push;
    private final Transport transport;

    NativeAuthDeferredSessionRelease(
        NativeAuthSessionReleaseJournal journal,
        PushCleanup push,
        Transport transport
    ) {
        this.journal = journal;
        this.push = push;
        this.transport = transport;
    }

    boolean releases(String origin, String authority) throws TokenStorageException {
        return journal.contains(origin, authority);
    }

    void request(String origin, String authority) throws TokenStorageException {
        journal.request(origin, authority);
    }

    void drain(String activeOrigin, String activeAuthority, NativeAuthHttpClient.CancellationSignal cancellation)
        throws TokenStorageException {
        for (NativeAuthSessionReleaseJournal.Release release : journal.pending()) {
            if (cancellation.isCancelled()) {
                return;
            }
            if (release.origin.equals(activeOrigin) && release.authority.equals(activeAuthority)) {
                continue;
            }
            try {
                if (!push.complete(release.origin, release.authority, cancellation) || cancellation.isCancelled()) {
                    continue;
                }
            } catch (TokenStorageException exception) {
                continue;
            }
            try {
                transport.logout(release.origin, release.authority, cancellation);
            } catch (NativeAuthHttpException exception) {
                if (exception.getStatusCode() != 401) {
                    continue;
                }
            } catch (IOException | JSONException exception) {
                continue;
            }
            // A successful logout or the server's rejection of the exact
            // credential is definitive. All other outcomes remain retryable.
            if (!cancellation.isCancelled()) {
                journal.acknowledge(release.id);
            }
        }
    }
}
