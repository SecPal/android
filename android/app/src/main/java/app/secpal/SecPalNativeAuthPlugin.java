/*
 * SPDX-FileCopyrightText: 2026 SecPal Contributors
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

package app.secpal;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.os.Build;

import com.getcapacitor.JSObject;
import com.getcapacitor.Logger;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

@CapacitorPlugin(name = "SecPalNativeAuth")
public class SecPalNativeAuthPlugin extends Plugin {
    static final String NATIVE_AUTH_PREFERENCES_NAME = "secpal_native_auth";
    private static final String API_BASE_URL_PREFERENCE_KEY = "api_base_url";
    private static final String RUNTIME_BOOTSTRAP_PREFERENCE_KEY = "runtime_bootstrap";
    private static final String ANDROID_PUSH_TOKEN_ERROR_EVENT = "androidPushTokenError";
    private static final String NATIVE_AUTH_LIFECYCLE_CHANGED_EVENT =
        "nativeAuthLifecycleChanged";
    private static final String DEFERRED_SESSION_RELEASE_REQUEST = "deferred-session-release";
    private static final String VAULT_ROOT_KEY_BRIDGE_UNSUPPORTED_MESSAGE =
        "Android offline vault root keys cannot be bridged into WebView JavaScript";
    private static final String VAULT_ROOT_KEY_BRIDGE_UNSUPPORTED_CODE =
        "VAULT_ROOT_KEY_BRIDGE_UNSUPPORTED";
    private static final int MAX_LOGIN_EMAIL_CHARACTERS = 320;
    private static final int MAX_LOGIN_PASSWORD_CHARACTERS = 4 * 1024;
    static final int MAX_RUNTIME_DISPLAY_NAME_CHARACTERS = 256;
    static final int MAX_RUNTIME_URL_CHARACTERS = 2 * 1024;
    private static final int MAX_RUNTIME_METADATA_CHARACTERS = 64 * 1024;
    static final int MAX_PASSKEY_OPTIONS_CHARACTERS = 1024 * 1024;

    @FunctionalInterface
    interface NativeAuthenticationRevoker {
        void revoke(String apiOrigin, String token)
            throws IOException, JSONException, NativeAuthHttpException;
    }

    @FunctionalInterface
    interface PushRegistrationRetirement {
        boolean retire() throws TokenStorageException;
    }

    private KeystoreTokenStorage tokenStorage;
    private KeystoreVaultRootKeyWrapper vaultRootKeyWrapper;
    private NativeAuthHttpClient httpClient;
    private NetworkState networkState;
    private NativePasskeyAuthenticator passkeyAuthenticator;
    private AndroidPushRuntimeManager androidPushRuntimeManager;
    private AndroidPushIdentityStorage androidPushIdentityStorage;
    private AndroidPushRebindCoordinator androidPushRebindCoordinator;
    private AndroidPushRegistrationCoordinator androidPushRegistrationCoordinator;
    private NativeAuthInvalidationCoordinator invalidationCoordinator;
    private NativeAuthDeferredSessionRelease deferredSessionRelease;
    private final NativeAuthTaskExecutor taskExecutor = new NativeAuthTaskExecutor();
    private final AtomicBoolean runtimeMutationConfirmationPending = new AtomicBoolean(false);
    private volatile boolean destroyed = false;
    private volatile String apiBaseUrl;

    @Override
    public void load() {
        super.load();
        tokenStorage = new KeystoreTokenStorage(getContext());
        httpClient = new NativeAuthHttpClient();
        androidPushIdentityStorage = new AndroidPushIdentityStorage(getContext());
        androidPushRegistrationCoordinator = new AndroidPushRegistrationCoordinator(
            androidPushIdentityStorage,
            new AndroidPushRegistrationCoordinator.NativeTransport(httpClient),
            new AndroidPushRegistrationCoordinator.ClientMetadata(
                getContext().getString(R.string.app_name),
                BuildConfig.APPLICATION_ID, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE,
                Build.MANUFACTURER, Build.MODEL, Build.VERSION.RELEASE, Build.VERSION.SDK_INT,
                "v1", 4
            ),
            status -> {}
        );
        androidPushRuntimeManager = new AndroidPushRuntimeManager(
            getContext(),
            createAndroidPushMessagingListener()
        );
        androidPushRebindCoordinator = new AndroidPushRebindCoordinator(
            androidPushIdentityStorage,
            new AndroidPushRevocationCoordinator(
                androidPushIdentityStorage, new AndroidPushRevocationCoordinator.NativeTransport(httpClient),
                status -> {}
            ),
            status -> {}
        );
        deferredSessionRelease = new NativeAuthDeferredSessionRelease(
            androidPushIdentityStorage.sessionReleaseJournal(),
            androidPushRebindCoordinator::completeSessionRelease,
            httpClient::logout,
            httpClient::cancelMembership
        );
        invalidationCoordinator = new NativeAuthInvalidationCoordinator(
            tokenStorage,
            this::requestDeferredRelease,
            (origin, authority, cancellation) -> {
                androidPushRebindCoordinator.logout(
                    new AndroidPushRebindCoordinator.Credential(origin, authority), cancellation
                );
                androidPushIdentityStorage.invalidateCurrentIdentityForTokenRotation();
            },
            androidPushRuntimeManager::deleteToken
        );
        JSObject persistedRuntimeBootstrap = getPersistedRuntimeBootstrap();
        if (persistedRuntimeBootstrap == null) {
            try {
                retainInterruptedMembershipRotation(false);
                clearRejectedLegacyRuntimeState(getNativeAuthPreferences(), tokenStorage);
            } catch (TokenStorageException exception) {
                notifySessionInvalidated();
            }
        }
        apiBaseUrl = persistedRuntimeBootstrap != null
            ? persistedRuntimeBootstrap.optString("apiOrigin", null)
            : null;
        schedulePersistedRuntimeBootstrapApplication(
            this::execute,
            getNativeAuthPreferences(),
            tokenStorage,
            androidPushRuntimeManager,
            persistedRuntimeBootstrap,
            appliedBootstrap -> apiBaseUrl = appliedBootstrap != null
                ? appliedBootstrap.optString("apiOrigin", null)
                : null
        );
        vaultRootKeyWrapper = new KeystoreVaultRootKeyWrapper();
        networkState = new NetworkState();
        passkeyAuthenticator = new NativePasskeyAuthenticator();
        retryDeferredSessionRelease();
    }

    @Override
    protected void handleOnDestroy() {
        destroyed = true;
        taskExecutor.shutdownNow();
        super.handleOnDestroy();
    }

    @Override
    protected void handleOnPause() {
        pauseAuthenticatedForLifecycle(
            taskExecutor,
            (event, payload) -> notifyListeners(event, payload, true)
        );
        super.handleOnPause();
    }

    @Override
    protected void handleOnResume() {
        super.handleOnResume();
        resumeAuthenticatedForLifecycle(
            taskExecutor,
            (event, payload) -> notifyListeners(event, payload, true)
        );
        retryDeferredSessionRelease();
    }

    private void retryDeferredSessionRelease() {
        NativeAuthHttpClient.CancellationSignal cancellation = new NativeAuthHttpClient.CancellationSignal();
        taskExecutor.submitAuthenticated(DEFERRED_SESSION_RELEASE_REQUEST, 0, () -> {
            try {
                try {
                    recoverMembershipRotation(DEFERRED_SESSION_RELEASE_REQUEST, cancellation);
                } catch (TokenStorageException exception) {
                    notifySessionInvalidated();
                } catch (IOException | JSONException | NativeAuthHttpException exception) {
                    // Unknown outcomes leave the membership broker fenced until recovery can retry.
                }
                androidPushRebindCoordinator.cleanup(cancellation);
                String authority = tokenStorage.getToken();
                if (deferredSessionRelease.releases(apiBaseUrl, authority)) {
                    // A restart may have occurred after push cleanup was committed
                    // and before the matching active credential was removed.
                    invalidateAuthenticationRequest(DEFERRED_SESSION_RELEASE_REQUEST, cancellation, () -> {});
                    authority = tokenStorage.getToken();
                }
                deferredSessionRelease.drain(apiBaseUrl, authority, cancellation);
                if (authority != null && !cancellation.isCancelled()) {
                    refreshPushToken();
                }
            } catch (TokenStorageException exception) {
                // Unreadable state cannot authorize a logout or removal from the journal.
            }
        }, reason -> cancellation.cancel());
    }

    @PluginMethod
    public void login(PluginCall call) {
        if (!requireOnlyKeys(call, "email", "password")) {
            return;
        }
        String email = requireValue(call, "email", MAX_LOGIN_EMAIL_CHARACTERS);
        String password = requireValue(call, "password", MAX_LOGIN_PASSWORD_CHARACTERS);

        if (email == null || password == null) {
            return;
        }
        long loginGeneration = taskExecutor.captureGeneration();
        String loginApiBaseUrl = apiBaseUrl;
        runAsync(call, () -> {
            try {
                requireNetworkConnection();
                NativeAuthHttpClient.LoginResponse response = httpClient.login(
                    loginApiBaseUrl,
                    email,
                    password
                );
                JSObject payload = new JSObject();
                payload.put("user", response.getUser());
                if (!taskExecutor.completeCredentialReplacement(
                    loginGeneration,
                    () -> replaceNativeCredential(loginApiBaseUrl, response.getToken()),
                    () -> call.resolve(payload)
                )) {
                    call.reject(
                        cancellationMessage("SESSION_INVALIDATED"),
                        "SESSION_INVALIDATED"
                    );
                } else {
                    retryDeferredSessionRelease();
                }
            } catch (IOException | JSONException | NativeAuthHttpException | NetworkUnavailableException exception) {
                rejectSessionBoundCall(call, loginGeneration, exception);
            } catch (TokenStorageException exception) {
                call.reject("Failed to persist Android auth token", "TOKEN_STORAGE_ERROR", exception);
            }
        });
    }

    @PluginMethod
    public void loginWithPasskey(PluginCall call) {
        if (!requireOnlyKeys(call)) {
            return;
        }
        NativePasskeyCapability capability = NativePasskeyCapability.forCurrentDevice();

        if (!requirePasskeyCapability(call, capability)) {
            return;
        }

        long loginGeneration = taskExecutor.captureSessionGeneration();
        String loginApiBaseUrl = apiBaseUrl;
        runAsync(call, () -> {
            try {
                Activity activity = getActivity();

                if (activity == null) {
                    call.reject(
                        "Android passkey sign-in is unavailable because no activity is attached.",
                        "PASSKEY_UNAVAILABLE"
                    );
                    return;
                }

                requireNetworkConnection();

                NativeAuthHttpClient.PasskeyChallenge challenge = httpClient.startTokenPasskeyAuthenticationChallenge(
                    loginApiBaseUrl,
                    NativeAuthHttpClient.buildDeviceName(Build.MANUFACTURER, Build.MODEL)
                );
                String requestJson = PasskeyAuthenticationJson.buildAuthenticationRequestJson(challenge.getPublicKey());
                String authenticationResponseJson = passkeyAuthenticator.authenticate(
                    activity,
                    requestJson,
                    capability
                );
                requireBoundedPasskeyResult(authenticationResponseJson);
                JSObject credential = PasskeyAuthenticationJson.buildAuthenticationVerificationCredential(
                    authenticationResponseJson
                );
                if (!taskExecutor.isSessionGenerationCurrent(loginGeneration)) {
                    call.reject(
                        cancellationMessage("SESSION_INVALIDATED"),
                        "SESSION_INVALIDATED"
                    );
                    return;
                }
                NativeAuthHttpClient.LoginResponse response = httpClient.verifyTokenPasskeyAuthenticationChallenge(
                    loginApiBaseUrl,
                    challenge.getChallengeId(),
                    credential
                );

                JSObject payload = new JSObject();
                payload.put("user", response.getUser());
                if (!taskExecutor.completeSessionCredentialReplacement(
                    loginGeneration,
                    () -> replaceNativeCredential(loginApiBaseUrl, response.getToken()),
                    () -> call.resolve(payload)
                )) {
                    call.reject(
                        cancellationMessage("SESSION_INVALIDATED"),
                        "SESSION_INVALIDATED"
                    );
                } else {
                    retryDeferredSessionRelease();
                }
            } catch (
                IOException
                | JSONException
                | NativeAuthHttpException
                | NetworkUnavailableException
                | PasskeyAuthenticationException exception
            ) {
                rejectPasskeySessionBoundCall(call, loginGeneration, exception);
            } catch (TokenStorageException exception) {
                call.reject("Failed to persist Android auth token", "TOKEN_STORAGE_ERROR", exception);
            }
        });
    }

    @PluginMethod
    public void createPasskeyAttestation(PluginCall call) {
        if (!requireOnlyKeys(call, "publicKey")) {
            return;
        }
        NativePasskeyCapability capability = NativePasskeyCapability.forCurrentDevice();

        if (!requirePasskeyCapability(call, capability)) {
            return;
        }

        JSObject publicKey = call.getObject("publicKey");

        if (publicKey == null) {
            call.reject("Missing required value: publicKey", "INVALID_INPUT");
            return;
        }
        if (!isBoundedJsonObject(publicKey, MAX_PASSKEY_OPTIONS_CHARACTERS)) {
            call.reject("Android passkey options exceed the allowed size", "INVALID_INPUT");
            return;
        }

        runAsync(call, () -> {
            try {
                Activity activity = getActivity();

                if (activity == null) {
                    call.reject(
                        "Android passkey registration is unavailable because no activity is attached.",
                        "PASSKEY_UNAVAILABLE"
                    );
                    return;
                }

                String requestJson = PasskeyAuthenticationJson.buildRegistrationRequestJson(publicKey);
                String registrationResponseJson = passkeyAuthenticator.register(
                    activity,
                    requestJson,
                    capability
                );
                requireBoundedPasskeyResult(registrationResponseJson);
                JSObject credential = PasskeyAuthenticationJson.buildRegistrationVerificationCredential(
                    registrationResponseJson
                );

                JSObject payload = new JSObject();
                payload.put("credential", credential);
                call.resolve(payload);
            } catch (JSONException | NativeAuthHttpException | PasskeyAuthenticationException exception) {
                rejectCall(call, exception);
            }
        });
    }

    @PluginMethod
    public void getCurrentUser(PluginCall call) {
        readAuthenticatedResponse(call, httpClient::getCurrentUser);
    }

    @PluginMethod
    public void getMembershipContext(PluginCall call) {
        readAuthenticatedResponse(call, httpClient::getMembershipContext);
    }

    @PluginMethod
    public void getMembershipUiAuthorization(PluginCall call) {
        readAuthenticatedResponse(call, httpClient::getMembershipUiAuthorization);
    }

    @PluginMethod
    public void getMembershipResourceUiAuthorization(PluginCall call) {
        readAuthenticatedResponse(call, (origin, token, cancellation) ->
            httpClient.getMembershipResourceUiAuthorization(
                origin, token, call.getString("resourceKind"), call.getData().opt("resourceId"), cancellation
            ),
            "resourceKind", "resourceId"
        );
    }

    @PluginMethod
    public void selectMembership(PluginCall call) {
        if (!requireOnlyKeys(call, "membershipId")) {
            return;
        }
        String membershipId;
        try {
            membershipId = NativeAuthHttpClient.membershipUuid(call.getData().opt("membershipId"));
        } catch (JSONException exception) {
            call.reject("Invalid Android membership identifier", "INVALID_MEMBERSHIP_ID");
            return;
        }
        String requestId = "membership-" + UUID.randomUUID();
        var cancellation = new NativeAuthHttpClient.CancellationSignal();
        AtomicBoolean settled = new AtomicBoolean(false);
        NativeAuthTaskExecutor.SubmitResult submitted = taskExecutor.submitSessionTransition(
            requestId, 0,
            () -> {
                if (!taskExecutor.deferSessionTransitionCleanup(requestId, this::retryDeferredSessionRelease)) {
                    return;
                }
                try {
                    String origin = apiBaseUrl;
                    String token = readActiveAuthority(origin);
                    if (token == null) {
                        taskExecutor.deferSessionTransitionCompletion(requestId, () -> settleOnce(
                            settled, () -> call.reject("Android auth token is not available", "NO_STORED_TOKEN")
                        ));
                        return;
                    }
                    requireNetworkConnection();
                    NativeAuthHttpClient.MembershipRead ready;
                    try {
                        ready = httpClient.readMembershipContext(origin, token, cancellation);
                    } catch (NativeAuthHttpException exception) {
                        if (isAuthenticationRejection(exception)) {
                            invalidateAuthenticationRequest(requestId, cancellation, () -> {});
                        }
                        throw exception;
                    }
                    if (ready.revision() == null) {
                        throw new NativeAuthHttpException("Android membership preparation is unavailable", 409);
                    }
                    if (!taskExecutor.completeAuthenticatedMutation(requestId, () ->
                        androidPushIdentityStorage.retireRegistrationForSession(origin, token, false)
                    )) {
                        return;
                    }
                    if (!androidPushRebindCoordinator.completeSessionRelease(origin, token, cancellation)) {
                        taskExecutor.deferSessionTransitionCompletion(requestId, () -> settleOnce(settled, () -> call.reject(
                            "Previous Android push registration cleanup is pending", "PUSH_CLEANUP_PENDING"
                        )));
                        return;
                    }
                    if (!taskExecutor.completeAuthenticatedMutation(requestId, () ->
                        tokenStorage.beginMembershipRotation(origin, token, ready.revision(), membershipId)
                    )) {
                        return;
                    }
                    var pending = tokenStorage.pendingMembershipRotation();
                    String candidate;
                    try {
                        candidate = httpClient.prepareMembership(origin, token, ready.revision(), membershipId, cancellation);
                    } catch (NativeAuthHttpClient.UnavailableMembershipException exception) {
                        restoreUnchangedMembership(requestId, pending, cancellation);
                        throw exception;
                    }
                    if (!taskExecutor.completeAuthenticatedMutation(requestId, () ->
                        tokenStorage.retainMembershipCandidate(pending, candidate)
                    )) {
                        // The predecessor can cancel this unconfirmed revision after interruption.
                        return;
                    }
                    JSObject selection = confirmMembershipRotation(requestId, tokenStorage.pendingMembershipRotation(), cancellation);
                    if (selection != null) {
                        taskExecutor.deferSessionTransitionCompletion(requestId, () ->
                            settleOnce(settled, () -> call.resolve(selection))
                        );
                    }
                } catch (IOException | JSONException | NativeAuthHttpException | NetworkUnavailableException exception) {
                    taskExecutor.deferSessionTransitionCompletion(requestId, () ->
                        settleOnce(settled, () -> rejectCall(call, exception))
                    );
                } catch (TokenStorageException exception) {
                    taskExecutor.deferSessionTransitionCompletion(requestId, () -> settleOnce(settled, () -> call.reject(
                        "Failed to commit Android membership selection", "TOKEN_STORAGE_ERROR"
                    )));
                }
            },
            reason -> cancellation.cancel(),
            reason -> settleOnce(settled, () -> call.reject(cancellationMessage(reason), reason)),
            exception -> settleOnce(settled, () -> call.reject(
                "Android native auth operation failed unexpectedly", "NATIVE_AUTH_INTERNAL_ERROR"
            ))
        );
        if (submitted != NativeAuthTaskExecutor.SubmitResult.ACCEPTED) {
            settleOnce(settled, () -> rejectSubmission(call, submitted));
        }
    }

    @FunctionalInterface
    private interface AuthenticatedReader {
        JSObject read(String origin, String token, NativeAuthHttpClient.CancellationSignal cancellation)
            throws IOException, JSONException, NativeAuthHttpException;
    }

    private void readAuthenticatedResponse(PluginCall call, AuthenticatedReader reader, String... keys) {
        if (!requireOnlyKeys(call, keys)) {
            return;
        }
        String requestId = UUID.randomUUID().toString();
        AtomicBoolean settled = new AtomicBoolean(false);
        NativeAuthHttpClient.CancellationSignal cancellation =
            new NativeAuthHttpClient.CancellationSignal();
        NativeAuthTaskExecutor.SubmitResult submitResult = taskExecutor.submitAuthenticated(
            requestId,
            0,
            () -> {
                try {
                    String origin = apiBaseUrl;
                    String token = readActiveAuthority(origin);
                    if (token == null || token.trim().isEmpty()) {
                        taskExecutor.completeAuthenticated(requestId, () -> {
                            settleOnce(
                                settled,
                                () -> call.reject(
                                    "Android auth token is not available",
                                    "NO_STORED_TOKEN"
                                )
                            );
                        });
                        return;
                    }

                    requireNetworkConnection();
                    JSObject response = reader.read(origin, token, cancellation);
                    taskExecutor.completeAuthenticated(requestId, () -> {
                        settleOnce(settled, () -> call.resolve(response));
                    });
                } catch (IOException | JSONException | NativeAuthHttpException | NetworkUnavailableException exception) {
                    completeAuthenticationRequest(
                        requestId,
                        isAuthenticationRejection(exception),
                        cancellation,
                        () -> settleOnce(settled, () -> rejectCall(call, exception))
                    );
                } catch (TokenStorageException exception) {
                    taskExecutor.completeAuthenticated(requestId, () -> {
                        settleOnce(
                            settled,
                            () -> call.reject(
                                "Failed to load Android auth token",
                                "TOKEN_STORAGE_ERROR",
                                exception
                            )
                        );
                    });
                }
            },
            reasonCode -> {
                cancellation.cancel();
                settleOnce(
                    settled,
                    () -> call.reject(cancellationMessage(reasonCode), reasonCode)
                );
            },
            exception -> {
                settleOnce(
                    settled,
                    () -> call.reject(
                        "Android native auth operation failed unexpectedly",
                        "NATIVE_AUTH_INTERNAL_ERROR",
                        exception
                    )
                );
            }
        );

        if (submitResult != NativeAuthTaskExecutor.SubmitResult.ACCEPTED) {
            settleOnce(settled, () -> rejectSubmission(call, submitResult));
        }
    }

    @PluginMethod
    public void isNetworkAvailable(PluginCall call) {
        JSObject payload = new JSObject();
        payload.put("available", networkState.isNetworkAvailable(getContext()));
        call.resolve(payload);
    }

    @PluginMethod
    public void getPasskeyCapabilities(PluginCall call) {
        call.resolve(buildPasskeyCapabilities(NativePasskeyCapability.forCurrentDevice()));
    }

    @PluginMethod
    public void getRuntimeInfo(PluginCall call) {
        AndroidRuntimeInfo runtimeInfo = AndroidRuntimeInfo.fromContext(getContext());
        String appVersion = runtimeInfo.getPackageVersionName();
        long appBuild = runtimeInfo.getPackageVersionCode();

        if (appVersion == null || appVersion.trim().isEmpty() || appBuild <= 0) {
            call.reject(
                "Android runtime version metadata is unavailable",
                "RUNTIME_INFO_UNAVAILABLE"
            );
            return;
        }

        JSObject payload = new JSObject();
        payload.put("clientPlatform", "android");
        payload.put("appVersion", appVersion);
        payload.put("appBuild", appBuild);
        call.resolve(payload);
    }

    @PluginMethod
    public void confirmRuntimeBootstrap(PluginCall call) {
        if (!requireOnlyKeys(
            call,
            "instanceDisplayName",
            "apiOrigin",
            "rawApiBaseUrl",
            "androidPush",
            "features"
        )) {
            return;
        }
        String instanceDisplayName = requireValue(
            call,
            "instanceDisplayName",
            MAX_RUNTIME_DISPLAY_NAME_CHARACTERS
        );
        String apiOrigin = requireValue(call, "apiOrigin", MAX_RUNTIME_URL_CHARACTERS);
        String rawApiBaseUrl = requireValue(
            call,
            "rawApiBaseUrl",
            MAX_RUNTIME_URL_CHARACTERS
        );
        JSObject androidPush = call.getObject("androidPush");
        JSObject features = call.getObject("features");

        if (instanceDisplayName == null
            || apiOrigin == null
            || rawApiBaseUrl == null) {
            return;
        }
        if (!isBoundedJsonObject(androidPush, MAX_RUNTIME_METADATA_CHARACTERS)
            || !isBoundedJsonObject(features, MAX_RUNTIME_METADATA_CHARACTERS)) {
            call.reject("Android runtime bootstrap exceeds the allowed size", "INVALID_INPUT");
            return;
        }

        final JSObject bootstrap;
        try {
            bootstrap = buildRuntimeBootstrap(
                instanceDisplayName,
                apiOrigin,
                rawApiBaseUrl,
                androidPush,
                features
            );
        } catch (RuntimeException exception) {
            rejectRuntimeBootstrap(call, exception);
            return;
        } catch (JSONException exception) {
            rejectInvalidRuntimeBootstrap(call, exception);
            return;
        }

        runAsync(call, () -> {
            String canonicalApiOrigin = bootstrap.getString("apiOrigin");
            String confirmationMessage = formatRuntimeConfirmationMessage(
                getContext().getString(R.string.runtime_confirmation_switch_message),
                canonicalApiOrigin
            );

            confirmNativeRuntimeMutation(
                call,
                R.string.runtime_confirmation_switch_title,
                confirmationMessage,
                () -> applyConfirmedRuntimeBootstrap(call, bootstrap)
            );
        });
    }

    private void applyConfirmedRuntimeBootstrap(
        PluginCall call,
        JSObject bootstrap
    ) {
        String requestId = "runtime-switch-" + UUID.randomUUID();
        AtomicBoolean settled = new AtomicBoolean(false);
        AtomicBoolean runtimeApplied = new AtomicBoolean(false);
        NativeAuthTaskExecutor.SubmitResult submitResult = taskExecutor.submitSessionTransition(
            requestId,
            0,
            () -> {
                try {
                    String nextApiBaseUrl = bootstrap.getString("apiOrigin");
                    SharedPreferences preferences = getNativeAuthPreferences();
                    JSObject previousBootstrap = loadPersistedRuntimeBootstrap(preferences);
                    String previousRuntimeBootstrap = preferences.getString(
                        RUNTIME_BOOTSTRAP_PREFERENCE_KEY,
                        null
                    );
                    String previousApiBaseUrl = preferences.getString(
                        API_BASE_URL_PREFERENCE_KEY,
                        null
                    );
                    AndroidPushRuntimeMetadata previousPushRuntime = previousBootstrap == null
                        ? null
                        : AndroidPushRuntimeMetadata.fromBootstrap(
                            previousBootstrap.optJSONObject("androidPush")
                        );
                    AndroidPushRuntimeMetadata nextPushRuntime = AndroidPushRuntimeMetadata.fromBootstrap(
                        bootstrap.optJSONObject("androidPush")
                    );
                    boolean originChanged = !Objects.equals(apiBaseUrl, nextApiBaseUrl);

                    AtomicBoolean replacementSucceeded = new AtomicBoolean(false);
                    if (!taskExecutor.completeAuthenticatedMutation(requestId, () -> {
                        retainInterruptedMembershipRotation(false);
                        if (originChanged
                            || (previousPushRuntime != null
                                && !previousPushRuntime.sameRegistrationConfiguration(nextPushRuntime))) {
                            androidPushIdentityStorage.retireRegistrationForSession(
                                apiBaseUrl, tokenStorage.getToken(), false
                            );
                        }
                        replacementSucceeded.set(replaceRuntimeBootstrapStateWithRollback(
                            apiBaseUrl,
                            nextApiBaseUrl,
                            tokenStorage,
                            () -> persistRuntimeBootstrap(bootstrap),
                            () -> restoreRuntimeBootstrapPersistenceSynchronously(
                                preferences,
                                previousRuntimeBootstrap,
                                previousApiBaseUrl
                            ),
                            () -> {
                                if (originChanged && previousPushRuntime != null
                                    && previousPushRuntime.sameRegistrationConfiguration(nextPushRuntime)) {
                                    androidPushRuntimeManager.deleteToken();
                                }
                                androidPushRuntimeManager.applyWithRollback(nextPushRuntime, previousPushRuntime);
                            }
                        ));
                        if (replacementSucceeded.get()) {
                            apiBaseUrl = nextApiBaseUrl;
                            runtimeApplied.set(true);
                        }
                    })) {
                        return;
                    }
                    if (!replacementSucceeded.get()) {
                        taskExecutor.deferSessionTransitionCompletion(requestId, () -> settleOnce(
                            settled,
                            () -> call.reject(
                                "Failed to persist Android runtime bootstrap",
                                "RUNTIME_BOOTSTRAP_PERSISTENCE_FAILED"
                            )
                        ));
                        return;
                    }

                    JSObject payload = new JSObject();
                    payload.put("bootstrap", bootstrap);
                    taskExecutor.deferSessionTransitionCompletion(
                        requestId,
                        () -> {
                            settleOnce(settled, () -> call.resolve(payload));
                            retryDeferredSessionRelease();
                        }
                    );
                } catch (TokenStorageException exception) {
                    taskExecutor.deferSessionTransitionCompletion(requestId, () -> settleOnce(
                        settled,
                        () -> call.reject(
                            "Failed to access Android auth token during runtime rebind",
                            "TOKEN_STORAGE_ERROR",
                            exception
                        )
                    ));
                } catch (RuntimeException exception) {
                    taskExecutor.deferSessionTransitionCompletion(
                        requestId,
                        () -> settleOnce(settled, () -> rejectRuntimeBootstrap(call, exception))
                    );
                }
            },
            reasonCode -> settleOnce(settled, () -> {
                if (runtimeApplied.get()) {
                    JSObject payload = new JSObject();
                    payload.put("bootstrap", bootstrap);
                    call.resolve(payload);
                } else {
                    call.reject(cancellationMessage(reasonCode), reasonCode);
                }
            })
        );
        if (submitResult != NativeAuthTaskExecutor.SubmitResult.ACCEPTED) {
            settleOnce(settled, () -> rejectSubmission(call, submitResult));
        }
    }

    @PluginMethod
    public void getRuntimeBootstrap(PluginCall call) {
        if (!requireOnlyKeys(call)) {
            return;
        }
        runAsync(call, () -> {
            JSObject payload = buildRuntimeBootstrapPayload(getPersistedRuntimeBootstrap());
            call.resolve(payload);
        });
    }

    @PluginMethod
    public void confirmRuntimeReset(PluginCall call) {
        if (!requireOnlyKeys(call)) {
            return;
        }
        runAsync(call, () -> {
            JSObject persistedBootstrap = getPersistedRuntimeBootstrap();
            String currentApiOrigin = apiBaseUrl;
            if (persistedBootstrap != null) {
                currentApiOrigin = persistedBootstrap.optString("apiOrigin", currentApiOrigin);
            }
            if (currentApiOrigin == null || currentApiOrigin.trim().isEmpty()) {
                call.reject(
                    "Android runtime reset requires a configured instance",
                    "RUNTIME_NOT_CONFIGURED"
                );
                return;
            }

            String confirmedApiOrigin = currentApiOrigin.trim();

            String confirmationMessage = formatRuntimeConfirmationMessage(
                getContext().getString(R.string.runtime_confirmation_reset_message),
                confirmedApiOrigin
            );
            confirmNativeRuntimeMutation(
                call,
                R.string.runtime_confirmation_reset_title,
                confirmationMessage,
                () -> clearConfirmedRuntime(call, confirmedApiOrigin)
            );
        });
    }

    private void clearConfirmedRuntime(
        PluginCall call,
        String confirmedApiOrigin
    ) {
        String requestId = "runtime-reset-" + UUID.randomUUID();
        AtomicBoolean settled = new AtomicBoolean(false);
        AtomicBoolean localRuntimeCleared = new AtomicBoolean(false);
        NativeAuthHttpClient.CancellationSignal cancellation =
            new NativeAuthHttpClient.CancellationSignal();
        NativeAuthTaskExecutor.SubmitResult submitResult = taskExecutor.submitSessionTransition(
            requestId,
            0,
            () -> {
                try {
                    if (!taskExecutor.completeAuthenticatedMutation(requestId, () -> retainInterruptedMembershipRotation(false))) {
                        return;
                    }
                    String tokenForServerRevocation = readStoredTokenForRuntimeMutation(tokenStorage);
                    JSObject previousBootstrap = getPersistedRuntimeBootstrap();
                    AndroidPushRuntimeMetadata previousPushRuntime = previousBootstrap == null
                        ? null
                        : AndroidPushRuntimeMetadata.fromBootstrap(
                            previousBootstrap.optJSONObject("androidPush")
                        );
                    AtomicBoolean clearSucceeded = new AtomicBoolean(false);
                    if (!taskExecutor.completeAuthenticatedMutation(requestId, () -> {
                        if (!Objects.equals(confirmedApiOrigin, apiBaseUrl)) {
                            return;
                        }
                        androidPushIdentityStorage.retireRegistrationForSession(
                            confirmedApiOrigin, tokenForServerRevocation, false
                        );
                        clearSucceeded.set(clearRuntimeBootstrapStateWithPushRollback(
                            getNativeAuthPreferences(),
                            tokenStorage,
                            tokenForServerRevocation,
                            androidPushRuntimeManager,
                            previousPushRuntime
                        ));
                        if (clearSucceeded.get()) {
                            apiBaseUrl = null;
                            localRuntimeCleared.set(true);
                        }
                    })) {
                        return;
                    }
                    if (!clearSucceeded.get()) {
                        taskExecutor.deferSessionTransitionCompletion(requestId, () -> settleOnce(
                            settled,
                            () -> call.reject(
                                "Failed to clear Android runtime bootstrap state",
                                "RUNTIME_BOOTSTRAP_PERSISTENCE_FAILED"
                            )
                        ));
                        return;
                    }
                    if (!androidPushIdentityStorage.retireRegistrationForSession(
                        confirmedApiOrigin, tokenForServerRevocation, true
                    )) {
                        revokeNativeAuthenticationAfterRuntimeClear(
                            tokenForServerRevocation, confirmedApiOrigin,
                            (apiOrigin, token) -> httpClient.logout(apiOrigin, token, cancellation)
                        );
                    }
                    taskExecutor.deferSessionTransitionCompletion(
                        requestId,
                        () -> {
                            settleOnce(settled, call::resolve);
                            retryDeferredSessionRelease();
                        }
                    );
                } catch (TokenStorageException exception) {
                    taskExecutor.deferSessionTransitionCompletion(requestId, () -> settleOnce(
                        settled,
                        () -> call.reject(
                            "Failed to access Android auth token during runtime reset",
                            "TOKEN_STORAGE_ERROR",
                            exception
                        )
                    ));
                } catch (RuntimeException exception) {
                    taskExecutor.deferSessionTransitionCompletion(requestId, () -> settleOnce(
                        settled,
                        () -> call.reject(
                            exception.getMessage(),
                            resolveRuntimeBootstrapErrorCode(exception),
                            exception
                        )
                    ));
                }
            },
            reasonCode -> cancellation.cancel(),
            reasonCode -> {
                settleOnce(settled, () -> {
                    if (localRuntimeCleared.get()) {
                        call.resolve();
                    } else {
                        call.reject(cancellationMessage(reasonCode), reasonCode);
                    }
                });
            },
            exception -> {
                settleOnce(
                    settled,
                    () -> call.reject(
                        "Android native auth operation failed unexpectedly",
                        "NATIVE_AUTH_INTERNAL_ERROR",
                        exception
                    )
                );
            }
        );
        if (submitResult != NativeAuthTaskExecutor.SubmitResult.ACCEPTED) {
            settleOnce(settled, () -> rejectSubmission(call, submitResult));
        }
    }

    @PluginMethod
    public void isVaultDeviceBoundWrapperAvailable(PluginCall call) {
        JSObject payload = new JSObject();
        payload.put(
            "available",
            isVaultDeviceBoundWrapperAvailableForWebView(
                isVaultRootKeyBridgeEnabledForWebView(),
                vaultRootKeyWrapper != null && vaultRootKeyWrapper.isAvailable()
            )
        );
        call.resolve(payload);
    }

    @PluginMethod
    public void logout(PluginCall call) {
        if (!requireOnlyKeys(call)) {
            return;
        }
        String requestId = "logout-" + UUID.randomUUID();
        AtomicBoolean settled = new AtomicBoolean(false);
        AtomicBoolean localCredentialCleared = new AtomicBoolean(false);
        NativeAuthHttpClient.CancellationSignal cancellation =
            new NativeAuthHttpClient.CancellationSignal();
        NativeAuthTaskExecutor.SubmitResult submitResult = taskExecutor.submitSessionTransition(
            requestId,
            0,
            () -> {
                try {
                    if (tokenStorage.pendingMembershipRotation() != null) {
                        if (taskExecutor.completeAuthenticatedMutation(requestId, () -> {
                            retainInterruptedMembershipRotation(true);
                            localCredentialCleared.set(true);
                        })) {
                            taskExecutor.deferSessionTransitionCompletion(requestId, () -> {
                                settleOnce(settled, call::resolve);
                                retryDeferredSessionRelease();
                            });
                        }
                        return;
                    }
                    String token = tokenStorage.getToken();
                    if (token == null || token.trim().isEmpty()) {
                        taskExecutor.deferSessionTransitionCompletion(requestId, () -> settleOnce(
                            settled,
                            () -> call.reject(
                                "Android auth token is not available",
                                "NO_STORED_TOKEN"
                            )
                        ));
                        return;
                    }

                    AtomicBoolean deferredLogout = new AtomicBoolean(false);
                    if (!taskExecutor.completeAuthenticatedMutation(requestId, () -> {
                        boolean requested = requestDeferredRelease(apiBaseUrl, token);
                        boolean pushRetained = retirePushAndClearNativeCredentialForLogout(
                            tokenStorage,
                            () -> androidPushIdentityStorage.retireRegistrationForSession(
                                apiBaseUrl, token, true
                            )
                        );
                        deferredLogout.set(requested || pushRetained);
                        localCredentialCleared.set(true);
                    })) {
                        return;
                    }
                    try {
                        androidPushRuntimeManager.deleteToken();
                    } catch (RuntimeException exception) {
                        Logger.warn("Android push token deletion remains pending");
                    }
                    if (!deferredLogout.get()) {
                        try {
                            httpClient.logout(apiBaseUrl, token, cancellation);
                        } catch (IOException | JSONException | NativeAuthHttpException exception) {
                            if (cancellation.isCancelled()) {
                                return;
                            }
                        }
                    }
                    taskExecutor.deferSessionTransitionCompletion(
                        requestId,
                        () -> {
                            settleOnce(settled, call::resolve);
                            retryDeferredSessionRelease();
                        }
                    );
                } catch (TokenStorageException exception) {
                    taskExecutor.deferSessionTransitionCompletion(requestId, () -> settleOnce(
                        settled,
                        () -> call.reject(
                            "Failed to load Android auth token",
                            "TOKEN_STORAGE_ERROR",
                            exception
                        )
                    ));
                }
            },
            reasonCode -> cancellation.cancel(),
            reasonCode -> {
                settleOnce(settled, () -> {
                    if (localCredentialCleared.get()) {
                        call.resolve();
                    } else {
                        call.reject(cancellationMessage(reasonCode), reasonCode);
                    }
                });
            },
            exception -> {
                settleOnce(
                    settled,
                    () -> call.reject(
                        "Android native auth operation failed unexpectedly",
                        "NATIVE_AUTH_INTERNAL_ERROR",
                        exception
                    )
                );
            }
        );
        if (submitResult != NativeAuthTaskExecutor.SubmitResult.ACCEPTED) {
            settleOnce(settled, () -> rejectSubmission(call, submitResult));
        }
    }

    @PluginMethod
    public void request(PluginCall call) {
        if (!requireOnlyKeys(
            call,
            "requestId",
            "method",
            "path",
            "bodyBase64",
            "contentType",
            "accept",
            "ifMatch"
        )) {
            return;
        }
        String method = requireValue(
            call,
            "method",
            NativeAuthRequestPolicy.MAX_METHOD_CHARACTERS
        );
        String path = requireValue(
            call,
            "path",
            NativeAuthRequestPolicy.MAX_REQUEST_TARGET_CHARACTERS
        );

        if (method == null || path == null) {
            return;
        }

        String bodyBase64 = call.getString("bodyBase64");
        String contentType = call.getString("contentType");
        String accept = call.getString("accept");
        if (call.getData().has("ifMatch") && !(call.getData().opt("ifMatch") instanceof String)) {
            call.reject("Android auth If-Match must be a string", "INVALID_INPUT");
            return;
        }
        String ifMatch = call.getString("ifMatch");
        String requestId = normalizeRequiredRequestId(call.getString("requestId"));
        if (requestId == null) {
            call.reject("Android auth request id is invalid", "INVALID_INPUT");
            return;
        }
        final int requestBodyBytes;
        final NativeAuthRequestPolicy.AuthorizedRequest authorizedRequest;
        try {
            requestBodyBytes = NativeAuthHttpClient.decodedRequestBodyLength(bodyBase64);
            authorizedRequest = NativeAuthRequestPolicy.authorize(
                method,
                path,
                contentType,
                accept,
                ifMatch,
                requestBodyBytes
            );
        } catch (NativeAuthHttpException exception) {
            rejectCall(call, exception);
            return;
        }

        AtomicBoolean settled = new AtomicBoolean(false);
        NativeAuthHttpClient.CancellationSignal cancellation =
            new NativeAuthHttpClient.CancellationSignal();
        NativeAuthTaskExecutor.SubmitResult submitResult = taskExecutor.submitAuthenticated(
            requestId,
            requestBodyBytes,
            () -> {
                try {
                    String origin = apiBaseUrl;
                    String token = readActiveAuthority(origin);
                    if (token == null || token.trim().isEmpty()) {
                        taskExecutor.completeAuthenticated(requestId, () -> settleOnce(
                            settled,
                            () -> call.reject(
                                "Android auth token is not available",
                                "NO_STORED_TOKEN"
                            )
                        ));
                        return;
                    }

                    requireNetworkConnection();
                    JSObject response = httpClient.requestAuthorized(
                        origin,
                        token,
                        authorizedRequest,
                        bodyBase64,
                        cancellation
                    );

                    Integer statusCode = response.getInteger("status");
                    completeAuthenticationRequest(
                        requestId,
                        statusCode != null && statusCode == 401,
                        cancellation,
                        () -> settleOnce(settled, () -> call.resolve(response))
                    );
                } catch (IOException | NativeAuthHttpException | NetworkUnavailableException exception) {
                    completeAuthenticationRequest(
                        requestId,
                        isAuthenticationRejection(exception),
                        cancellation,
                        () -> settleOnce(settled, () -> rejectCall(call, exception))
                    );
                } catch (TokenStorageException exception) {
                    taskExecutor.completeAuthenticated(requestId, () -> {
                        settleOnce(
                            settled,
                            () -> call.reject(
                                "Failed to load Android auth token",
                                "TOKEN_STORAGE_ERROR",
                                exception
                            )
                        );
                    });
                }
            },
            reasonCode -> {
                cancellation.cancel();
                settleOnce(
                    settled,
                    () -> call.reject(cancellationMessage(reasonCode), reasonCode)
                );
            },
            exception -> {
                settleOnce(
                    settled,
                    () -> call.reject(
                        "Android native auth operation failed unexpectedly",
                        "NATIVE_AUTH_INTERNAL_ERROR",
                        exception
                    )
                );
            }
        );

        if (submitResult != NativeAuthTaskExecutor.SubmitResult.ACCEPTED) {
            settleOnce(settled, () -> rejectSubmission(call, submitResult));
        }
    }

    @PluginMethod
    public void cancelRequest(PluginCall call) {
        if (!requireOnlyKeys(call, "requestId")) {
            return;
        }
        String requestId = normalizeRequiredRequestId(call.getString("requestId"));
        if (requestId == null) {
            call.reject("Android auth request id is invalid", "INVALID_INPUT");
            return;
        }

        JSObject payload = new JSObject();
        payload.put("cancelled", taskExecutor.cancelAuthenticated(requestId));
        call.resolve(payload);
    }

    @PluginMethod
    public void wrapVaultRootKey(PluginCall call) {
        rejectVaultRootKeyBridgeCall(call);
    }

    @PluginMethod
    public void unwrapVaultRootKey(PluginCall call) {
        rejectVaultRootKeyBridgeCall(call);
    }

    private boolean runAsync(PluginCall call, Runnable job) {
        if (!taskExecutor.submit(
            job,
            exception -> call.reject(
                "Android native auth operation failed unexpectedly",
                "NATIVE_AUTH_INTERNAL_ERROR",
                exception
            ),
            reasonCode -> call.reject(cancellationMessage(reasonCode), reasonCode)
        )) {
            if (destroyed) {
                call.reject("Android native auth plugin is unavailable", "PLUGIN_SHUTDOWN");
            } else {
                call.reject("Android native auth is temporarily busy", "NATIVE_AUTH_BUSY");
            }
            return false;
        }
        return true;
    }

    private void rejectSessionBoundCall(
        PluginCall call,
        long expectedGeneration,
        Exception exception
    ) {
        if (!taskExecutor.isGenerationCurrent(expectedGeneration)) {
            call.reject(
                cancellationMessage("SESSION_INVALIDATED"),
                "SESSION_INVALIDATED"
            );
            return;
        }
        rejectCall(call, exception);
    }

    private void rejectPasskeySessionBoundCall(
        PluginCall call,
        long expectedGeneration,
        Exception exception
    ) {
        if (!taskExecutor.isSessionGenerationCurrent(expectedGeneration)) {
            call.reject(
                cancellationMessage("SESSION_INVALIDATED"),
                "SESSION_INVALIDATED"
            );
            return;
        }
        rejectCall(call, exception);
    }

    static String normalizeRequiredRequestId(String requestId) {
        if (requestId == null) {
            return null;
        }
        String normalized = requestId.trim();
        return normalized.matches("[A-Za-z0-9_-]{1,64}") ? normalized : null;
    }

    private static String cancellationMessage(String reasonCode) {
        switch (reasonCode) {
            case "REQUEST_TIMEOUT":
                return "Android authenticated request exceeded its lifetime limit";
            case "APP_BACKGROUNDED":
                return "Android authenticated request was cancelled in the background";
            case "SESSION_INVALIDATED":
                return "Android authenticated request belongs to an expired session";
            case "PLUGIN_SHUTDOWN":
                return "Android native auth plugin is unavailable";
            default:
                return "Android authenticated request was cancelled";
        }
    }

    static boolean settleOnce(AtomicBoolean settled, Runnable terminalCallback) {
        if (!settled.compareAndSet(false, true)) {
            return false;
        }
        terminalCallback.run();
        return true;
    }

    private static void rejectSubmission(
        PluginCall call,
        NativeAuthTaskExecutor.SubmitResult submitResult
    ) {
        switch (submitResult) {
            case BUFFER_LIMIT:
                call.reject("Android native auth buffered-data limit reached", "NATIVE_AUTH_BUFFER_LIMIT");
                return;
            case BACKGROUNDED:
                call.reject(
                    "Android authenticated requests are paused in the background",
                    submissionErrorCode(submitResult)
                );
                return;
            case TRANSITION_IN_PROGRESS:
                call.reject(
                    "Android native auth is temporarily busy",
                    submissionErrorCode(submitResult)
                );
                return;
            case SHUTDOWN:
                call.reject("Android native auth plugin is unavailable", "PLUGIN_SHUTDOWN");
                return;
            case DUPLICATE_ID:
                call.reject("Android auth request id is already active", "INVALID_INPUT");
                return;
            default:
                call.reject("Android native auth is temporarily busy", "NATIVE_AUTH_BUSY");
        }
    }

    static String submissionErrorCode(NativeAuthTaskExecutor.SubmitResult submitResult) {
        return submitResult == NativeAuthTaskExecutor.SubmitResult.BACKGROUNDED
            ? "NATIVE_AUTH_BACKGROUND"
            : "NATIVE_AUTH_BUSY";
    }

    private void confirmNativeRuntimeMutation(
        PluginCall call,
        int titleResource,
        String message,
        Runnable confirmedMutation
    ) {
        if (!beginRuntimeConfirmation(runtimeMutationConfirmationPending)) {
            call.reject(
                "Another Android runtime confirmation is already pending",
                "RUNTIME_CONFIRMATION_PENDING"
            );
            return;
        }

        Activity activity = getActivity();
        if (activity == null) {
            runtimeMutationConfirmationPending.set(false);
            call.reject(
                "Android runtime changes require an attached native activity",
                "RUNTIME_CONFIRMATION_UNAVAILABLE"
            );
            return;
        }

        AtomicBoolean decisionPending = new AtomicBoolean(true);
        activity.runOnUiThread(() -> {
            try {
                DialogInterface.OnClickListener decisionListener = (dialog, which) -> {
                    dialog.dismiss();
                    if (isConfirmedRuntimeButton(which)) {
                        completeRuntimeConfirmation(decisionPending, confirmedMutation);
                        return;
                    }
                    cancelRuntimeConfirmation(call, decisionPending);
                };
                new AlertDialog.Builder(activity)
                    .setTitle(titleResource)
                    .setMessage(message)
                    .setPositiveButton(
                        R.string.runtime_confirmation_continue,
                        decisionListener
                    )
                    .setNegativeButton(
                        R.string.runtime_confirmation_cancel,
                        decisionListener
                    )
                    .setCancelable(true)
                    .setOnCancelListener(dialog -> {
                        dialog.dismiss();
                        cancelRuntimeConfirmation(call, decisionPending);
                    })
                    .show();
            } catch (RuntimeException exception) {
                if (finishRuntimeConfirmation(decisionPending, runtimeMutationConfirmationPending)) {
                    call.reject(
                        "Android runtime confirmation could not be displayed",
                        "RUNTIME_CONFIRMATION_UNAVAILABLE",
                        exception
                    );
                }
            }
        });
    }

    private void completeRuntimeConfirmation(
        AtomicBoolean decisionPending,
        Runnable confirmedMutation
    ) {
        if (!finishRuntimeConfirmation(decisionPending, runtimeMutationConfirmationPending)) {
            return;
        }
        confirmedMutation.run();
    }

    private void cancelRuntimeConfirmation(PluginCall call, AtomicBoolean decisionPending) {
        if (!finishRuntimeConfirmation(decisionPending, runtimeMutationConfirmationPending)) {
            return;
        }
        call.reject(
            "Android runtime change was not confirmed",
            "RUNTIME_CONFIRMATION_CANCELLED"
        );
    }

    static String formatRuntimeConfirmationMessage(String template, String canonicalApiOrigin) {
        return String.format(Locale.US, template, canonicalApiOrigin);
    }

    static boolean beginRuntimeConfirmation(AtomicBoolean confirmationPending) {
        return confirmationPending.compareAndSet(false, true);
    }

    static boolean isConfirmedRuntimeButton(int button) {
        return button == DialogInterface.BUTTON_POSITIVE;
    }

    static boolean finishRuntimeConfirmation(
        AtomicBoolean decisionPending,
        AtomicBoolean confirmationPending
    ) {
        if (!decisionPending.compareAndSet(true, false)) {
            return false;
        }
        confirmationPending.set(false);
        return true;
    }

    private static void rejectRuntimeBootstrap(PluginCall call, RuntimeException exception) {
        call.reject(
            exception.getMessage(),
            resolveRuntimeBootstrapErrorCode(exception),
            exception
        );
    }

    private static void rejectInvalidRuntimeBootstrap(PluginCall call, JSONException exception) {
        call.reject(
            "Failed to serialize Android runtime bootstrap",
            "RUNTIME_BOOTSTRAP_INVALID",
            exception
        );
    }

    private boolean requirePasskeyCapability(
        PluginCall call,
        NativePasskeyCapability capability
    ) {
        try {
            capability.requirePasskeysAvailable();
            return true;
        } catch (PasskeyAuthenticationException exception) {
            rejectCall(call, exception);
            return false;
        }
    }

    interface DestroyedCheck {
        boolean isDestroyed();
    }

    interface RetainedEventNotifier {
        void notifyRetained(String event, JSObject payload);
    }

    static void pauseAuthenticatedForLifecycle(
        NativeAuthTaskExecutor taskExecutor,
        RetainedEventNotifier notifier
    ) {
        notifier.notifyRetained(
            NATIVE_AUTH_LIFECYCLE_CHANGED_EVENT,
            buildNativeAuthLifecyclePayload(false)
        );
        taskExecutor.pauseAuthenticated();
    }

    static void resumeAuthenticatedForLifecycle(
        NativeAuthTaskExecutor taskExecutor,
        RetainedEventNotifier notifier
    ) {
        taskExecutor.resumeAuthenticated();
        notifier.notifyRetained(
            NATIVE_AUTH_LIFECYCLE_CHANGED_EVENT,
            buildNativeAuthLifecyclePayload(true)
        );
    }

    private static JSObject buildNativeAuthLifecyclePayload(boolean foreground) {
        JSObject payload = new JSObject();
        payload.put("foreground", foreground);
        return payload;
    }

    static boolean isVaultRootKeyBridgeEnabledForWebView() {
        return false;
    }

    static JSObject buildPasskeyCapabilities(NativePasskeyCapability capability) {
        JSObject payload = new JSObject();
        payload.put("passkeysAvailable", capability.isPasskeysAvailable());

        if (!capability.isPasskeysAvailable()) {
            payload.put("reason", capability.getUnavailableReason());
        }

        return payload;
    }

    static boolean isVaultDeviceBoundWrapperAvailableForWebView(
        boolean vaultRootKeyBridgeEnabledForWebView,
        boolean wrapperAvailable
    ) {
        return vaultRootKeyBridgeEnabledForWebView && wrapperAvailable;
    }

    private void rejectVaultRootKeyBridgeCall(PluginCall call) {
        call.reject(
            VAULT_ROOT_KEY_BRIDGE_UNSUPPORTED_MESSAGE,
            VAULT_ROOT_KEY_BRIDGE_UNSUPPORTED_CODE
        );
    }

    private AndroidPushRuntimeManager.MessagingListener createAndroidPushMessagingListener() {
        return buildAndroidPushMessagingListener(
            () -> destroyed,
            this::schedulePushRegistration,
            (event, payload) -> notifyListeners(event, payload, true)
        );
    }

    static AndroidPushRuntimeManager.MessagingListener buildAndroidPushMessagingListener(
        DestroyedCheck destroyedCheck,
        Consumer<AndroidPushRuntimeManager.TokenReceipt> register,
        RetainedEventNotifier notifier
    ) {
        return new AndroidPushRuntimeManager.MessagingListener() {
            @Override
            public void onTokenReceived(String appName, AndroidPushRuntimeManager.TokenReceipt receipt) {
                if (!destroyedCheck.isDestroyed() && receipt.isCurrent()) {
                    register.accept(receipt);
                }
            }

            @Override
            public void onTokenError(String appName, Exception exception) {
                if (destroyedCheck.isDestroyed()) {
                    return;
                }
                notifier.notifyRetained(
                    ANDROID_PUSH_TOKEN_ERROR_EVENT,
                    buildAndroidPushTokenErrorPayload(appName, exception)
                );
            }
        };
    }

    private void refreshPushToken() {
        try {
            androidPushRuntimeManager.refreshToken();
        } catch (RuntimeException exception) {
            Logger.warn("Android push token refresh remains pending");
        }
    }

    private boolean requestDeferredRelease(String origin, String authority) {
        try {
            deferredSessionRelease.request(origin, authority);
            return true;
        } catch (TokenStorageException | RuntimeException exception) {
            Logger.warn("Android session release could not be persisted");
            return false;
        }
    }

    private String readActiveAuthority(String origin) throws TokenStorageException {
        String authority = tokenStorage.getToken();
        return deferredSessionRelease.releases(origin, authority) ? null : authority;
    }

    private void recoverMembershipRotation(String requestId, NativeAuthHttpClient.CancellationSignal cancellation)
        throws IOException, JSONException, NativeAuthHttpException, TokenStorageException {
        var pending = tokenStorage.pendingMembershipRotation();
        if (pending == null) {
            return;
        }
        if (pending.retiring() || !Objects.equals(apiBaseUrl, pending.origin())
            || deferredSessionRelease.releases(pending.origin(), pending.token())) {
            taskExecutor.completeAuthenticatedMutation(requestId, () -> retainInterruptedMembershipRotation(true));
            return;
        }
        try {
            boolean recovered = pending.candidate() == null
                ? restoreUnchangedMembership(requestId, pending, cancellation)
                : confirmMembershipRotation(requestId, pending, cancellation) != null;
            if (recovered) {
                // No selection callback survived the interruption. Rebuild the
                // packaged view from the freshly authenticated context.
                var bridge = getBridge();
                if (bridge != null && bridge.getWebView() != null) {
                    var view = bridge.getWebView();
                    view.post(view::reload);
                }
            }
        } catch (NativeAuthHttpException exception) {
            if (exception.getStatusCode() == 401) {
                taskExecutor.completeAuthenticatedMutation(requestId, () -> retainInterruptedMembershipRotation(true));
            }
            throw exception;
        }
    }

    private boolean restoreUnchangedMembership(String requestId, KeystoreTokenStorage.PendingMembershipRotation pending,
        NativeAuthHttpClient.CancellationSignal cancellation)
        throws IOException, JSONException, NativeAuthHttpException, TokenStorageException {
        httpClient.cancelMembership(pending.origin(), pending.token(), pending.revision(), cancellation);
        httpClient.getMembershipContext(pending.origin(), pending.token(), cancellation);
        return taskExecutor.completeAuthenticatedMutation(requestId, () -> {
            if (!Objects.equals(apiBaseUrl, pending.origin())) {
                throw new TokenStorageException("Android membership origin changed", null);
            }
            tokenStorage.restoreMembershipPredecessor(pending);
        });
    }

    private JSObject confirmMembershipRotation(String requestId, KeystoreTokenStorage.PendingMembershipRotation pending,
        NativeAuthHttpClient.CancellationSignal cancellation)
        throws IOException, JSONException, NativeAuthHttpException, TokenStorageException {
        httpClient.confirmMembership(pending.origin(), pending.candidate(), pending.revision(), cancellation);
        JSObject live = httpClient.getMembershipContext(pending.origin(), pending.candidate(), cancellation);
        if (!pending.target().equals(NativeAuthHttpClient.selectedMembership(live))) {
            throw new NativeAuthHttpException("Android confirmed membership is unavailable", 401);
        }
        boolean promoted = taskExecutor.completeAuthenticatedMutation(requestId, () -> {
            if (!Objects.equals(apiBaseUrl, pending.origin())) {
                throw new TokenStorageException("Android membership origin changed", null);
            }
            tokenStorage.promoteMembershipCandidate(pending);
        });
        return promoted ? live : null;
    }

    private void retainInterruptedMembershipRotation(boolean notifyRetirement) throws TokenStorageException {
        var interrupted = tokenStorage.pendingMembershipRotation();
        if (interrupted == null) {
            return;
        }
        try {
            deferredSessionRelease.requestAdoptionRelease(interrupted);
            if (!interrupted.retiring()) {
                tokenStorage.markMembershipRotationForRelease(interrupted);
                interrupted = tokenStorage.pendingMembershipRotation();
            }
            tokenStorage.clearReleasedMembershipRotation(interrupted);
        } finally {
            if (notifyRetirement) {
                notifySessionInvalidated();
            }
        }
    }

    private void replaceNativeCredential(String origin, String replacement) throws TokenStorageException {
        try {
            retainInterruptedMembershipRotation(false);
        } catch (KeystoreTokenStorage.UnreadableMembershipRotation exception) {
            androidPushIdentityStorage.retireRegistrationForSession(origin, null, false);
            tokenStorage.replaceUnreadableMembershipCredential(replacement);
            return;
        }
        String previous = tokenStorage.getToken();
        if (!Objects.equals(previous, replacement)) {
            androidPushIdentityStorage.retireRegistrationForSession(origin, previous, false);
            if (previous != null) {
                try {
                    androidPushRuntimeManager.deleteToken();
                } catch (RuntimeException exception) {
                    throw new TokenStorageException("Previous Android push token deletion is pending", exception);
                }
            }
        }
        tokenStorage.saveToken(replacement);
    }

    private void schedulePushRegistration(AndroidPushRuntimeManager.TokenReceipt receipt) {
        String origin = apiBaseUrl;
        if (origin == null) {
            return;
        }
        String requestId = "push-registration-" + UUID.randomUUID();
        var cancellation = new NativeAuthHttpClient.CancellationSignal();
        taskExecutor.submitAuthenticated(requestId, 0, () -> {
            try {
                JSObject bootstrap = getPersistedRuntimeBootstrap();
                if (bootstrap == null || !origin.equals(apiBaseUrl)
                    || !origin.equals(bootstrap.optString("apiOrigin"))) {
                    return;
                }
                AndroidPushRuntimeMetadata metadata = AndroidPushRuntimeMetadata.fromBootstrap(
                    bootstrap.optJSONObject("androidPush")
                );
                String authority = readActiveAuthority(origin);
                if (metadata == null || authority == null || authority.isBlank()) {
                    return;
                }
                AndroidPushRegistrationCoordinator.Outcome outcome = androidPushRegistrationCoordinator.receiveToken(
                    origin, metadata.metadataRevision(), authority, receipt, cancellation
                );
                if (outcome.kind() == AndroidPushRegistrationCoordinator.Outcome.Kind.TOKEN_ROTATION_REQUIRED) {
                    taskExecutor.completeAuthenticated(requestId, () -> {
                        if (receipt.isCurrent()) {
                            androidPushRuntimeManager.rotateToken();
                        }
                    });
                } else if (outcome.kind() == AndroidPushRegistrationCoordinator.Outcome.Kind.AUTHENTICATION_REJECTED) {
                    completeAuthenticationRequest(requestId, true, cancellation, () -> {});
                }
            } catch (TokenStorageException | RuntimeException exception) {
                Logger.warn("Android push registration remains pending");
            }
        }, reason -> cancellation.cancel());
    }

    private static JSObject buildAndroidPushTokenErrorPayload(String appName, Exception exception) {
        JSObject payload = new JSObject();
        String message = exception.getMessage();

        payload.put("appName", appName);
        payload.put("provider", "fcm");
        payload.put("errorCode", exception.getClass().getSimpleName());
        payload.put(
            "message",
            message == null || message.trim().isEmpty()
                ? "Failed to retrieve Android push registration token"
                : message
        );

        return payload;
    }

    private String requireValue(PluginCall call, String key, int maximumCharacters) {
        String value = call.getString(key);

        if (value == null) {
            call.reject("Missing required value: " + key, "INVALID_INPUT");
            return null;
        }
        if (value.length() > maximumCharacters) {
            call.reject("Android native auth value exceeds the allowed size", "INVALID_INPUT");
            return null;
        }

        String normalized = value.trim();
        if (normalized.isEmpty()) {
            call.reject("Missing required value: " + key, "INVALID_INPUT");
            return null;
        }

        return normalized;
    }

    private boolean requireOnlyKeys(PluginCall call, String... allowedKeys) {
        if (hasOnlyKeys(call.getData(), allowedKeys)) {
            return true;
        }
        call.reject("Android native auth call contains unsupported input", "INVALID_INPUT");
        return false;
    }

    static boolean hasOnlyKeys(JSObject data, String... allowedKeys) {
        Set<String> allowed = new HashSet<>(Arrays.asList(allowedKeys));
        Iterator<String> keys = data.keys();
        while (keys.hasNext()) {
            if (!allowed.contains(keys.next())) {
                return false;
            }
        }
        return true;
    }

    static boolean isBoundedValue(String value, int maximumCharacters) {
        return value != null && value.length() <= maximumCharacters;
    }

    static boolean isBoundedJsonObject(JSONObject value, int maximumCharacters) {
        return value == null || value.toString().length() <= maximumCharacters;
    }

    private static void requireBoundedPasskeyResult(String value)
        throws PasskeyAuthenticationException {
        if (!isBoundedValue(value, MAX_PASSKEY_OPTIONS_CHARACTERS)) {
            throw new PasskeyAuthenticationException(
                "Android passkey response exceeds the allowed size.",
                "INVALID_INPUT"
            );
        }
    }

    private void rejectCall(PluginCall call, Exception exception) {
        String errorCode = resolveErrorCode(exception);

        if (errorCode != null) {
            call.reject(exception.getMessage(), errorCode, exception);
            return;
        }

        call.reject(exception.getMessage(), exception.getClass().getSimpleName(), exception);
    }

    static String resolveErrorCode(Exception exception) {
        if (exception instanceof NetworkUnavailableException) {
            return "NETWORK_OFFLINE";
        }

        if (exception instanceof NativeAuthHttpClient.NativeAuthCancelledException) {
            return ((NativeAuthHttpClient.NativeAuthCancelledException) exception)
                .getReasonCode();
        }

        if (exception instanceof PasskeyAuthenticationException) {
            return ((PasskeyAuthenticationException) exception).getErrorCode();
        }

        if (!(exception instanceof NativeAuthHttpException)) {
            return null;
        }

        int statusCode = ((NativeAuthHttpException) exception).getStatusCode();

        return statusCode > 0 ? "HTTP_" + statusCode : "VALIDATION_ERROR";
    }

    static String resolveRuntimeBootstrapErrorCode(RuntimeException exception) {
        if (exception instanceof ConfiguredApiBaseUrlException) {
            return ((ConfiguredApiBaseUrlException) exception).getErrorCode();
        }

        if (exception instanceof InvalidRuntimeBootstrapException) {
            return ((InvalidRuntimeBootstrapException) exception).getErrorCode();
        }

        return "RUNTIME_BOOTSTRAP_INVALID";
    }

    static String resolveConfiguredApiBaseUrl(String configuredValue) {
        try {
            return NativeAuthHttpClient.normalizeBaseUrl(configuredValue);
        } catch (InsecureApiBaseUrlException exception) {
            throw new ConfiguredApiBaseUrlException(
                "Android auth API origin must use HTTPS",
                "INSECURE_API_BASE_URL",
                exception
            );
        } catch (NativeAuthHttpException exception) {
            throw new ConfiguredApiBaseUrlException(
                "Invalid Android auth API origin configuration",
                "INVALID_API_BASE_URL",
                exception
            );
        }
    }

    static String resolveRuntimeApiBaseUrl(String configuredValue) {
        return resolveConfiguredApiBaseUrl(configuredValue);
    }

    static String resolveCanonicalBootstrapApiOrigin(String configuredValue) {
        if (configuredValue == null || configuredValue.trim().isEmpty()) {
            throw new InvalidRuntimeBootstrapException(
                "Android runtime bootstrap requires a raw API base URL",
                "RUNTIME_BOOTSTRAP_INVALID"
            );
        }

        URL parsedUrl;

        try {
            parsedUrl = new URL(configuredValue.trim());
        } catch (MalformedURLException exception) {
            throw new InvalidRuntimeBootstrapException(
                "Android runtime bootstrap requires a valid API base URL",
                "RUNTIME_BOOTSTRAP_INVALID"
            );
        }

        if ((parsedUrl.getUserInfo() != null && !parsedUrl.getUserInfo().isEmpty())
            || parsedUrl.getQuery() != null
            || parsedUrl.getRef() != null) {
            throw new InvalidRuntimeBootstrapException(
                "Android runtime bootstrap requires a bare API base URL or its /v1 endpoint",
                "RUNTIME_BOOTSTRAP_INVALID"
            );
        }

        String path = parsedUrl.getPath() == null ? "" : parsedUrl.getPath().replaceAll("/+$", "");

        if (!path.isEmpty() && !"/v1".equals(path)) {
            throw new InvalidRuntimeBootstrapException(
                "Android runtime bootstrap requires a bare API base URL or its /v1 endpoint",
                "RUNTIME_BOOTSTRAP_INVALID"
            );
        }

        StringBuilder origin = new StringBuilder(parsedUrl.getProtocol())
            .append("://")
            .append(parsedUrl.getHost());

        if (parsedUrl.getPort() != -1 && parsedUrl.getPort() != parsedUrl.getDefaultPort()) {
            origin.append(":").append(parsedUrl.getPort());
        }

        return resolveRuntimeApiBaseUrl(origin.toString());
    }

    static boolean shouldClearStoredToken(String currentApiBaseUrl, String nextApiBaseUrl) {
        return !Objects.equals(currentApiBaseUrl, nextApiBaseUrl);
    }

    static boolean replaceRuntimeBootstrapStateWithRollback(
        String currentApiBaseUrl,
        String nextApiBaseUrl,
        TokenStorage tokenStorage,
        BooleanSupplier persistence,
        BooleanSupplier runtimeRollback,
        Runnable pushReplacement
    ) throws TokenStorageException {
        boolean credentialMustBeRebound = shouldClearStoredToken(
            currentApiBaseUrl,
            nextApiBaseUrl
        );
        String previousToken = credentialMustBeRebound
            ? readStoredTokenForRuntimeMutation(tokenStorage)
            : null;
        if (credentialMustBeRebound) {
            tokenStorage.clearToken();
        }

        final boolean persisted;
        try {
            persisted = persistence.getAsBoolean();
        } catch (RuntimeException exception) {
            rollbackRuntimeBootstrapReplacement(
                exception,
                runtimeRollback,
                tokenStorage,
                previousToken,
                credentialMustBeRebound
            );
            throw exception;
        }

        if (!persisted) {
            RuntimeException failure = new RuntimeException(
                "Failed to persist Android runtime bootstrap"
            );
            if (!rollbackRuntimeBootstrapReplacement(
                failure,
                runtimeRollback,
                tokenStorage,
                previousToken,
                credentialMustBeRebound
            )) {
                throw failure;
            }
            return false;
        }

        try {
            pushReplacement.run();
            return true;
        } catch (RuntimeException exception) {
            rollbackRuntimeBootstrapReplacement(
                exception,
                runtimeRollback,
                tokenStorage,
                previousToken,
                credentialMustBeRebound
            );
            throw exception;
        }
    }

    private static boolean rollbackRuntimeBootstrapReplacement(
        RuntimeException failure,
        BooleanSupplier runtimeRollback,
        TokenStorage tokenStorage,
        String previousToken,
        boolean restoreCredential
    ) throws TokenStorageException {
        final boolean runtimeRestored;
        try {
            runtimeRestored = runtimeRollback.getAsBoolean();
        } catch (RuntimeException rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
            return false;
        }

        if (!runtimeRestored) {
            failure.addSuppressed(new IllegalStateException(
                "Failed to restore Android runtime bootstrap after replacement failure"
            ));
            return false;
        }

        try {
            restoreRuntimeCredential(tokenStorage, previousToken, restoreCredential);
        } catch (TokenStorageException tokenException) {
            tokenException.addSuppressed(failure);
            throw tokenException;
        }
        return true;
    }

    private static void restoreRuntimeCredential(
        TokenStorage tokenStorage,
        String previousToken,
        boolean restoreCredential
    ) throws TokenStorageException {
        if (restoreCredential && previousToken != null) {
            tokenStorage.saveToken(previousToken);
        }
    }

    static void clearRejectedLegacyRuntimeState(SharedPreferences preferences, TokenStorage tokenStorage) {
        String legacyApiBaseUrl = preferences.getString(API_BASE_URL_PREFERENCE_KEY, null);

        if (legacyApiBaseUrl == null || legacyApiBaseUrl.trim().isEmpty()) {
            return;
        }

        preferences.edit().remove(API_BASE_URL_PREFERENCE_KEY).apply();
        tokenStorage.clearToken();
    }

    static JSObject applyPersistedRuntimeBootstrap(
        SharedPreferences preferences,
        TokenStorage tokenStorage,
        AndroidPushRuntimeManager androidPushRuntimeManager,
        JSObject persistedRuntimeBootstrap
    ) {
        if (persistedRuntimeBootstrap == null) {
            androidPushRuntimeManager.apply(null);
            return null;
        }

        try {
            androidPushRuntimeManager.apply(
                AndroidPushRuntimeMetadata.fromBootstrap(persistedRuntimeBootstrap.optJSONObject("androidPush"))
            );
            return persistedRuntimeBootstrap;
        } catch (RuntimeException exception) {
            preferences.edit()
                .remove(RUNTIME_BOOTSTRAP_PREFERENCE_KEY)
                .remove(API_BASE_URL_PREFERENCE_KEY)
                .apply();
            tokenStorage.clearToken();
            androidPushRuntimeManager.apply(null);
            return null;
        }
    }

    static void schedulePersistedRuntimeBootstrapApplication(
        Executor executor,
        SharedPreferences preferences,
        TokenStorage tokenStorage,
        AndroidPushRuntimeManager androidPushRuntimeManager,
        JSObject persistedRuntimeBootstrap,
        Consumer<JSObject> completion
    ) {
        executor.execute(() -> {
            JSObject appliedBootstrap = null;
            try {
                appliedBootstrap = applyPersistedRuntimeBootstrap(
                    preferences,
                    tokenStorage,
                    androidPushRuntimeManager,
                    persistedRuntimeBootstrap
                );
            } catch (RuntimeException ignored) {
                // Startup recovery already clears rejected native runtime state.
            }
            completion.accept(appliedBootstrap);
        });
    }

    static boolean clearRuntimeBootstrapState(
        SharedPreferences preferences,
        TokenStorage tokenStorage
    ) {
        String previousRuntimeBootstrap = preferences.getString(
            RUNTIME_BOOTSTRAP_PREFERENCE_KEY,
            null
        );
        String previousApiBaseUrl = preferences.getString(API_BASE_URL_PREFERENCE_KEY, null);
        boolean persisted = preferences.edit()
            .remove(RUNTIME_BOOTSTRAP_PREFERENCE_KEY)
            .remove(API_BASE_URL_PREFERENCE_KEY)
            .commit();

        if (!persisted) {
            final boolean persistenceRestored;
            try {
                persistenceRestored = restoreRuntimeBootstrapPersistenceSynchronously(
                    preferences,
                    previousRuntimeBootstrap,
                    previousApiBaseUrl
                );
            } catch (RuntimeException rollbackFailure) {
                tokenStorage.clearToken();
                throw rollbackFailure;
            }
            if (!persistenceRestored) {
                tokenStorage.clearToken();
            }
            return false;
        }

        tokenStorage.clearToken();

        return true;
    }

    static boolean clearRuntimeBootstrapStateWithPushRollback(
        SharedPreferences preferences,
        TokenStorage tokenStorage,
        String previousToken,
        AndroidPushRuntimeManager androidPushRuntimeManager,
        AndroidPushRuntimeMetadata previousPushRuntime
    ) throws TokenStorageException {
        return clearRuntimeBootstrapStateWithPushRollback(
            preferences,
            tokenStorage,
            previousToken,
            () -> androidPushRuntimeManager.applyWithRollback(null, previousPushRuntime)
        );
    }

    static boolean clearRuntimeBootstrapStateWithPushRollback(
        SharedPreferences preferences,
        TokenStorage tokenStorage,
        String previousToken,
        Runnable pushCleanup
    ) throws TokenStorageException {
        String previousRuntimeBootstrap = preferences.getString(
            RUNTIME_BOOTSTRAP_PREFERENCE_KEY,
            null
        );
        String previousApiBaseUrl = preferences.getString(API_BASE_URL_PREFERENCE_KEY, null);
        if (!clearRuntimeBootstrapState(preferences, tokenStorage)) {
            return false;
        }

        try {
            pushCleanup.run();
            return true;
        } catch (RuntimeException exception) {
            final boolean persistenceRestored;
            try {
                persistenceRestored = restoreRuntimeBootstrapPersistenceSynchronously(
                    preferences,
                    previousRuntimeBootstrap,
                    previousApiBaseUrl
                );
            } catch (RuntimeException rollbackException) {
                exception.addSuppressed(rollbackException);
                throw exception;
            }
            if (persistenceRestored && previousToken != null) {
                try {
                    tokenStorage.saveToken(previousToken);
                } catch (TokenStorageException tokenException) {
                    tokenException.addSuppressed(exception);
                    throw tokenException;
                }
            }
            if (!persistenceRestored) {
                exception.addSuppressed(new IllegalStateException(
                    "Failed to restore Android runtime bootstrap after push cleanup failure"
                ));
            }
            throw exception;
        }
    }

    static String readStoredTokenForRuntimeMutation(TokenStorage tokenStorage) {
        try {
            return tokenStorage.getToken();
        } catch (TokenStorageException ignored) {
            return null;
        }
    }

    static void revokeNativeAuthenticationAfterRuntimeClear(
        String token,
        String apiOrigin,
        NativeAuthenticationRevoker revoker
    ) {
        String normalizedApiOrigin = apiOrigin == null ? "" : apiOrigin.trim();
        if (normalizedApiOrigin.isEmpty() || token == null || token.trim().isEmpty()) {
            return;
        }

        try {
            revoker.revoke(normalizedApiOrigin, token);
        } catch (IOException | JSONException | NativeAuthHttpException | RuntimeException ignored) {
            // Runtime reset remains available offline; server logout is best-effort.
        }
    }

    static boolean retirePushAndClearNativeCredentialForLogout(
        TokenStorage tokenStorage,
        PushRegistrationRetirement retirement
    ) {
        try {
            return retirement.retire();
        } catch (TokenStorageException exception) {
            // Without a confirmed retained registration, attempt server logout directly.
            return false;
        } finally {
            tokenStorage.clearToken();
        }
    }

    static boolean restoreRuntimeBootstrapPersistenceSynchronously(
        SharedPreferences preferences,
        String previousRuntimeBootstrap,
        String previousApiBaseUrl
    ) {
        SharedPreferences.Editor editor = preferences.edit();

        if (previousRuntimeBootstrap == null || previousRuntimeBootstrap.trim().isEmpty()) {
            editor.remove(RUNTIME_BOOTSTRAP_PREFERENCE_KEY);
        } else {
            editor.putString(RUNTIME_BOOTSTRAP_PREFERENCE_KEY, previousRuntimeBootstrap);
        }
        if (previousApiBaseUrl == null || previousApiBaseUrl.trim().isEmpty()) {
            editor.remove(API_BASE_URL_PREFERENCE_KEY);
        } else {
            editor.putString(API_BASE_URL_PREFERENCE_KEY, previousApiBaseUrl);
        }

        return editor.commit();
    }

    private boolean persistRuntimeBootstrap(JSObject bootstrap) {
        return getNativeAuthPreferences()
            .edit()
            .putString(RUNTIME_BOOTSTRAP_PREFERENCE_KEY, bootstrap.toString())
            .remove(API_BASE_URL_PREFERENCE_KEY)
            .commit();
    }

    static JSObject buildRuntimeBootstrapPayload(JSObject bootstrap) {
        JSObject payload = new JSObject();

        if (bootstrap == null) {
            payload.put("configured", false);
            return payload;
        }

        payload.put("configured", true);
        payload.put("bootstrap", bootstrap);

        return payload;
    }

    private JSObject getPersistedRuntimeBootstrap() {
        return loadPersistedRuntimeBootstrap(getNativeAuthPreferences());
    }

    static JSObject loadPersistedRuntimeBootstrap(SharedPreferences preferences) {
        String rawBootstrap = preferences.getString(RUNTIME_BOOTSTRAP_PREFERENCE_KEY, null);

        if (rawBootstrap == null || rawBootstrap.trim().isEmpty()) {
            return null;
        }

        try {
            return normalizeRuntimeBootstrap(new JSONObject(rawBootstrap));
        } catch (JSONException | ConfiguredApiBaseUrlException | InvalidRuntimeBootstrapException exception) {
            preferences.edit().remove(RUNTIME_BOOTSTRAP_PREFERENCE_KEY).apply();
            return null;
        }
    }

    static JSObject buildRuntimeBootstrap(
        String instanceDisplayName,
        String apiOrigin,
        String rawApiBaseUrl,
        JSONObject androidPush,
        JSONObject features
    ) throws JSONException {
        JSObject bootstrap = new JSObject();
        bootstrap.put("instanceDisplayName", instanceDisplayName);
        bootstrap.put("apiOrigin", apiOrigin);
        bootstrap.put("rawApiBaseUrl", rawApiBaseUrl);

        if (androidPush != null) {
            bootstrap.put("androidPush", androidPush);
        }

        if (features != null) {
            bootstrap.put("features", features);
        }

        return normalizeRuntimeBootstrap(bootstrap);
    }

    static JSObject normalizeRuntimeBootstrap(JSONObject bootstrap)
        throws JSONException, ConfiguredApiBaseUrlException, InvalidRuntimeBootstrapException {
        if (bootstrap == null) {
            throw new InvalidRuntimeBootstrapException(
                "Android runtime bootstrap is missing",
                "RUNTIME_BOOTSTRAP_INVALID"
            );
        }

        String instanceDisplayName = normalizeRequiredString(
            bootstrap.optString("instanceDisplayName", null),
            "Android runtime bootstrap requires an instance display name"
        );
        String rawApiBaseUrl = normalizeRequiredString(
            firstNonBlank(bootstrap.optString("rawApiBaseUrl", null), bootstrap.optString("apiOrigin", null)),
            "Android runtime bootstrap requires a raw API base URL"
        );
        if (!isBoundedValue(instanceDisplayName, MAX_RUNTIME_DISPLAY_NAME_CHARACTERS)
            || !isBoundedValue(rawApiBaseUrl, MAX_RUNTIME_URL_CHARACTERS)) {
            throw new InvalidRuntimeBootstrapException(
                "Android runtime bootstrap exceeds the allowed size",
                "RUNTIME_BOOTSTRAP_INVALID"
            );
        }
        String canonicalApiOrigin = resolveCanonicalBootstrapApiOrigin(
            firstNonBlank(bootstrap.optString("apiOrigin", null), rawApiBaseUrl)
        );

        JSONObject features = bootstrap.optJSONObject("features");
        JSObject normalized = new JSObject();
        normalized.put("instanceDisplayName", instanceDisplayName);
        normalized.put("apiOrigin", canonicalApiOrigin);
        normalized.put("rawApiBaseUrl", rawApiBaseUrl.trim());

        JSObject normalizedFeatures = new JSObject();
        normalizedFeatures.put(
            "passwordLoginEnabled",
            features != null && features.optBoolean("passwordLoginEnabled", false)
        );
        normalizedFeatures.put(
            "passkeyLoginEnabled",
            features != null && features.optBoolean("passkeyLoginEnabled", false)
        );
        normalized.put("features", normalizedFeatures);

        AndroidPushRuntimeMetadata androidPush = AndroidPushRuntimeMetadata.fromBootstrap(
            bootstrap.optJSONObject("androidPush")
        );

        if (androidPush != null) {
            normalized.put("androidPush", androidPush.toJsObject());
        }

        return normalized;
    }

    static String normalizeRequiredString(String value, String message)
        throws InvalidRuntimeBootstrapException {
        if (value == null || value.trim().isEmpty()) {
            throw new InvalidRuntimeBootstrapException(message, "RUNTIME_BOOTSTRAP_INVALID");
        }

        return value.trim();
    }

    static String firstNonBlank(String preferred, String fallback) {
        if (preferred != null && !preferred.trim().isEmpty()) {
            return preferred;
        }

        return fallback;
    }

    private SharedPreferences getNativeAuthPreferences() {
        return getContext().getSharedPreferences(NATIVE_AUTH_PREFERENCES_NAME, Context.MODE_PRIVATE);
    }

    private static boolean isAuthenticationRejection(Exception exception) {
        return exception instanceof NativeAuthHttpException httpException
            && httpException.getStatusCode() == 401;
    }

    private void completeAuthenticationRequest(
        String requestId,
        boolean authenticationRejected,
        NativeAuthHttpClient.CancellationSignal cancellation,
        Runnable completion
    ) {
        if (authenticationRejected) {
            invalidateAuthenticationRequest(requestId, cancellation, completion);
            retryDeferredSessionRelease();
        } else {
            taskExecutor.completeAuthenticated(requestId, completion);
        }
    }

    private void invalidateAuthenticationRequest(
        String requestId,
        NativeAuthHttpClient.CancellationSignal cancellation,
        Runnable completion
    ) {
        taskExecutor.runRejectedSessionTransition(requestId, () -> {
            if (!invalidationCoordinator.invalidateRejected(apiBaseUrl, cancellation)) {
                Logger.warn("Android authenticated push teardown remains pending");
            }
            completion.run();
            notifySessionInvalidated();
        });
    }

    private void notifySessionInvalidated() {
        JSObject state = new JSObject();
        state.put("sessionInvalidated", true);
        notifyListeners(NATIVE_AUTH_LIFECYCLE_CHANGED_EVENT, state, true);
    }

    private void requireNetworkConnection() throws NetworkUnavailableException {
        if (!networkState.isNetworkAvailable(getContext())) {
            throw new NetworkUnavailableException(
                "Android auth requires an active internet connection"
            );
        }
    }

    static final class ConfiguredApiBaseUrlException extends IllegalStateException {
        private final String errorCode;

        ConfiguredApiBaseUrlException(String message, String errorCode, Throwable cause) {
            super(message, cause);
            this.errorCode = errorCode;
        }

        ConfiguredApiBaseUrlException(String message, String errorCode) {
            super(message);
            this.errorCode = errorCode;
        }

        String getErrorCode() {
            return errorCode;
        }
    }

    static final class InvalidRuntimeBootstrapException extends IllegalStateException {
        private final String errorCode;

        InvalidRuntimeBootstrapException(String message, String errorCode) {
            super(message);
            this.errorCode = errorCode;
        }

        String getErrorCode() {
            return errorCode;
        }
    }
}
