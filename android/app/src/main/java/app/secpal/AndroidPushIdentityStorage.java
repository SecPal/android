/*
 * SPDX-FileCopyrightText: 2026 SecPal Contributors
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

package app.secpal;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONException;
import org.json.JSONObject;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;

final class AndroidPushIdentityStorage {
    static final String STATE_CIPHERTEXT_KEY = "android_push_state_ciphertext";
    static final String STATE_IV_KEY = "android_push_state_iv";
    static final String TOKEN_ROTATION_REQUIRED_KEY =
        "android_push_token_rotation_required";
    static final String REBIND_GENERATION_KEY =
        "android_push_rebind_generation";
    private static final String PREFERENCES_NAME = "secpal_native_auth";
    // The durable preferences file is shared by all owners in this application process.
    private static final Object STATE_TRANSITION = new Object();
    private static final int STATE_SCHEMA_VERSION = 1;
    private static final int MAX_PUSH_TOKEN_CHARACTERS = 4 * 1024;
    static final int MAX_AUTH_TOKEN_CHARACTERS = 64 * 1024;

    interface InstallationIdFactory {
        String create();
    }

    interface Clock {
        long currentTimeMillis();
    }

    static final class State {
        private final String apiOrigin;
        private final int metadataRevision;
        private final String installationId;
        private final String token;
        private final long tokenReceivedAt;
        private final String registeredFingerprint;
        private final String registeredCredentialFingerprint;
        private final String registeredAuthorityFingerprint;
        private final long registeredAt;
        private final String pendingRevocationApiOrigin;
        private final String pendingRevocationInstallationId;
        private final String pendingRevocationAuthToken;
        private final boolean pendingRevocationRequiresAuthenticationLogout;
        private final String pendingRebindApiOrigin;
        private final String pendingRebindAuthToken;
        private final boolean reconfigurationRequired;

        State(
            String apiOrigin,
            int metadataRevision,
            String installationId,
            String token,
            long tokenReceivedAt,
            String registeredFingerprint,
            String registeredCredentialFingerprint,
            String registeredAuthorityFingerprint,
            long registeredAt,
            String pendingRevocationApiOrigin,
            String pendingRevocationInstallationId,
            String pendingRevocationAuthToken,
            boolean pendingRevocationRequiresAuthenticationLogout,
            String pendingRebindApiOrigin,
            String pendingRebindAuthToken,
            boolean reconfigurationRequired
        ) {
            this.apiOrigin = apiOrigin;
            this.metadataRevision = metadataRevision;
            this.installationId = installationId;
            this.token = token;
            this.tokenReceivedAt = tokenReceivedAt;
            this.registeredFingerprint = registeredFingerprint;
            this.registeredCredentialFingerprint =
                registeredCredentialFingerprint;
            this.registeredAuthorityFingerprint = registeredAuthorityFingerprint;
            this.registeredAt = registeredAt;
            this.pendingRevocationApiOrigin = pendingRevocationApiOrigin;
            this.pendingRevocationInstallationId = pendingRevocationInstallationId;
            this.pendingRevocationAuthToken = pendingRevocationAuthToken;
            this.pendingRevocationRequiresAuthenticationLogout =
                pendingRevocationRequiresAuthenticationLogout;
            this.pendingRebindApiOrigin = pendingRebindApiOrigin;
            this.pendingRebindAuthToken = pendingRebindAuthToken;
            this.reconfigurationRequired = reconfigurationRequired;
        }

        String apiOrigin() { return apiOrigin; }

        int metadataRevision() { return metadataRevision; }

        String installationId() { return installationId; }

        String token() { return token; }

        long tokenReceivedAt() { return tokenReceivedAt; }

        boolean hasServerRegistration() {
            return registeredFingerprint != null && !registeredFingerprint.isEmpty();
        }

        boolean hasPendingRevocation() {
            return pendingRevocationApiOrigin != null
                && pendingRevocationInstallationId != null;
        }

        boolean hasPendingRevocation(
            String expectedApiOrigin,
            String expectedInstallationId
        ) {
            return hasPendingRevocation()
                && pendingRevocationApiOrigin.equals(expectedApiOrigin)
                && pendingRevocationInstallationId.equals(expectedInstallationId);
        }

        boolean hasPendingRevocation(
            String expectedApiOrigin,
            String expectedInstallationId,
            String expectedAuthToken
        ) {
            return hasPendingRevocation(
                expectedApiOrigin,
                expectedInstallationId
            ) && pendingRevocationAuthToken.equals(expectedAuthToken);
        }

        String pendingRevocationApiOrigin() {
            return pendingRevocationApiOrigin;
        }

        String pendingRevocationInstallationId() {
            return pendingRevocationInstallationId;
        }

        String pendingRevocationAuthToken() {
            return pendingRevocationAuthToken;
        }

        boolean pendingRevocationRequiresAuthenticationLogout() {
            return pendingRevocationRequiresAuthenticationLogout;
        }

        State requiringAuthenticationLogout() {
            return new State(
                apiOrigin, metadataRevision, installationId, token, tokenReceivedAt,
                registeredFingerprint, registeredCredentialFingerprint,
                registeredAuthorityFingerprint, registeredAt,
                pendingRevocationApiOrigin, pendingRevocationInstallationId, pendingRevocationAuthToken,
                true, pendingRebindApiOrigin, pendingRebindAuthToken, reconfigurationRequired
            );
        }

        boolean hasPendingRebind() {
            return pendingRebindApiOrigin != null;
        }

        String pendingRebindApiOrigin() {
            return pendingRebindApiOrigin;
        }

        String pendingRebindAuthToken() {
            return pendingRebindAuthToken;
        }

        boolean isReconfigurationRequired() {
            return reconfigurationRequired;
        }

        State withoutServerRegistration() {
            return new State(
                apiOrigin,
                metadataRevision,
                installationId,
                token,
                tokenReceivedAt,
                null,
                null,
                null,
                0,
                pendingRevocationApiOrigin,
                pendingRevocationInstallationId,
                pendingRevocationAuthToken,
                pendingRevocationRequiresAuthenticationLogout,
                pendingRebindApiOrigin,
                pendingRebindAuthToken,
                reconfigurationRequired
            );
        }

        boolean needsRegistration(String registrationFingerprint) {
            return token != null
                && !token.isEmpty()
                && !normalizeRegistrationFingerprint(
                    registrationFingerprint
                ).equals(registeredFingerprint);
        }

        boolean tokenChangedSinceRegistration(String credentialFingerprint) {
            String normalizedFingerprint = normalizeRegistrationFingerprint(
                credentialFingerprint
            );
            return hasServerRegistration()
                && (registeredCredentialFingerprint != null
                    ? !registeredCredentialFingerprint.equals(normalizedFingerprint)
                    : tokenChangedSinceRegistration());
        }

        boolean tokenChangedSinceRegistration() {
            return hasServerRegistration() && tokenReceivedAt > registeredAt;
        }

        JSONObject toJson() throws JSONException {
            JSONObject json = new JSONObject()
                .put("schemaVersion", STATE_SCHEMA_VERSION)
                .put("apiOrigin", apiOrigin)
                .put("metadataRevision", metadataRevision)
                .put("installationId", installationId)
                .put("tokenReceivedAt", tokenReceivedAt)
                .put("registeredAt", registeredAt);
            if (token != null) {
                json.put("token", token);
            }
            if (registeredFingerprint != null) {
                json.put("registeredFingerprint", registeredFingerprint);
            }
            if (registeredCredentialFingerprint != null) {
                json.put(
                    "registeredCredentialFingerprint",
                    registeredCredentialFingerprint
                );
            }
            if (registeredAuthorityFingerprint != null) {
                json.put("registeredAuthorityFingerprint", registeredAuthorityFingerprint);
            }
            if (hasPendingRevocation()) {
                json.put("pendingRevocationApiOrigin", pendingRevocationApiOrigin);
                json.put(
                    "pendingRevocationInstallationId",
                    pendingRevocationInstallationId
                );
                if (pendingRevocationAuthToken != null) {
                    json.put(
                        "pendingRevocationAuthToken",
                        pendingRevocationAuthToken
                    );
                }
                if (pendingRevocationRequiresAuthenticationLogout) {
                    json.put("pendingRevocationRequiresAuthenticationLogout", true);
                }
            }
            if (hasPendingRebind()) {
                json.put("pendingRebindApiOrigin", pendingRebindApiOrigin);
                if (pendingRebindAuthToken != null) {
                    json.put("pendingRebindAuthToken", pendingRebindAuthToken);
                }
            }
            if (reconfigurationRequired) {
                json.put("reconfigurationRequired", true);
            }
            return json;
        }
    }

    static final class Snapshot {
        private final State state;
        private final boolean tokenRotationRequired;
        private final long rebindGeneration;

        Snapshot(State state, boolean tokenRotationRequired) {
            this(state, tokenRotationRequired, 0L);
        }

        Snapshot(
            State state,
            boolean tokenRotationRequired,
            long rebindGeneration
        ) {
            this.state = state;
            this.tokenRotationRequired = tokenRotationRequired;
            this.rebindGeneration = rebindGeneration;
        }

        State state() {
            return state;
        }

        boolean tokenRotationRequired() {
            return tokenRotationRequired;
        }

        /**
         * Identifies the staged transition this snapshot observed.
         *
         * <p>The counter advances on every staging and on every clear, and never
         * resets, so a transition staged again for the same target is a different
         * generation and clearing the identity permanently invalidates handles
         * that outlived it. Comparing it distinguishes a restaged transaction
         * from an older handle describing the same origin and installation.</p>
         */
        long rebindGeneration() {
            return rebindGeneration;
        }

        boolean canApplyRegistrationResponseTo(Snapshot current) {
            State currentState = current == null ? null : current.state;
            return current != null
                && !tokenRotationRequired
                && !current.tokenRotationRequired
                && sameRegistrationBinding(state, currentState);
        }
    }

    private final SharedPreferences preferences;
    private final TokenCipher cipher;
    private final NativeAuthSessionReleaseJournal authReleases;
    private final InstallationIdFactory installationIdFactory;
    private final Clock clock;
    private final Object registrationTransition = new Object();
    // Accessed only within withRegistrationTransition.
    private Object localRebindOwner;

    AndroidPushIdentityStorage(Context context) {
        this(context.getApplicationContext().getSharedPreferences(
            PREFERENCES_NAME,
            Context.MODE_PRIVATE
        ));
    }

    private AndroidPushIdentityStorage(SharedPreferences preferences) {
        this(
            preferences,
            new KeystoreTokenCipher(
                "secpal_android_push_identity",
                "Android push identity"
            ),
            () -> UUID.randomUUID().toString(),
            System::currentTimeMillis,
            new NativeAuthSessionReleaseJournal(preferences)
        );
    }

    AndroidPushIdentityStorage(
        SharedPreferences preferences,
        TokenCipher cipher,
        InstallationIdFactory installationIdFactory,
        Clock clock
    ) {
        this(preferences, cipher, installationIdFactory, clock,
            new NativeAuthSessionReleaseJournal(preferences, cipher));
    }

    private AndroidPushIdentityStorage(
        SharedPreferences preferences,
        TokenCipher cipher,
        InstallationIdFactory installationIdFactory,
        Clock clock,
        NativeAuthSessionReleaseJournal authReleases
    ) {
        this.preferences = preferences;
        this.cipher = cipher;
        this.authReleases = authReleases;
        this.installationIdFactory = installationIdFactory;
        this.clock = clock;
    }

    /**
     * Coordinates registration and credential transitions for this storage owner.
     * The separate monitor lets token updates and snapshots proceed during I/O.
     */
    <T> T withRegistrationTransition(Supplier<T> operation) {
        synchronized (registrationTransition) {
            return operation.get();
        }
    }

    boolean hasLocalRebind() {
        return localRebindOwner != null;
    }

    /**
     * Preserves the registration's exact authority before the native session
     * or runtime mutation replaces it. Network cleanup runs separately.
     */
    boolean retireRegistrationForSession(String origin, String authority, boolean logout)
        throws TokenStorageException {
        synchronized (registrationTransition) {
            synchronized (STATE_TRANSITION) {
                Snapshot observed = snapshot();
                State state = observed.state();
                if (state == null) {
                    return false;
                }
                boolean retired = false;
                if (state.hasServerRegistration()) {
                    if (!state.apiOrigin().equals(origin) || state.hasPendingRebind() || hasLocalRebind()) {
                        throw new TokenStorageException("Android push registration authority is unavailable", null);
                    }
                    retainCurrentRegistrationForRevocation(authority, logout, observed);
                    retired = true;
                } else if (logout && origin != null && authority != null && state.hasPendingRevocation()
                    && origin.equals(state.pendingRevocationApiOrigin())
                    && authority.equals(state.pendingRevocationAuthToken())) {
                    if (!state.pendingRevocationRequiresAuthenticationLogout()) {
                        save(state.requiringAuthenticationLogout());
                    }
                    retired = true;
                }
                if (state.token() != null && state.apiOrigin().equals(origin)) {
                    // Even an unconfirmed PUT could have reached the server.
                    invalidateCurrentIdentityForTokenRotation();
                }
                return retired;
            }
        }
    }

    NativeAuthSessionReleaseJournal sessionReleaseJournal() {
        return authReleases;
    }

    /**
     * Recovers a release after restart without applying its bearer to a later
     * registration, even when both credentials use the same API origin.
     * The caller holds the registration transition until its cleanup finishes.
     */
    boolean retainRegistrationForRelease(String origin, String authority) throws TokenStorageException {
        synchronized (STATE_TRANSITION) {
            Snapshot observed = snapshot();
            State current = observed.state();
            if (current == null) {
                return false;
            }
            if (current.hasPendingRevocation(origin, current.pendingRevocationInstallationId(), authority)) {
                return true;
            }
            if (!current.hasServerRegistration() || !current.apiOrigin().equals(origin)) {
                return false;
            }
            if (current.registeredAuthorityFingerprint == null) {
                throw new TokenStorageException("Android push registration authority is unavailable", null);
            }
            if (!current.registeredAuthorityFingerprint.equals(AndroidPushRegistrationCoordinator.sha256(authority))) {
                return false;
            }
            if (current.hasPendingRebind() || hasLocalRebind()) {
                throw new TokenStorageException("Android push rebinding is still pending", null);
            }
            retainCurrentRegistrationForRevocation(authority, false, observed);
            return true;
        }
    }

    void holdLocalRebind(Object owner) {
        localRebindOwner = owner;
    }

    void releaseLocalRebind(Object owner) {
        if (localRebindOwner == owner) {
            localRebindOwner = null;
        }
    }

    State bindRuntime(String apiOrigin, int metadataRevision)
        throws TokenStorageException {
        synchronized (STATE_TRANSITION) {
            return bindRuntime(apiOrigin, metadataRevision, null);
        }
    }

    State bindRuntime(
        String apiOrigin,
        int metadataRevision,
        String previousAuthToken
    ) throws TokenStorageException {
        synchronized (STATE_TRANSITION) {
            return bindRuntime(apiOrigin, metadataRevision, previousAuthToken, null);
        }
    }

    /**
     * Binds the runtime, applying only while the binding still matches
     * {@code expected}. See {@link #requireUnchangedBinding}.
     */
    State bindRuntime(
        String apiOrigin,
        int metadataRevision,
        String previousAuthToken,
        Snapshot expected
    ) throws TokenStorageException {
        synchronized (STATE_TRANSITION) {
            String normalizedOrigin = requireApiOrigin(apiOrigin);
            if (metadataRevision <= 0) {
                throw new TokenStorageException(
                    "Android push runtime metadata revision is invalid",
                    new IllegalArgumentException("metadataRevision")
                );
            }

            Snapshot currentSnapshot = snapshot();
            State current = currentSnapshot.state();
            requireUnchangedBinding(expected, currentSnapshot);
            if (current != null
                && normalizedOrigin.equals(current.apiOrigin())
                && metadataRevision == current.metadataRevision()) {
                return current;
            }
            if (current != null && current.hasPendingRevocation()) {
                throw new TokenStorageException(
                    "Previous Android push registration cleanup is still pending",
                    new IllegalStateException("pendingRevocation")
                );
            }

            String pendingRevocationAuthToken = current != null
                && current.hasServerRegistration()
                ? normalizePendingAuthToken(
                    current.hasPendingRebind()
                        && normalizedOrigin.equals(current.pendingRebindApiOrigin())
                        ? current.pendingRebindAuthToken()
                        : previousAuthToken
                )
                : null;
            if (current != null
                && current.hasServerRegistration()
                && pendingRevocationAuthToken == null) {
                throw new TokenStorageException(
                    "Android push revocation authority is unavailable",
                    new IllegalArgumentException("previousAuthToken")
                );
            }
            String pendingRevocationApiOrigin = current != null
                && current.hasServerRegistration()
                ? current.apiOrigin()
                : null;
            String pendingRevocationInstallationId = current != null
                && current.hasServerRegistration()
                ? current.installationId()
                : null;
            boolean revokePreviousAuthentication = pendingRevocationAuthToken != null
                && !normalizedOrigin.equals(current.apiOrigin());

            State replacement = new State(
                normalizedOrigin,
                metadataRevision,
                installationIdFactory.create(),
                null,
                0,
                null,
                null,
                null,
                0,
                pendingRevocationApiOrigin,
                pendingRevocationInstallationId,
                pendingRevocationAuthToken,
                revokePreviousAuthentication,
                null,
                null,
                false
            );
            save(
                replacement,
                false,
                replacement.hasPendingRevocation()
            );
            return replacement;
        }
    }

    void prepareRuntimeRebind(
        String nextApiOrigin,
        String previousAuthToken
    ) throws TokenStorageException {
        synchronized (STATE_TRANSITION) {
            prepareRuntimeRebind(nextApiOrigin, previousAuthToken, null);
        }
    }

    /**
     * Stages a runtime rebind, applying only while the binding still matches
     * {@code expected}. See {@link #requireUnchangedBinding}.
     */
    Snapshot prepareRuntimeRebind(
        String nextApiOrigin,
        String previousAuthToken,
        Snapshot expected
    ) throws TokenStorageException {
        synchronized (STATE_TRANSITION) {
            String normalizedOrigin = requireApiOrigin(nextApiOrigin);
            Snapshot currentSnapshot = snapshot();
            State current = currentSnapshot.state();
            requireUnchangedBinding(expected, currentSnapshot);
            if (current == null
                || !current.hasServerRegistration()) {
                return currentSnapshot;
            }
            if (current.hasPendingRevocation()) {
                throw new TokenStorageException(
                    "Previous Android push registration cleanup is still pending",
                    new IllegalStateException("pendingRevocation")
                );
            }
            String normalizedAuthToken = normalizePendingAuthToken(previousAuthToken);
            if (normalizedAuthToken == null) {
                throw new TokenStorageException(
                    "Android push rebind authority is unavailable",
                    new IllegalArgumentException("previousAuthToken")
                );
            }
            State prepared = new State(
                current.apiOrigin(),
                current.metadataRevision(),
                current.installationId(),
                current.token(),
                current.tokenReceivedAt(),
                current.registeredFingerprint,
                current.registeredCredentialFingerprint,
                current.registeredAuthorityFingerprint,
                current.registeredAt,
                current.pendingRevocationApiOrigin(),
                current.pendingRevocationInstallationId(),
                current.pendingRevocationAuthToken(),
                current.pendingRevocationRequiresAuthenticationLogout(),
                normalizedOrigin,
                normalizedAuthToken,
                current.isReconfigurationRequired()
            );
            long stagedGeneration = currentSnapshot.rebindGeneration() + 1L;
            save(prepared, false, false, stagedGeneration);
            return new Snapshot(
                prepared,
                currentSnapshot.tokenRotationRequired(),
                stagedGeneration
            );
        }
    }

    void prepareRuntimeReset(String authToken)
        throws TokenStorageException {
        synchronized (STATE_TRANSITION) {
            State current = load();
            if (current == null) {
                return;
            }
            if (current.hasPendingRevocation()) {
                if (current.hasServerRegistration()) {
                    throw new TokenStorageException(
                        "Previous Android push registration cleanup is still pending",
                        new IllegalStateException("pendingRevocation")
                    );
                }
                String pendingAuthToken = current.pendingRevocationAuthToken();
                if (current.apiOrigin().equals(current.pendingRevocationApiOrigin())) {
                    String currentAuthToken = normalizePendingAuthToken(authToken);
                    if (currentAuthToken != null) {
                        pendingAuthToken = currentAuthToken;
                    }
                }
                State prepared = new State(
                    current.apiOrigin(),
                    current.metadataRevision(),
                    current.installationId(),
                    current.token(),
                    current.tokenReceivedAt(),
                    current.registeredFingerprint,
                    current.registeredCredentialFingerprint,
                    current.registeredAuthorityFingerprint,
                    current.registeredAt,
                    current.pendingRevocationApiOrigin(),
                    current.pendingRevocationInstallationId(),
                    pendingAuthToken,
                    true,
                    null,
                    null,
                    current.isReconfigurationRequired()
                );
                save(prepared);
                return;
            }
            if (!current.hasServerRegistration()) {
                return;
            }
            prepareRuntimeRebind(current.apiOrigin(), authToken);
        }
    }

    void retainLegacyInstallationForRevocation(
        String installationId,
        String authToken
    ) throws TokenStorageException {
        synchronized (STATE_TRANSITION) {
            String normalizedInstallationId = installationId == null
                ? ""
                : installationId.trim();
            if (!isUuid(normalizedInstallationId)) {
                throw new TokenStorageException(
                    "Legacy Android push installation identifier is invalid",
                    new IllegalArgumentException("installationId")
                );
            }
            State current = load();
            if (current == null) {
                throw new TokenStorageException(
                    "Android push runtime binding is unavailable",
                    new IllegalStateException("runtimeBinding")
                );
            }
            if (normalizedInstallationId.equals(current.installationId())) {
                return;
            }
            if (current.hasPendingRevocation()) {
                if (current.apiOrigin().equals(current.pendingRevocationApiOrigin())
                    && normalizedInstallationId.equals(
                        current.pendingRevocationInstallationId()
                    )) {
                    return;
                }
                throw new TokenStorageException(
                    "Previous Android push registration cleanup is still pending",
                    new IllegalStateException("pendingRevocation")
                );
            }
            String normalizedAuthToken = normalizePendingAuthToken(authToken);
            if (normalizedAuthToken == null) {
                throw new TokenStorageException(
                    "Legacy Android push revocation authority is unavailable",
                    new IllegalArgumentException("authToken")
                );
            }
            State retained = new State(
                current.apiOrigin(),
                current.metadataRevision(),
                current.installationId(),
                current.token(),
                current.tokenReceivedAt(),
                current.registeredFingerprint,
                current.registeredCredentialFingerprint,
                current.registeredAuthorityFingerprint,
                current.registeredAt,
                current.apiOrigin(),
                normalizedInstallationId,
                normalizedAuthToken,
                false,
                current.pendingRebindApiOrigin(),
                current.pendingRebindAuthToken(),
                current.isReconfigurationRequired()
            );
            save(retained, false, true);
        }
    }

    State retainCurrentRegistrationForRevocation(
        String authToken,
        boolean revokeAuthentication
    )
        throws TokenStorageException {
        synchronized (STATE_TRANSITION) {
            return retainCurrentRegistrationForRevocation(
                authToken,
                revokeAuthentication,
                null
            );
        }
    }

    /**
     * Retains the current registration for revocation, applying only while the
     * binding still matches {@code expected}. See {@link #requireUnchangedBinding}.
     */
    State retainCurrentRegistrationForRevocation(
        String authToken,
        boolean revokeAuthentication,
        Snapshot expected
    )
        throws TokenStorageException {
        synchronized (STATE_TRANSITION) {
            Snapshot currentSnapshot = snapshot();
            State current = currentSnapshot.state();
            requireUnchangedBinding(expected, currentSnapshot);
            if (current == null || !current.hasServerRegistration()) {
                return current;
            }
            if (current.hasPendingRevocation()) {
                throw new TokenStorageException(
                    "Previous Android push registration cleanup is still pending",
                    new IllegalStateException("pendingRevocation")
                );
            }
            String retainedAuthToken = normalizePendingAuthToken(
                authToken != null
                    ? authToken
                    : current.pendingRebindAuthToken()
            );
            if (retainedAuthToken == null) {
                throw new TokenStorageException(
                    "Android push revocation authority is unavailable",
                    new IllegalArgumentException("authToken")
                );
            }
            State retained = new State(
                current.apiOrigin(),
                current.metadataRevision(),
                installationIdFactory.create(),
                current.token(),
                current.tokenReceivedAt(),
                null,
                null,
                null,
                0,
                current.apiOrigin(),
                current.installationId(),
                retainedAuthToken,
                revokeAuthentication,
                null,
                null,
                false
            );
            boolean tokenRotationComplete = current.tokenChangedSinceRegistration();
            save(
                retained,
                tokenRotationComplete,
                !tokenRotationComplete
            );
            return retained;
        }
    }

    State invalidateCurrentIdentityForTokenRotation()
        throws TokenStorageException {
        synchronized (STATE_TRANSITION) {
            State current = load();
            if (current == null) {
                invalidateUnreadableIdentityForTokenRotation();
                return null;
            }
            if (current.hasServerRegistration()) {
                throw new TokenStorageException(
                    "Android push registration must be retained before identity rotation",
                    new IllegalStateException("serverRegistration")
                );
            }
            if (!current.hasPendingRevocation()) {
                invalidateUnreadableIdentityForTokenRotation();
                return null;
            }
            State retained = replacementRetainingPendingRevocation(current);
            save(retained, false, true);
            return retained;
        }
    }

    private State replacementRetainingPendingRevocation(State current) {
        return new State(
            current.apiOrigin(),
            current.metadataRevision(),
            installationIdFactory.create(),
            null,
            0,
            null,
            null,
            null,
            0,
            current.pendingRevocationApiOrigin(),
            current.pendingRevocationInstallationId(),
            current.pendingRevocationAuthToken(),
            current.pendingRevocationRequiresAuthenticationLogout(),
            null,
            null,
            false
        );
    }

    State rotateIdentityForPendingRuntimeClear()
        throws TokenStorageException {
        synchronized (STATE_TRANSITION) {
            State current = load();
            if (current == null
                || !current.hasPendingRevocation()
                || current.hasServerRegistration()) {
                return current;
            }
            State retained = replacementRetainingPendingRevocation(current);
            save(retained);
            return retained;
        }
    }

    /** Cancels only the staging still owned by the validated snapshot. */
    boolean cancelPreparedRuntimeRebind(
        String expectedApiOrigin,
        Snapshot expected
    ) throws TokenStorageException {
        synchronized (STATE_TRANSITION) {
            Snapshot observed = snapshot();
            State current = observed.state();
            State previous = expected.state();
            boolean wasPending = previous != null && previous.hasPendingRebind();
            boolean isPending = current != null && current.hasPendingRebind();
            if (!sameSnapshotBinding(expected, observed) || wasPending != isPending) {
                return false;
            }
            if (!isPending) {
                return true;
            }
            if (!current.pendingRebindApiOrigin().equals(requireApiOrigin(expectedApiOrigin))) {
                return false;
            }
            save(withoutPendingRebind(current));
            return true;
        }
    }

    State recordToken(
        String expectedApiOrigin,
        int expectedMetadataRevision,
        String expectedInstallationId,
        String token
    ) throws TokenStorageException {
        synchronized (STATE_TRANSITION) {
            State current = load();
            String normalizedOrigin = requireApiOrigin(expectedApiOrigin);
            String normalizedInstallationId = requireInstallationId(
                expectedInstallationId
            );
            if (current == null
                || !current.apiOrigin().equals(normalizedOrigin)
                || current.metadataRevision() != expectedMetadataRevision
                || !current.installationId().equals(normalizedInstallationId)) {
                return current;
            }
            String normalizedToken = normalizeToken(token);
            if (normalizedToken.equals(current.token())) {
                return current;
            }
            long latestTransitionAt = Math.max(
                current.tokenReceivedAt(),
                current.registeredAt
            );
            if (latestTransitionAt == Long.MAX_VALUE) {
                throw new TokenStorageException(
                    "Android push token timestamp cannot advance",
                    new IllegalStateException("tokenReceivedAt")
                );
            }

            State updated = new State(
                current.apiOrigin(),
                current.metadataRevision(),
                current.installationId(),
                normalizedToken,
                Math.max(clock.currentTimeMillis(), latestTransitionAt + 1L),
                current.registeredFingerprint,
                current.registeredCredentialFingerprint,
                current.registeredAuthorityFingerprint,
                current.registeredAt,
                current.pendingRevocationApiOrigin(),
                current.pendingRevocationInstallationId(),
                current.pendingRevocationAuthToken(),
                current.pendingRevocationRequiresAuthenticationLogout(),
                current.pendingRebindApiOrigin(),
                current.pendingRebindAuthToken(),
                current.isReconfigurationRequired()
            );
            save(updated, true);
            return updated;
        }
    }

    State markRegistered(
        Snapshot expected,
        String registrationFingerprint,
        String credentialFingerprint,
        String authority
    ) throws TokenStorageException {
        synchronized (STATE_TRANSITION) {
            Snapshot currentSnapshot = snapshot();
            State current = currentSnapshot.state();
            if (expected == null
                || !expected.canApplyRegistrationResponseTo(currentSnapshot)
                || expected.state() == null
                || expected.state().token() == null) {
                return null;
            }
            String normalizedFingerprint;
            String normalizedCredentialFingerprint;
            String authorityFingerprint = AndroidPushRegistrationCoordinator.sha256(authority);
            try {
                normalizedFingerprint = normalizeRegistrationFingerprint(
                    registrationFingerprint
                );
                normalizedCredentialFingerprint = normalizeRegistrationFingerprint(
                    credentialFingerprint
                );
            } catch (IllegalArgumentException exception) {
                throw new TokenStorageException(
                    "Android push registration fingerprint is invalid",
                    exception
                );
            }
            State registered = new State(
                current.apiOrigin(),
                current.metadataRevision(),
                current.installationId(),
                current.token(),
                current.tokenReceivedAt(),
                normalizedFingerprint,
                normalizedCredentialFingerprint,
                authorityFingerprint,
                Math.max(
                    clock.currentTimeMillis(),
                    Math.max(
                        expected.state().tokenReceivedAt(),
                        current.registeredAt
                    )
                ),
                current.pendingRevocationApiOrigin(),
                current.pendingRevocationInstallationId(),
                current.pendingRevocationAuthToken(),
                current.pendingRevocationRequiresAuthenticationLogout(),
                current.pendingRebindApiOrigin(),
                current.pendingRebindAuthToken(),
                current.isReconfigurationRequired()
            );
            save(registered);
            return registered;
        }
    }

    State markReconfigurationRequired(Snapshot expected)
        throws TokenStorageException {
        synchronized (STATE_TRANSITION) {
            Snapshot currentSnapshot = snapshot();
            State current = currentSnapshot.state();
            if (expected == null
                || !expected.canApplyRegistrationResponseTo(currentSnapshot)) {
                return null;
            }
            if (current.isReconfigurationRequired()) {
                return current;
            }
            State rejected = new State(
                current.apiOrigin(),
                current.metadataRevision(),
                current.installationId(),
                current.token(),
                current.tokenReceivedAt(),
                current.registeredFingerprint,
                current.registeredCredentialFingerprint,
                current.registeredAuthorityFingerprint,
                current.registeredAt,
                current.pendingRevocationApiOrigin(),
                current.pendingRevocationInstallationId(),
                current.pendingRevocationAuthToken(),
                current.pendingRevocationRequiresAuthenticationLogout(),
                current.pendingRebindApiOrigin(),
                current.pendingRebindAuthToken(),
                true
            );
            save(rejected);
            return rejected;
        }
    }

    State clearRegistrationAuthority() throws TokenStorageException {
        synchronized (STATE_TRANSITION) {
            State current = load();
            if (current == null) {
                return current;
            }
            State cleared = new State(
                current.apiOrigin(),
                current.metadataRevision(),
                current.installationId(),
                current.token(),
                current.tokenReceivedAt(),
                null,
                null,
                null,
                0,
                null,
                null,
                null,
                false,
                null,
                null,
                current.isReconfigurationRequired()
            );
            save(cleared);
            return cleared;
        }
    }

    State clearPendingRevocation(
        String expectedApiOrigin,
        String expectedInstallationId,
        String expectedAuthToken
    ) throws TokenStorageException {
        synchronized (STATE_TRANSITION) {
            State current = load();
            if (current == null
                || !current.hasPendingRevocation(
                    expectedApiOrigin,
                    expectedInstallationId,
                    expectedAuthToken
                )) {
                return current;
            }
            State cleared = new State(
                current.apiOrigin(),
                current.metadataRevision(),
                current.installationId(),
                current.token(),
                current.tokenReceivedAt(),
                current.registeredFingerprint,
                current.registeredCredentialFingerprint,
                current.registeredAuthorityFingerprint,
                current.registeredAt,
                null,
                null,
                null,
                false,
                current.pendingRebindApiOrigin(),
                current.pendingRebindAuthToken(),
                current.isReconfigurationRequired()
            );
            save(cleared, false, false, null, current);
            return cleared;
        }
    }

    boolean markPendingRevocationAuthorityRejected(
        String expectedApiOrigin,
        String expectedInstallationId,
        String expectedAuthToken
    ) throws TokenStorageException {
        synchronized (STATE_TRANSITION) {
            State current = load();
            if (current == null
                || !current.hasPendingRevocation(
                    expectedApiOrigin,
                    expectedInstallationId,
                    expectedAuthToken
                )) {
                return false;
            }
            boolean rejectedPreparedRebind = current.hasPendingRebind()
                && expectedAuthToken.equals(current.pendingRebindAuthToken());
            State cleared = new State(
                current.apiOrigin(),
                current.metadataRevision(),
                current.installationId(),
                current.token(),
                current.tokenReceivedAt(),
                current.registeredFingerprint,
                current.registeredCredentialFingerprint,
                current.registeredAuthorityFingerprint,
                current.registeredAt,
                null,
                null,
                null,
                false,
                rejectedPreparedRebind ? null : current.pendingRebindApiOrigin(),
                rejectedPreparedRebind ? null : current.pendingRebindAuthToken(),
                current.isReconfigurationRequired()
            );
            save(cleared, false, false, null, current);
            return true;
        }
    }

    State load() throws TokenStorageException {
        synchronized (STATE_TRANSITION) {
            try {
                String ciphertext = preferences.getString(STATE_CIPHERTEXT_KEY, null);
                String initializationVector = preferences.getString(STATE_IV_KEY, null);
                if (ciphertext == null && initializationVector == null) {
                    return null;
                }
                if (ciphertext == null || initializationVector == null) {
                    throw new JSONException("Incomplete Android push identity state");
                }
                String plaintext = cipher.decrypt(
                    new EncryptedTokenPayload(ciphertext, initializationVector)
                );
                JSONObject json = new JSONObject(plaintext);
                if (requirePositiveInteger(json, "schemaVersion")
                    != STATE_SCHEMA_VERSION) {
                    throw new JSONException("Unsupported Android push identity schema");
                }
                String apiOrigin = requireApiOrigin(json.getString("apiOrigin"));
                int metadataRevision = requirePositiveInteger(
                    json,
                    "metadataRevision"
                );
                String installationId = json.getString("installationId").trim();
                if (!isUuid(installationId)) {
                    throw new JSONException("Invalid Android push identity state");
                }
                long tokenReceivedAt = requireNonNegativeLong(
                    json,
                    "tokenReceivedAt"
                );
                long registeredAt = requireNonNegativeLong(json, "registeredAt");
                String token = json.has("token") ? normalizeToken(json.getString("token")) : null;
                String registeredFingerprint = json.has("registeredFingerprint")
                    ? json.getString("registeredFingerprint").trim()
                    : null;
                if (registeredFingerprint != null
                    && !registeredFingerprint.matches("[0-9a-f]{64}")) {
                    throw new JSONException("Invalid Android push registration fingerprint");
                }
                String registeredCredentialFingerprint = json.has(
                    "registeredCredentialFingerprint"
                )
                    ? json.getString("registeredCredentialFingerprint").trim()
                    : null;
                if (registeredCredentialFingerprint != null
                    && !registeredCredentialFingerprint.matches("[0-9a-f]{64}")) {
                    throw new JSONException(
                        "Invalid Android push registration credential fingerprint"
                    );
                }
                String registeredAuthorityFingerprint = json.has("registeredAuthorityFingerprint")
                    ? normalizeRegistrationFingerprint(json.getString("registeredAuthorityFingerprint"))
                    : null;
                if ((registeredFingerprint == null
                        && (registeredCredentialFingerprint != null
                            || registeredAuthorityFingerprint != null
                            || registeredAt != 0))
                    || (registeredFingerprint != null
                        && (registeredAt == 0 || token == null))) {
                    throw new JSONException(
                        "Inconsistent Android push registration metadata"
                    );
                }
                String pendingRevocationApiOrigin = json.has(
                    "pendingRevocationApiOrigin"
                )
                    ? requireApiOrigin(json.getString("pendingRevocationApiOrigin"))
                    : null;
                String pendingRevocationInstallationId = json.has(
                    "pendingRevocationInstallationId"
                )
                    ? json.getString("pendingRevocationInstallationId").trim()
                    : null;
                String pendingRevocationAuthToken = json.has(
                    "pendingRevocationAuthToken"
                )
                    ? normalizePendingAuthToken(
                        json.getString("pendingRevocationAuthToken")
                    )
                    : null;
                boolean pendingRevocationRequiresAuthenticationLogout =
                    optionalBoolean(
                        json,
                        "pendingRevocationRequiresAuthenticationLogout",
                        false
                    );
                String pendingRebindApiOrigin = json.has("pendingRebindApiOrigin")
                    ? requireApiOrigin(json.getString("pendingRebindApiOrigin"))
                    : null;
                String pendingRebindAuthToken = json.has("pendingRebindAuthToken")
                    ? normalizePendingAuthToken(json.getString("pendingRebindAuthToken"))
                    : null;
                boolean reconfigurationRequired = optionalBoolean(
                    json,
                    "reconfigurationRequired",
                    false
                );
                if ((pendingRevocationApiOrigin == null)
                        != (pendingRevocationInstallationId == null)
                    || (pendingRevocationInstallationId != null
                        && !isUuid(pendingRevocationInstallationId))
                    || (pendingRevocationAuthToken != null
                        && pendingRevocationApiOrigin == null)
                    || (pendingRevocationApiOrigin != null
                        && pendingRevocationAuthToken == null)
                    || (pendingRevocationRequiresAuthenticationLogout
                        && pendingRevocationAuthToken == null)
                    || (pendingRebindAuthToken != null
                        && pendingRebindApiOrigin == null)
                    || (pendingRebindApiOrigin != null
                        && pendingRebindAuthToken == null)) {
                    throw new JSONException("Invalid pending Android push revocation");
                }
                return new State(
                    apiOrigin,
                    metadataRevision,
                    installationId,
                    token,
                    tokenReceivedAt,
                    registeredFingerprint,
                    registeredCredentialFingerprint,
                    registeredAuthorityFingerprint,
                    registeredAt,
                    pendingRevocationApiOrigin,
                    pendingRevocationInstallationId,
                    pendingRevocationAuthToken,
                    pendingRevocationRequiresAuthenticationLogout,
                    pendingRebindApiOrigin,
                    pendingRebindAuthToken,
                    reconfigurationRequired
                );
            } catch (JSONException | IllegalArgumentException | ClassCastException exception) {
                quarantineUnreadableIdentity();
                throw new TokenStorageException(
                    "Failed to decode Android push identity",
                    exception
                );
            } catch (TokenStorageException exception) {
                quarantineUnreadableIdentity();
                throw exception;
            }
        }
    }

    boolean requiresTokenRotation() throws TokenStorageException {
        synchronized (STATE_TRANSITION) {
            try {
                return preferences.getBoolean(TOKEN_ROTATION_REQUIRED_KEY, false);
            } catch (ClassCastException exception) {
                quarantineUnreadableIdentity();
                throw new TokenStorageException(
                    "Failed to decode Android push token rotation requirement",
                    exception
                );
            }
        }
    }

    Snapshot snapshot() throws TokenStorageException {
        synchronized (STATE_TRANSITION) {
            return new Snapshot(load(), requiresTokenRotation(), rebindGeneration());
        }
    }

    private long rebindGeneration() {
        try {
            return preferences.getLong(REBIND_GENERATION_KEY, 0L);
        } catch (ClassCastException exception) {
            return 0L;
        }
    }

    void clear() throws TokenStorageException {
        synchronized (STATE_TRANSITION) {
            if (!preferences.edit()
                .remove(STATE_CIPHERTEXT_KEY)
                .remove(STATE_IV_KEY)
                .remove(TOKEN_ROTATION_REQUIRED_KEY)
                .putLong(REBIND_GENERATION_KEY, rebindGeneration() + 1L)
                .commit()) {
                throw new TokenStorageException(
                    "Failed to clear Android push identity",
                    new IllegalStateException("SharedPreferences commit failed")
                );
            }
        }
    }

    void restore(State state) throws TokenStorageException {
        synchronized (STATE_TRANSITION) {
            if (state == null) {
                clear();
                return;
            }
            save(state);
        }
    }

    void restore(Snapshot snapshot) throws TokenStorageException {
        synchronized (STATE_TRANSITION) {
            if (snapshot == null) {
                throw new TokenStorageException(
                    "Android push identity snapshot is unavailable",
                    new IllegalArgumentException("snapshot")
                );
            }
            if (snapshot.state == null) {
                SharedPreferences.Editor editor = preferences.edit()
                    .remove(STATE_CIPHERTEXT_KEY)
                    .remove(STATE_IV_KEY);
                if (snapshot.tokenRotationRequired) {
                    editor.putBoolean(TOKEN_ROTATION_REQUIRED_KEY, true);
                } else {
                    editor.remove(TOKEN_ROTATION_REQUIRED_KEY);
                }
                if (!editor.commit()) {
                    throw new TokenStorageException(
                        "Failed to restore Android push identity",
                        new IllegalStateException("SharedPreferences commit failed")
                    );
                }
                return;
            }
            save(
                snapshot.state,
                !snapshot.tokenRotationRequired,
                snapshot.tokenRotationRequired
            );
        }
    }

    private void save(State state) throws TokenStorageException {
        save(state, false, false);
    }

    private void save(State state, boolean completeTokenRotation)
        throws TokenStorageException {
        save(state, completeTokenRotation, false);
    }

    private void save(
        State state,
        boolean completeTokenRotation,
        boolean requireTokenRotation
    ) throws TokenStorageException {
        save(state, completeTokenRotation, requireTokenRotation, null);
    }

    private void save(
        State state,
        boolean completeTokenRotation,
        boolean requireTokenRotation,
        Long stagedGeneration
    ) throws TokenStorageException {
        save(state, completeTokenRotation, requireTokenRotation, stagedGeneration, null);
    }

    private void save(
        State state,
        boolean completeTokenRotation,
        boolean requireTokenRotation,
        Long stagedGeneration,
        State completedRevocation
    ) throws TokenStorageException {
        try {
            EncryptedTokenPayload encrypted = cipher.encrypt(state.toJson().toString());
            SharedPreferences.Editor editor = preferences.edit()
                .putString(STATE_CIPHERTEXT_KEY, encrypted.getCiphertext())
                .putString(STATE_IV_KEY, encrypted.getInitializationVector());
            if (completedRevocation != null
                && completedRevocation.pendingRevocationRequiresAuthenticationLogout()) {
                authReleases.append(
                    editor,
                    completedRevocation.pendingRevocationApiOrigin(),
                    completedRevocation.pendingRevocationAuthToken()
                );
            }
            if (stagedGeneration != null) {
                editor.putLong(REBIND_GENERATION_KEY, stagedGeneration);
            }
            if (completeTokenRotation) {
                editor.remove(TOKEN_ROTATION_REQUIRED_KEY);
            } else if (requireTokenRotation) {
                editor.putBoolean(TOKEN_ROTATION_REQUIRED_KEY, true);
            }
            if (!editor.commit()) {
                throw new TokenStorageException(
                    "Failed to persist Android push identity",
                    new IllegalStateException("SharedPreferences commit failed")
                );
            }
        } catch (JSONException exception) {
            throw new TokenStorageException(
                "Failed to encode Android push identity",
                exception
            );
        }
    }

    void invalidateIdentityForTokenRotation()
        throws TokenStorageException {
        synchronized (STATE_TRANSITION) {
            invalidateCurrentIdentityForTokenRotation();
        }
    }

    private void invalidateUnreadableIdentityForTokenRotation()
        throws TokenStorageException {
        if (!preferences.edit()
            .remove(STATE_CIPHERTEXT_KEY)
            .remove(STATE_IV_KEY)
            .putBoolean(TOKEN_ROTATION_REQUIRED_KEY, true)
            .commit()) {
            throw new TokenStorageException(
                "Failed to invalidate unreadable Android push identity",
                new IllegalStateException("SharedPreferences commit failed")
            );
        }
    }

    private void quarantineUnreadableIdentity() throws TokenStorageException {
        if (!authReleases.hasEntries()) {
            invalidateUnreadableIdentityForTokenRotation();
            return;
        }
        // A release may be waiting for this installation ID. Keep the protected
        // record unusable for registration while its cipher or storage recovers.
        if (!preferences.edit().putBoolean(TOKEN_ROTATION_REQUIRED_KEY, true).commit()) {
            throw new TokenStorageException("Failed to quarantine Android push identity", null);
        }
    }

    /**
     * Fails unless the durable binding still matches what the caller validated.
     *
     * <p>Every transition that acts on a caller credential validates it against a
     * loaded state and then mutates a state this class reloads. Without this
     * check the two can differ, and the credential of one binding would be
     * retained for another. A {@code null} expectation means the caller has none,
     * which is only true for the initial binding.</p>
     */
    private void requireUnchangedBinding(Snapshot expected, Snapshot current)
        throws TokenStorageException {
        if (expected == null) {
            return;
        }
        if (!sameSnapshotBinding(expected, current)) {
            throw new TokenStorageException(
                "Android push runtime binding changed before the transition applied",
                new IllegalStateException("runtimeBinding")
            );
        }
    }

    private static boolean sameSnapshotBinding(Snapshot expected, Snapshot current) {
        return expected.rebindGeneration() == current.rebindGeneration()
            && sameBinding(expected.state(), current.state());
    }

    /** An absent binding matches an absent binding; see {@link #requireUnchangedBinding}. */
    private static boolean sameBinding(State left, State right) {
        return (left == null && right == null)
            || sameRegistrationBinding(left, right);
    }

    private static boolean sameRegistrationBinding(State left, State right) {
        return left != null
            && right != null
            && left.apiOrigin().equals(right.apiOrigin())
            && left.metadataRevision() == right.metadataRevision()
            && left.installationId().equals(right.installationId());
    }

    private static State withoutPendingRebind(State current) {
        return new State(
            current.apiOrigin(),
            current.metadataRevision(),
            current.installationId(),
            current.token(),
            current.tokenReceivedAt(),
            current.registeredFingerprint,
            current.registeredCredentialFingerprint,
            current.registeredAuthorityFingerprint,
            current.registeredAt,
            current.pendingRevocationApiOrigin(),
            current.pendingRevocationInstallationId(),
            current.pendingRevocationAuthToken(),
            current.pendingRevocationRequiresAuthenticationLogout(),
            null,
            null,
            current.isReconfigurationRequired()
        );
    }

    /** Returns the canonical origin, or {@code null} when it is not a bare HTTPS origin. */
    static String normalizeApiOrigin(String value) {
        try {
            return requireApiOrigin(value);
        } catch (TokenStorageException exception) {
            return null;
        }
    }

    private static String requireApiOrigin(String value) throws TokenStorageException {
        String normalized = value == null ? "" : value.trim();
        try {
            URI parsed = new URI(normalized);
            String host = parsed.getHost();
            int port = parsed.getPort();
            if (!"https".equalsIgnoreCase(parsed.getScheme())
                || host == null
                || host.isEmpty()
                || parsed.getRawUserInfo() != null
                || (parsed.getRawPath() != null && !parsed.getRawPath().isEmpty())
                || parsed.getRawQuery() != null
                || parsed.getRawFragment() != null
                || (port != -1 && (port < 1 || port > 65535))
                || (parsed.getRawAuthority() != null
                    && parsed.getRawAuthority().endsWith(":"))) {
                throw new URISyntaxException(normalized, "not a bare HTTPS origin");
            }

            String normalizedHost = host.toLowerCase(Locale.ROOT);
            if (normalizedHost.indexOf(':') >= 0
                && !normalizedHost.startsWith("[")) {
                normalizedHost = "[" + normalizedHost + "]";
            }
            return "https://"
                + normalizedHost
                + (port == -1 || port == 443 ? "" : ":" + port);
        } catch (URISyntaxException exception) {
            throw new TokenStorageException(
                "Android push runtime origin is invalid",
                new IllegalArgumentException("apiOrigin", exception)
            );
        }
    }

    private static String normalizeRegistrationFingerprint(String value) {
        String normalized = value == null ? "" : value.trim();
        if (!normalized.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("registrationFingerprint");
        }
        return normalized;
    }

    private static String normalizePendingAuthToken(String value)
        throws TokenStorageException {
        if (value == null) {
            return null;
        }
        String normalized = value.trim();
        if (normalized.isEmpty()
            || normalized.length() > MAX_AUTH_TOKEN_CHARACTERS) {
            throw new TokenStorageException(
                "Android push revocation authority is invalid",
                new IllegalArgumentException("pendingRevocationAuthToken")
            );
        }
        return normalized;
    }

    private static String normalizeToken(String value) throws TokenStorageException {
        String normalized = value == null ? "" : value.trim();
        if (normalized.isEmpty() || normalized.length() > MAX_PUSH_TOKEN_CHARACTERS) {
            throw new TokenStorageException(
                "Android push token is invalid",
                new IllegalArgumentException("token")
            );
        }
        return normalized;
    }

    private static int requirePositiveInteger(JSONObject json, String key)
        throws JSONException {
        Object value = json.get(key);
        if (!(value instanceof Number)) {
            throw new JSONException(key + " must be an integer");
        }
        Number number = (Number) value;
        double numericValue = number.doubleValue();
        int normalized = number.intValue();
        if (!Double.isFinite(numericValue)
            || numericValue != normalized
            || normalized <= 0) {
            throw new JSONException(key + " must be a positive integer");
        }
        return normalized;
    }

    private static long requireNonNegativeLong(JSONObject json, String key)
        throws JSONException {
        Object value = json.get(key);
        if (!(value instanceof Number)) {
            throw new JSONException(key + " must be an integer");
        }
        Number number = (Number) value;
        double numericValue = number.doubleValue();
        long normalized = number.longValue();
        if (!Double.isFinite(numericValue)
            || numericValue != normalized
            || normalized < 0) {
            throw new JSONException(key + " must be a non-negative integer");
        }
        return normalized;
    }

    private static boolean optionalBoolean(
        JSONObject json,
        String key,
        boolean defaultValue
    ) throws JSONException {
        if (!json.has(key)) {
            return defaultValue;
        }
        Object value = json.get(key);
        if (!(value instanceof Boolean)) {
            throw new JSONException(key + " must be a boolean");
        }
        return (Boolean) value;
    }

    private static String requireInstallationId(String value)
        throws TokenStorageException {
        String normalized = value == null ? "" : value.trim();
        if (!isUuid(normalized)) {
            throw new TokenStorageException(
                "Android push installation identifier is invalid",
                new IllegalArgumentException("installationId")
            );
        }
        return normalized;
    }

    private static boolean isUuid(String value) {
        try {
            UUID.fromString(value);
            return true;
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }
}
