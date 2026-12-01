// SPDX-FileCopyrightText: 2026 SecPal Contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package app.secpal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.Context;
import android.content.SharedPreferences;

import com.getcapacitor.JSObject;
import com.getcapacitor.PluginCall;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
public class NativeAuthSessionReleaseJournalTest {
    private static final String ORIGIN = "https://tenant-a.secpal.dev";

    @Test
    public void preFenceAuthenticationRejectionClearsTheExactCredentialAndNotifiesWebView()
        throws Exception {
        var storage = new KeystoreTokenStorage(preferences(), new MemoryCipher());
        var push = new AndroidPushIdentityStorage(preferences(), new MemoryCipher(),
            () -> UUID.randomUUID().toString(), System::currentTimeMillis);
        var rebind = new AndroidPushRebindCoordinator(push,
            new AndroidPushRevocationCoordinator(push, null, status -> {}), status -> {});
        var journal = new NativeAuthSessionReleaseJournal(preferences(), new MemoryCipher());
        var events = new ArrayList<String>();
        var plugin = new SecPalNativeAuthPlugin() {
            @Override
            public Context getContext() { return RuntimeEnvironment.getApplication(); }

            @Override
            protected void notifyListeners(String event, JSObject payload, boolean retained) {
                if (payload.optBoolean("sessionInvalidated")) {
                    events.add("invalidated");
                }
            }
        };
        ReflectionHelpers.setField(plugin, "tokenStorage", storage);
        ReflectionHelpers.setField(plugin, "apiBaseUrl", ORIGIN);
        ReflectionHelpers.setField(plugin, "androidPushRebindCoordinator", rebind);
        ReflectionHelpers.setField(plugin, "deferredSessionRelease", new NativeAuthDeferredSessionRelease(
            journal, rebind::completeSessionRelease, (origin, token, signal) -> {},
            (origin, candidate, revision, signal) -> fail("No adoption was prepared")
        ));
        ReflectionHelpers.setField(plugin, "invalidationCoordinator", new NativeAuthInvalidationCoordinator(
            storage, (origin, token) -> { events.add("release:" + origin + "/" + token); return true; },
            (origin, token, signal) -> events.add("retire-push"), () -> events.add("delete-token")
        ));
        ReflectionHelpers.setField(plugin, "networkState", new NetworkState() {
            @Override boolean isNetworkAvailable(Context context) { return true; }
        });
        ReflectionHelpers.setField(plugin, "httpClient", new NativeAuthHttpClient() {
            @Override
            MembershipRead readMembershipContext(String origin, String token, CancellationSignal cancellation)
                throws NativeAuthHttpException {
                throw new NativeAuthHttpException("Rejected predecessor", 401);
            }
        });

        NativeAuthTaskExecutor executor = ReflectionHelpers.getField(plugin, "taskExecutor");
        try {
            storage.saveToken("rejected-predecessor");
            var args = new JSObject().put("membershipId", "0193c0c4-9c00-7000-8000-000000000001");
            plugin.selectMembership(new PluginCall(null, "test", "selection", "selectMembership", args) {
                @Override public void reject(String message, String code, Exception exception) { events.add(code); }
            });
            assertTrue(executor.awaitIdleForTest(5, TimeUnit.SECONDS));
            assertNull(storage.getToken());
            assertNull(storage.pendingMembershipRotation());
            assertEquals(List.of("release:" + ORIGIN + "/rejected-predecessor",
                "retire-push", "delete-token", "invalidated", "HTTP_401"), events);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    public void interruptedPreparationCancelsTheExactRevisionBeforeRestoringThePredecessor()
        throws Exception {
        var storage = new KeystoreTokenStorage(preferences(), new MemoryCipher());
        var push = new AndroidPushIdentityStorage(preferences(), new MemoryCipher(),
            () -> UUID.randomUUID().toString(), System::currentTimeMillis);
        var rebind = new AndroidPushRebindCoordinator(push,
            new AndroidPushRevocationCoordinator(push, null, status -> {}), status -> {});
        var journal = new NativeAuthSessionReleaseJournal(preferences(), new MemoryCipher());
        var selectionStarted = new CountDownLatch(1);
        var releaseSelection = new CountDownLatch(1);
        var rejection = new AtomicReference<String>();
        List<String> events = new ArrayList<>();
        var plugin = new SecPalNativeAuthPlugin() {
            @Override
            public Context getContext() {
                return RuntimeEnvironment.getApplication();
            }

            @Override
            protected void notifyListeners(String event, JSObject payload, boolean retained) {
                if (payload.optBoolean("sessionInvalidated")) {
                    events.add(event + ":" + retained);
                }
            }
        };
        var release = new NativeAuthDeferredSessionRelease(journal, rebind::completeSessionRelease,
            (origin, authority, cancellation) -> fail("An interrupted prepare must preserve the predecessor"),
            (origin, candidate, revision, cancellation) -> fail("The candidate was never retained"));
        ReflectionHelpers.setField(plugin, "tokenStorage", storage);
        ReflectionHelpers.setField(plugin, "apiBaseUrl", ORIGIN);
        ReflectionHelpers.setField(plugin, "androidPushIdentityStorage", push);
        ReflectionHelpers.setField(plugin, "androidPushRebindCoordinator", rebind);
        ReflectionHelpers.setField(plugin, "deferredSessionRelease", release);
        ReflectionHelpers.setField(plugin, "networkState", new NetworkState() {
            @Override
            boolean isNetworkAvailable(Context context) {
                return true;
            }
        });
        String revision = "b00dcc4f-9f7d-4602-8d55-09d99caa15fe";
        ReflectionHelpers.setField(plugin, "httpClient", new NativeAuthHttpClient() {
            @Override
            MembershipRead readMembershipContext(String origin, String token, CancellationSignal cancellation) {
                return new MembershipRead(new JSObject(), revision);
            }

            @Override
            JSObject getMembershipContext(String origin, String token, CancellationSignal cancellation) {
                events.add("read:" + origin);
                return new JSObject();
            }

            @Override
            void cancelMembership(String origin, String token, String attempt, CancellationSignal cancellation) {
                assertEquals(revision, attempt);
                assertEquals("synthetic-previous-authority", token);
                events.add("cancel:" + origin);
            }

            @Override
            String prepareMembership(String origin, String token, String attempt, String target,
                CancellationSignal cancellation) throws IOException {
                selectionStarted.countDown();
                try {
                    releaseSelection.await();
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
                throw new InterruptedIOException("Selection interrupted");
            }
        });
        NativeAuthTaskExecutor executor = ReflectionHelpers.getField(plugin, "taskExecutor");

        try {
            storage.saveToken("synthetic-previous-authority");
            var args = new JSObject().put("membershipId", "0193c0c4-9c00-7000-8000-000000000001");
            plugin.selectMembership(new PluginCall(null, "test", "selection", "selectMembership", args) {
                @Override
                public void reject(String message, String code) {
                    rejection.set(code);
                }
            });
            assertTrue(selectionStarted.await(5, TimeUnit.SECONDS));
            assertNull(storage.getToken());
            Map<String, ?> tasks = ReflectionHelpers.getField(executor, "authenticatedTasks");
            assertEquals(1, tasks.size());
            assertTrue(executor.cancelAuthenticated(tasks.keySet().iterator().next()));
            assertTrue(executor.awaitIdleForTest(5, TimeUnit.SECONDS));

            assertEquals("REQUEST_CANCELLED", rejection.get());
            assertEquals(List.of("cancel:" + ORIGIN, "read:" + ORIGIN), events);
            assertEquals("synthetic-previous-authority", storage.getToken());
            assertNull(storage.pendingMembershipRotation());
            assertTrue(journal.pending().isEmpty());
        } finally {
            releaseSelection.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    public void logoutRetainsAnExactCandidateReleaseSeparatelyFromPredecessorPushTeardown() throws Exception {
        var journal = new NativeAuthSessionReleaseJournal(preferences(), new MemoryCipher());
        String old = "predecessor-for-adoption";
        String candidate = "candidate-for-adoption";
        String revision = "b00dcc4f-9f7d-4602-8d55-09d99caa15fe";
        journal.requestAdoptionRelease(new KeystoreTokenStorage.PendingMembershipRotation(
            ORIGIN, old, revision, "0193c0c4-9c00-7000-8000-000000000001", candidate, true
        ));
        List<String> operations = new ArrayList<>();
        var release = new NativeAuthDeferredSessionRelease(journal,
            (origin, token, signal) -> {
                assertEquals(ORIGIN, origin);
                assertEquals(old, token);
                operations.add("push");
                return true;
            }, (origin, token, signal) -> {
                assertEquals(ORIGIN, origin);
                assertEquals(old, token);
                operations.add("logout");
            }, (origin, token, attempt, signal) -> {
                assertEquals(ORIGIN, origin);
                assertEquals(candidate, token);
                assertEquals(revision, attempt);
                operations.add("cancel");
                throw new NativeAuthHttpException("Already rejected", 401);
            });
        release.drain(null, null, new NativeAuthHttpClient.CancellationSignal());
        assertEquals(3, operations.size());
        assertTrue(operations.indexOf("push") < operations.indexOf("logout"));
        assertTrue(operations.contains("cancel"));
        assertTrue(journal.pending().isEmpty());
    }

    @Test
    public void completionUsesOneEditAndAcknowledgementOnlyRemovesItsOwnRelease() throws Exception {
        SharedPreferences preferences = preferences();
        var cipher = new MemoryCipher();
        var original = new NativeAuthSessionReleaseJournal(preferences, cipher);
        SharedPreferences.Editor retiring = preferences.edit().remove("push-tombstone");
        assertTrue(preferences.edit().putBoolean("push-tombstone", true).commit());
        original.append(retiring, ORIGIN, "synthetic-previous-authority");
        assertTrue(original.pending().isEmpty());
        assertTrue(preferences.contains("push-tombstone"));
        assertTrue(retiring.commit());
        assertFalse(preferences.contains("push-tombstone"));
        SharedPreferences.Editor next = preferences.edit();
        original.append(next, ORIGIN, "synthetic-later-authority");
        assertTrue(next.commit());

        var afterRestart = new NativeAuthSessionReleaseJournal(preferences, cipher);
        List<NativeAuthSessionReleaseJournal.Release> pending = afterRestart.pending();
        assertEquals(2, pending.size());
        assertNotEquals(pending.get(0).id, pending.get(1).id);
        assertFalse(preferences.getAll().toString().contains("synthetic-"));
        var first = pending.stream().filter(event -> event.authority.contains("previous")).findFirst().orElseThrow();
        afterRestart.acknowledge(first.id);
        var remaining = new NativeAuthSessionReleaseJournal(preferences, cipher).pending();
        assertEquals(1, remaining.size());
        assertEquals(ORIGIN, remaining.get(0).origin);
        assertEquals("synthetic-later-authority", remaining.get(0).authority);
    }

    @Test
    public void rejectsAnEncryptedReleaseMovedToAnotherPreferenceKey() throws Exception {
        SharedPreferences preferences = preferences();
        var journal = new NativeAuthSessionReleaseJournal(preferences, new MemoryCipher());
        SharedPreferences.Editor editor = preferences.edit();
        journal.append(editor, ORIGIN, "synthetic-authority");
        assertTrue(editor.commit());
        var original = preferences.getAll().entrySet().iterator().next();
        String key = original.getKey();
        String wrong = key.substring(0, key.length() - 36) + UUID.randomUUID();
        assertTrue(preferences.edit().putString(wrong, (String) original.getValue()).commit());

        try {
            journal.pending();
            fail("A moved release must not be used");
        } catch (TokenStorageException expected) {
            assertEquals("Malformed deferred session release", expected.getMessage());
        }
    }

    @Test
    public void deferredLogoutUsesOriginalAuthorityAndRetainsOnlyRetryableReleases() throws Exception {
        SharedPreferences preferences = preferences();
        var journal = new NativeAuthSessionReleaseJournal(preferences, new MemoryCipher());
        String otherOrigin = "https://tenant-b.secpal.dev";
        SharedPreferences.Editor retiring = preferences.edit();
        journal.append(retiring, ORIGIN, "synthetic-expired-authority");
        journal.append(retiring, otherOrigin, "synthetic-retry-authority");
        journal.append(retiring, otherOrigin, "synthetic-current-authority");
        journal.append(retiring, ORIGIN, "synthetic-current-authority");
        assertTrue(retiring.commit());
        List<String> sent = new ArrayList<>();
        var releases = new NativeAuthDeferredSessionRelease(journal, (origin, authority, cancellation) -> true,
            (origin, authority, cancellation) -> {
            sent.add(origin + "/" + authority);
            if (origin.equals(ORIGIN)) {
                throw new NativeAuthHttpException("Already rejected", 401);
            }
            throw new IOException("Retry");
        }, (origin, candidate, revision, cancellation) -> fail("Unexpected adoption release"));
        assertTrue(releases.releases(otherOrigin, "synthetic-current-authority"));
        assertTrue(releases.releases(ORIGIN, "synthetic-current-authority"));
        assertFalse(releases.releases(otherOrigin, "unrelated-active-authority"));

        releases.drain(otherOrigin, "synthetic-current-authority", new NativeAuthHttpClient.CancellationSignal());

        assertEquals(3, sent.size());
        assertTrue(sent.contains(ORIGIN + "/synthetic-expired-authority"));
        assertTrue(sent.contains(ORIGIN + "/synthetic-current-authority"));
        assertTrue(sent.contains(otherOrigin + "/synthetic-retry-authority"));
        assertEquals(2, journal.pending().size());
        assertFalse(journal.pending().stream()
            .anyMatch(event -> event.authority.equals("synthetic-expired-authority")));
    }

    @Test
    public void releaseRemainsPendingThroughPushAndLogoutFailuresAcrossRestart() throws Exception {
        SharedPreferences preferences = preferences();
        var cipher = new MemoryCipher();
        var first = new NativeAuthSessionReleaseJournal(preferences, cipher);
        String authority = "synthetic-release-authority";
        first.request(ORIGIN, authority);
        first.request(ORIGIN, authority);
        assertEquals(1, first.pending().size());

        var journal = new NativeAuthSessionReleaseJournal(preferences, cipher);
        var cancel = new NativeAuthHttpClient.CancellationSignal();
        var afterRestart = new NativeAuthDeferredSessionRelease(journal,
            (origin, token, signal) -> { throw new TokenStorageException("fixture push key unavailable", null); },
            (origin, token, signal) -> fail("An unresolved push release cannot revoke its bearer"),
            (origin, candidate, revision, signal) -> fail("Unexpected adoption release"));
        afterRestart.drain(null, null, cancel);
        assertTrue(journal.contains(ORIGIN, authority));

        var afterPush = new NativeAuthDeferredSessionRelease(journal,
            (origin, token, signal) -> true,
            (origin, token, signal) -> { throw new NativeAuthHttpException("fixture offline", 503); },
            (origin, candidate, revision, signal) -> fail("Unexpected adoption release"));
        afterPush.drain(null, null, cancel);
        assertTrue(journal.contains(ORIGIN, authority));
        var completed = new NativeAuthDeferredSessionRelease(journal,
            (origin, token, signal) -> true,
            (origin, token, signal) -> {
                assertEquals(ORIGIN, origin);
                assertEquals(authority, token);
                throw new NativeAuthHttpException("fixture bearer already revoked", 401);
            }, (origin, candidate, revision, signal) -> fail("Unexpected adoption release"));
        completed.drain(null, null, cancel);
        assertTrue(journal.pending().isEmpty());
    }

    private static SharedPreferences preferences() {
        return RuntimeEnvironment.getApplication().getSharedPreferences(
            "session-release-test-" + UUID.randomUUID(), Context.MODE_PRIVATE
        );
    }

    private static final class MemoryCipher implements TokenCipher {
        private final Map<String, String> encrypted = new HashMap<>();

        @Override
        public EncryptedTokenPayload encrypt(String plaintext) {
            String placeholder = UUID.randomUUID().toString();
            encrypted.put(placeholder, plaintext);
            return new EncryptedTokenPayload(placeholder, "test-iv");
        }

        @Override
        public String decrypt(EncryptedTokenPayload payload) throws TokenStorageException {
            String ciphertext = encrypted.get(payload.getCiphertext());
            if (ciphertext == null) {
                throw new TokenStorageException("Unknown test ciphertext", null);
            }
            return ciphertext;
        }
    }
}
