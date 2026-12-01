// SPDX-FileCopyrightText: 2026 SecPal Contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package app.secpal;

import org.json.JSONException;

import java.io.IOException;

/** Releases the exact authentication authority retained until push cleanup completed. */
final class NativeAuthDeferredSessionRelease {
    interface Transport {
        void logout(String origin, String authority, NativeAuthHttpClient.CancellationSignal cancellation)
            throws IOException, JSONException, NativeAuthHttpException;
    }

    private final NativeAuthSessionReleaseJournal journal;
    private final Transport transport;

    NativeAuthDeferredSessionRelease(NativeAuthSessionReleaseJournal journal, Transport transport) {
        this.journal = journal;
        this.transport = transport;
    }

    boolean releases(String origin, String authority) throws TokenStorageException {
        return origin != null && authority != null && journal.pending().stream()
            .anyMatch(release -> release.origin.equals(origin) && release.authority.equals(authority));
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
