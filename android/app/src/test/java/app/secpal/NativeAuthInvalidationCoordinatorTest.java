// SPDX-FileCopyrightText: 2026 SecPal Contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package app.secpal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

public class NativeAuthInvalidationCoordinatorTest {
    private static final String ORIGIN = "https://tenant-a.secpal.dev";
    private static final String AUTHORITY = "synthetic-rejected-authority";

    @Test
    public void removesBearerOnlyAfterProtectedPushStateAndTokenDeletion() {
        assertTrue(invalidateRecordingOrder(false, false));
    }

    @Test
    public void removesBearerEvenWhenProtectedStateOrFirebaseDeletionFails() {
        assertFalse(invalidateRecordingOrder(true, false));
        assertFalse(invalidateRecordingOrder(false, true));
    }

    private static boolean invalidateRecordingOrder(boolean storageFails, boolean deletionFails) {
        List<String> operations = new ArrayList<>();
        TokenStorage tokens = new TokenStorage() {
            @Override
            public void saveToken(String token) {
                throw new AssertionError("A rejected credential cannot be restored");
            }

            @Override
            public String getToken() {
                return AUTHORITY;
            }

            @Override
            public void clearToken() {
                operations.add("bearer");
            }
        };
        NativeAuthInvalidationCoordinator coordinator = new NativeAuthInvalidationCoordinator(
            tokens,
            (origin, authority) -> {
                assertEquals(ORIGIN, origin);
                assertEquals(AUTHORITY, authority);
                operations.add("retain");
                return true;
            },
            (origin, authority, cancellation) -> {
                assertEquals(ORIGIN, origin);
                assertEquals(AUTHORITY, authority);
                operations.add("state");
                if (storageFails) {
                    throw new TokenStorageException("fixture state failure", null);
                }
            },
            () -> {
                operations.add("fcm");
                if (deletionFails) {
                    throw new IllegalStateException("fixture FCM failure");
                }
            }
        );
        boolean result = coordinator.invalidateRejected(ORIGIN, new NativeAuthHttpClient.CancellationSignal());
        assertEquals(List.of("retain", "state", "fcm", "bearer"), operations);
        return result;
    }
}
