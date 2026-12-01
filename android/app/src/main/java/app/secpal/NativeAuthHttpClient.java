/*
 * SPDX-FileCopyrightText: 2026 SecPal Contributors
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

package app.secpal;

import android.os.Build;
import android.util.Base64;
import android.util.JsonReader;
import android.util.JsonToken;

import com.getcapacitor.JSObject;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.StringReader;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

class NativeAuthHttpClient {
    private static final String MEMBERSHIP_UI_AUTHORIZATION = "/v1/auth/membership-context/ui-authorization";
    private static final long MEMBERSHIP_PROJECTION_MAX_LEASE_MILLIS = TimeUnit.SECONDS.toMillis(30);
    private static final Set<String> MEMBERSHIP_COLLECTIONS = Set.of(
        "customers", "sites", "employees", "establishments", "activity_logs"
    );
    private static final Set<String> MEMBERSHIP_ADMINISTRATION = Set.of(
        "read", "assign_permission", "assign_role", "assign_scope", "revoke"
    );
    private static final Set<String> MEMBERSHIP_TARGETLESS_ACTIONS = Set.of(
        "customers.create", "sites.create", "employees.create", "memberships.invite"
    );
    private static final Set<String> MEMBERSHIP_RESOURCE_ACTIONS = Set.of(
        "customers.transactional_edit", "customers.delete", "sites.update", "sites.delete",
        "employees.update", "employees.delete", "onboarding.confirm"
    );
    static final int CONNECT_TIMEOUT_MILLIS = 15_000;
    static final int READ_TIMEOUT_MILLIS = 15_000;
    static final int WRITE_TIMEOUT_MILLIS = 15_000;
    static final int TOTAL_REQUEST_LIFETIME_MILLIS = 30_000;
    static final int MAX_DEDICATED_JSON_RESPONSE_BODY_BYTES = 256 * 1024;
    static final int MAX_REQUEST_BODY_BASE64_CHARACTERS =
        ((NativeAuthRequestPolicy.MAX_REQUEST_BODY_BYTES + 2) / 3) * 4;
    private static final int MIN_UPLOAD_BYTES_PER_SECOND = 64 * 1024;
    private static final int UPLOAD_DEADLINE_OVERHEAD_MILLIS = 15_000;
    private static final int TOTAL_DEADLINE_OVERHEAD_MILLIS = 5_000;
    private static final int CURRENT_USER_CONNECT_TIMEOUT_MILLIS = 3000;
    private static final int CURRENT_USER_READ_TIMEOUT_MILLIS = 3000;
    private static final Pattern REQUEST_BODY_BASE64_PATTERN = Pattern.compile(
        "^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$"
    );
    private static final Pattern MEMBERSHIP_UUID = Pattern.compile(
        "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
    );
    private static final ScheduledThreadPoolExecutor WRITE_DEADLINE_SCHEDULER =
        createWriteDeadlineScheduler();

    private static ScheduledThreadPoolExecutor createWriteDeadlineScheduler() {
        ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "secpal-native-auth-write-deadline");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        return scheduler;
    }
    private final ConnectionFactory connectionFactory;

    NativeAuthHttpClient() {
        this(url -> (HttpURLConnection) url.openConnection());
    }

    NativeAuthHttpClient(ConnectionFactory connectionFactory) {
        this.connectionFactory = connectionFactory;
    }

    LoginResponse login(String baseUrl, String email, String password) throws IOException, JSONException, NativeAuthHttpException {
        JSONObject requestBody = new JSONObject()
            .put("email", email)
            .put("password", password)
            .put("device_name", buildDeviceName(Build.MANUFACTURER, Build.MODEL));

        JSONObject response = sendJsonRequest(baseUrl, "/v1/auth/token", "POST", requestBody, null);

        return parseLoginResponse(response);
    }

    PasskeyChallenge startTokenPasskeyAuthenticationChallenge(String baseUrl, String deviceName)
        throws IOException, JSONException, NativeAuthHttpException {
        JSONObject response = sendJsonRequest(
            baseUrl,
            "/v1/auth/token/passkeys/challenges",
            "POST",
            buildTokenPasskeyAuthenticationChallengeRequestBody(deviceName),
            null
        );

        return parsePasskeyChallengeResponse(response);
    }

    /**
     * Builds the request payload for the public, token-mode passkey challenge endpoint.
     *
     * <p>The native bridge only issues discoverable-only public passkey challenges; the API
     * prohibits an {@code email} field on this surface (see SecPal/api#1101). Keeping the body
     * builder in a single place makes the discoverable-only contract trivially testable and
     * prevents accidental email reintroduction through additional call sites.</p>
     */
    static JSONObject buildTokenPasskeyAuthenticationChallengeRequestBody(String deviceName)
        throws JSONException {
        return new JSONObject().put("device_name", deviceName);
    }

    LoginResponse verifyTokenPasskeyAuthenticationChallenge(String baseUrl, String challengeId, JSObject credential)
        throws IOException, JSONException, NativeAuthHttpException {
        String normalizedChallengeId = normalizeChallengeId(challengeId);
        JSONObject requestBody = new JSONObject().put("credential", credential);
        JSONObject response = sendJsonRequest(
            baseUrl,
            "/v1/auth/token/passkeys/challenges/" + normalizedChallengeId + "/verify",
            "POST",
            requestBody,
            null
        );

        return parseLoginResponse(response);
    }

    JSObject getCurrentUser(String baseUrl, String token) throws IOException, JSONException, NativeAuthHttpException {
        return getCurrentUser(baseUrl, token, new CancellationSignal());
    }

    JSObject getCurrentUser(String baseUrl, String token, CancellationSignal cancellation)
        throws IOException, JSONException, NativeAuthHttpException {
        JSONObject response = sendJsonRequest(
            baseUrl,
            "/v1/me",
            "GET",
            null,
            token,
            cancellation
        );

        return JSObject.fromJSONObject(response);
    }

    JSObject getMembershipContext(String baseUrl, String token, CancellationSignal cancellation)
        throws IOException, JSONException, NativeAuthHttpException {
        return readMembershipContext(baseUrl, token, cancellation).context();
    }

    MembershipRead readMembershipContext(String baseUrl, String token, CancellationSignal cancellation)
        throws IOException, JSONException, NativeAuthHttpException {
        RequestResponse response = membershipRequest(
            baseUrl, "/v1/auth/membership-context", "GET", null, token, cancellation
        );
        requireAdoptionStatus(response, 200);
        String revision = response.getAdoptionRevision();
        return new MembershipRead(
            parseMembershipContext(new JSONObject(response.getResponseBodyAsString())),
            revision == null ? null : membershipUuid(revision)
        );
    }

    record MembershipRead(JSObject context, String revision) {}

    JSObject getMembershipUiAuthorization(String baseUrl, String token, CancellationSignal cancellation)
        throws IOException, JSONException, NativeAuthHttpException {
        return membershipAuthorization(baseUrl, token, MEMBERSHIP_UI_AUTHORIZATION, false, cancellation);
    }

    JSObject getMembershipResourceUiAuthorization(
        String baseUrl, String token, String kind, Object id, CancellationSignal cancellation
    ) throws IOException, JSONException, NativeAuthHttpException {
        if (!("customer".equals(kind) || "site".equals(kind) || "employee".equals(kind))) {
            throw new JSONException("Invalid Android authorization resource kind");
        }
        String resource = MEMBERSHIP_UI_AUTHORIZATION + "/" + kind + "/" + membershipUuid(id);
        return membershipAuthorization(baseUrl, token, resource, true, cancellation);
    }

    private JSObject membershipAuthorization(
        String baseUrl, String token, String path, boolean resource, CancellationSignal cancellation
    ) throws IOException, JSONException, NativeAuthHttpException {
        String selected = selectedMembership(getMembershipContext(baseUrl, token, cancellation));
        if (selected == null) {
            return unavailableMembershipAuthorization();
        }
        JSONObject response = sendJsonRequest(baseUrl, path, "GET", null, token, cancellation);
        return parseMembershipAuthorization(response, selected, resource, System.currentTimeMillis());
    }

    String prepareMembership(
        String baseUrl, String token, String revision, String target, CancellationSignal cancellation
    ) throws IOException, JSONException, NativeAuthHttpException {
        RequestResponse response = membershipRequest(
            baseUrl, "/v1/auth/token/membership-context", "PUT",
            new JSONObject().put("membership_id", membershipUuid(target)).put("revision", membershipUuid(revision)),
            token, cancellation
        );
        if (response.getStatusCode() == 409 && "MEMBERSHIP_UNAVAILABLE".equals(
            new JSONObject(response.getResponseBodyAsString()).opt("code")
        )) {
            throw new UnavailableMembershipException();
        }
        requireAdoptionStatus(response, 200);
        JSONObject body = new JSONObject(response.getResponseBodyAsString());
        Object value = body.get("token");
        if (body.length() != 2 || !(value instanceof String candidate)
            || candidate.isBlank() || !candidate.equals(candidate.trim()) || candidate.equals(token)
            || candidate.length() > AndroidPushIdentityStorage.MAX_AUTH_TOKEN_CHARACTERS) {
            throw new JSONException("Invalid Android membership candidate");
        }
        membershipTimestamp(body.get("prepare_expires_at"));
        return candidate;
    }

    void confirmMembership(String origin, String candidate, String revision, CancellationSignal cancellation)
        throws IOException, JSONException, NativeAuthHttpException {
        requireAdoptionStatus(membershipRequest(
            origin, adoptionPath(revision) + "/confirm", "POST", null, candidate, cancellation
        ), 204);
    }

    void cancelMembership(String origin, String credential, String revision, CancellationSignal cancellation)
        throws IOException, JSONException, NativeAuthHttpException {
        requireAdoptionStatus(membershipRequest(
            origin, adoptionPath(revision), "DELETE", null, credential, cancellation
        ), 204);
    }

    private static String adoptionPath(String revision) throws JSONException {
        return "/v1/auth/token/membership-context/adoptions/" + membershipUuid(revision);
    }

    private RequestResponse membershipRequest(
        String origin, String path, String method, JSONObject body, String credential, CancellationSignal cancellation
    ) throws IOException, NativeAuthHttpException {
        return sendRequest(
            origin, path, method, body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8),
            credential, "application/json", "application/json", null, false,
            NativeAuthRequestPolicy.ResponseKind.JSON, MAX_DEDICATED_JSON_RESPONSE_BODY_BYTES, cancellation
        );
    }

    private static void requireAdoptionStatus(RequestResponse response, int expected)
        throws NativeAuthHttpException {
        if (response.getStatusCode() != expected) {
            throw new NativeAuthHttpException("Android membership adoption operation failed", response.getStatusCode());
        }
    }

    static final class UnavailableMembershipException extends NativeAuthHttpException {
        UnavailableMembershipException() {
            super("This membership is unavailable", 409);
        }
    }

    void logout(String baseUrl, String token) throws IOException, JSONException, NativeAuthHttpException {
        logout(baseUrl, token, new CancellationSignal());
    }

    void logout(String baseUrl, String token, CancellationSignal cancellation)
        throws IOException, JSONException, NativeAuthHttpException {
        sendJsonRequest(baseUrl, "/v1/auth/logout", "POST", null, token, cancellation);
    }

    JSObject request(
        String baseUrl,
        String token,
        String method,
        String path,
        String requestBodyBase64,
        String contentType,
        String accept
    )
        throws IOException, NativeAuthHttpException {
        return request(
            baseUrl,
            token,
            method,
            path,
            requestBodyBase64,
            contentType,
            accept,
            new CancellationSignal()
        );
    }

    JSObject request(
        String baseUrl,
        String token,
        String method,
        String path,
        String requestBodyBase64,
        String contentType,
        String accept,
        CancellationSignal cancellation
    )
        throws IOException, NativeAuthHttpException {
        byte[] requestBody = decodeRequestBody(requestBodyBase64);
        NativeAuthRequestPolicy.AuthorizedRequest authorizedRequest = NativeAuthRequestPolicy.authorize(
            method,
            path,
            contentType,
            accept,
            requestBody == null ? 0 : requestBody.length
        );
        return requestAuthorized(
            baseUrl,
            token,
            authorizedRequest,
            requestBody,
            NativeAuthRequestPolicy.MAX_RESPONSE_BODY_BYTES,
            cancellation
        );
    }

    JSObject requestAuthorized(
        String baseUrl,
        String token,
        NativeAuthRequestPolicy.AuthorizedRequest authorizedRequest,
        String requestBodyBase64,
        CancellationSignal cancellation
    ) throws IOException, NativeAuthHttpException {
        return requestAuthorized(
            baseUrl,
            token,
            authorizedRequest,
            decodeRequestBody(requestBodyBase64),
            NativeAuthRequestPolicy.MAX_RESPONSE_BODY_BYTES,
            cancellation
        );
    }

    JSObject requestAuxiliaryJson(
        String baseUrl,
        String token,
        String method,
        String path,
        String requestBodyBase64,
        String contentType,
        String accept,
        CancellationSignal cancellation
    ) throws IOException, NativeAuthHttpException {
        int requestBodyLength = decodedRequestBodyLength(requestBodyBase64);
        NativeAuthRequestPolicy.AuthorizedRequest authorizedRequest =
            NativeAuthRequestPolicy.authorizeAndroidPush(
                method,
                path,
                contentType,
                accept,
                requestBodyLength
            );
        return requestAuthorized(
            baseUrl,
            token,
            authorizedRequest,
            decodeRequestBody(requestBodyBase64),
            MAX_DEDICATED_JSON_RESPONSE_BODY_BYTES,
            cancellation
        );
    }

    private JSObject requestAuthorized(
        String baseUrl,
        String token,
        NativeAuthRequestPolicy.AuthorizedRequest authorizedRequest,
        byte[] requestBody,
        int maxResponseBodyBytes,
        CancellationSignal cancellation
    ) throws IOException, NativeAuthHttpException {
        RequestResponse response = sendRequest(
            baseUrl,
            authorizedRequest.getCanonicalPathAndQuery(),
            authorizedRequest.getMethod(),
            requestBody,
            token,
            authorizedRequest.getContentType(),
            authorizedRequest.getAccept(),
            authorizedRequest.getIfMatch(),
            false,
            authorizedRequest.getResponseKind(),
            maxResponseBodyBytes,
            cancellation
        );

        JSObject payload = new JSObject();
        payload.put("status", response.getStatusCode());
        payload.put("bodyBase64", response.getResponseBodyBase64());

        if (response.getContentType() != null && !response.getContentType().isEmpty()) {
            payload.put("contentType", response.getContentType());
        }
        if (response.getEtag() != null) {
            payload.put("etag", response.getEtag());
        }

        return payload;
    }

    private JSONObject sendJsonRequest(String baseUrl, String path, String method, JSONObject requestBody, String bearerToken)
        throws IOException, JSONException, NativeAuthHttpException {
        return sendJsonRequest(
            baseUrl,
            path,
            method,
            requestBody,
            bearerToken,
            new CancellationSignal()
        );
    }

    private JSONObject sendJsonRequest(
        String baseUrl,
        String path,
        String method,
        JSONObject requestBody,
        String bearerToken,
        CancellationSignal cancellation
    )
        throws IOException, JSONException, NativeAuthHttpException {
        RequestResponse response = sendRequest(
            baseUrl,
            path,
            method,
            requestBody == null ? null : requestBody.toString().getBytes(StandardCharsets.UTF_8),
            bearerToken,
            "application/json",
            "application/json",
            null,
            true,
            NativeAuthRequestPolicy.ResponseKind.JSON,
            MAX_DEDICATED_JSON_RESPONSE_BODY_BYTES,
            cancellation
        );

        String responseBody = response.getResponseBodyAsString();

        return responseBody.isEmpty() ? new JSONObject() : new JSONObject(responseBody);
    }

    private RequestResponse sendRequest(
        String baseUrl,
        String path,
        String method,
        byte[] requestBody,
        String bearerToken,
        String contentType,
        String accept,
        String ifMatch,
        boolean throwOnError,
        NativeAuthRequestPolicy.ResponseKind responseKind,
        int maxResponseBodyBytes,
        CancellationSignal cancellation
    )
        throws IOException, NativeAuthHttpException {
        if (requestBody != null
            && requestBody.length > NativeAuthRequestPolicy.MAX_REQUEST_BODY_BYTES) {
            throw new NativeAuthHttpException(
                "Android auth bridge request exceeds the allowed size",
                0
            );
        }
        cancellation.throwIfCancelled();
        HttpURLConnection connection = connectionFactory.open(
            new URL(normalizeBaseUrl(baseUrl) + path)
        );
        cancellation.registerConnection(connection);
        int statusCode = 0;
        try {
            cancellation.throwIfCancelled();
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod(method);
            connection.setConnectTimeout(resolveConnectTimeoutMillis(method, path));
            connection.setReadTimeout(resolveReadTimeoutMillis(method, path));

            if (accept != null && !accept.trim().isEmpty()) {
                connection.setRequestProperty("Accept", accept);
            }

            if (contentType != null && !contentType.trim().isEmpty()) {
                connection.setRequestProperty("Content-Type", contentType);
            }

            if (bearerToken != null) {
                connection.setRequestProperty("Authorization", "Bearer " + bearerToken);
            }
            if (ifMatch != null) {
                connection.setRequestProperty("If-Match", ifMatch);
            }

            if (requestBody != null && requestBody.length > 0) {
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(requestBody.length);
                ScheduledFuture<?> writeDeadline = WRITE_DEADLINE_SCHEDULER.schedule(
                    cancellation::cancelForTimeout,
                    resolveWriteTimeoutMillis(requestBody.length),
                    TimeUnit.MILLISECONDS
                );
                try {
                    try (OutputStream outputStream = connection.getOutputStream()) {
                        cancellation.registerOutputStream(outputStream);
                        cancellation.throwIfCancelled();
                        outputStream.write(requestBody);
                        cancellation.clearOutputStream(outputStream);
                    }
                } finally {
                    writeDeadline.cancel(false);
                }
            }

            statusCode = connection.getResponseCode();
            cancellation.throwIfCancelled();
            rejectAuthenticatedRedirect(statusCode);
            int responseErrorStatusCode = statusCode >= 400 ? statusCode : 0;
            long declaredResponseLength = connection.getContentLengthLong();
            if (declaredResponseLength > maxResponseBodyBytes) {
                throw new NativeAuthHttpException(
                    "Android auth bridge response exceeds the allowed size",
                    responseErrorStatusCode
                );
            }
            InputStream responseStream = statusCode >= 400 ? connection.getErrorStream() : connection.getInputStream();
            byte[] responseBody;
            if (responseStream != null) {
                try (InputStream in = responseStream) {
                    cancellation.registerInputStream(in);
                    responseBody = readResponseBodyBytes(
                        in,
                        maxResponseBodyBytes,
                        responseErrorStatusCode
                    );
                    cancellation.clearInputStream(in);
                }
            } else {
                responseBody = new byte[0];
            }

            validateResponseContentType(responseKind, statusCode, responseBody.length, connection.getContentType());

            if (statusCode >= 400 && throwOnError) {
                throw new NativeAuthHttpException(
                    buildErrorMessage(new String(responseBody, StandardCharsets.UTF_8), statusCode),
                    statusCode
                );
            }
            final String etag;
            try {
                etag = NativeAuthRequestPolicy.validateEntityTag(connection.getHeaderField("ETag"), true);
            } catch (NativeAuthHttpException exception) {
                throw new NativeAuthHttpException(exception.getMessage(), responseErrorStatusCode);
            }
            return new RequestResponse(
                statusCode,
                responseBody,
                connection.getContentType(),
                etag,
                "/v1/auth/membership-context".equals(path)
                    ? connection.getHeaderField("SecPal-Adoption-Revision") : null
            );
        } catch (IOException exception) {
            if (exception instanceof NativeAuthCancelledException) {
                NativeAuthCancelledException cancellationException =
                    (NativeAuthCancelledException) exception;
                if (statusCode > 0
                    && cancellationException.getResponseStatusCode() == 0) {
                    throw new NativeAuthCancelledException(
                        cancellationException.getReasonCode(),
                        cancellationException,
                        statusCode
                    );
                }
                throw cancellationException;
            }
            if (cancellation.isCancelled()) {
                throw cancellation.cancelledException(exception, statusCode);
            }
            if (statusCode >= 400) {
                throw new NativeAuthHttpException(
                    "Android auth request failed with status " + statusCode,
                    statusCode
                );
            }
            throw exception;
        } finally {
            cancellation.clearConnection(connection);
            connection.disconnect();
        }
    }

    static int resolveConnectTimeoutMillis(String method, String path) {
        return isCurrentUserBootstrapRequest(method, path)
            ? CURRENT_USER_CONNECT_TIMEOUT_MILLIS
            : CONNECT_TIMEOUT_MILLIS;
    }

    static int resolveReadTimeoutMillis(String method, String path) {
        return isCurrentUserBootstrapRequest(method, path)
            ? CURRENT_USER_READ_TIMEOUT_MILLIS
            : READ_TIMEOUT_MILLIS;
    }

    static int resolveWriteTimeoutMillis(int requestBodyBytes) {
        if (requestBodyBytes <= 0) {
            return WRITE_TIMEOUT_MILLIS;
        }

        long transferMillis = (
            (long) requestBodyBytes * 1000L + MIN_UPLOAD_BYTES_PER_SECOND - 1L
        ) / MIN_UPLOAD_BYTES_PER_SECOND;
        return (int) Math.max(
            WRITE_TIMEOUT_MILLIS,
            transferMillis + UPLOAD_DEADLINE_OVERHEAD_MILLIS
        );
    }

    static int resolveTotalRequestLifetimeMillis(int requestBodyBytes) {
        if (requestBodyBytes <= 0) {
            return TOTAL_REQUEST_LIFETIME_MILLIS;
        }

        return Math.max(
            TOTAL_REQUEST_LIFETIME_MILLIS,
            resolveWriteTimeoutMillis(requestBodyBytes)
                + READ_TIMEOUT_MILLIS
                + TOTAL_DEADLINE_OVERHEAD_MILLIS
        );
    }

    static int getPendingWriteDeadlineCountForTest() {
        return WRITE_DEADLINE_SCHEDULER.getQueue().size();
    }

    private static boolean isCurrentUserBootstrapRequest(String method, String path) {
        return "GET".equals(method) && "/v1/me".equals(path);
    }

    static String normalizeBaseUrl(String baseUrl) throws NativeAuthHttpException {
        if (baseUrl == null) {
            throw new NativeAuthHttpException("Android auth bridge requires an API base URL", 0);
        }

        String normalizedBaseUrl = baseUrl.trim();
        URL parsedUrl;

        try {
            parsedUrl = new URL(normalizedBaseUrl);
        } catch (MalformedURLException exception) {
            throw new NativeAuthHttpException("Android auth bridge requires an absolute API base URL", 0);
        }

        if (!"https".equals(parsedUrl.getProtocol()) && !"http".equals(parsedUrl.getProtocol())) {
            throw new NativeAuthHttpException("Android auth bridge requires an absolute API base URL", 0);
        }
        if ("http".equals(parsedUrl.getProtocol())) {
            throw new InsecureApiBaseUrlException();
        }

        if (parsedUrl.getHost() == null || parsedUrl.getHost().trim().isEmpty()) {
            throw new NativeAuthHttpException("Android auth bridge requires an absolute API base URL", 0);
        }

        if ((parsedUrl.getUserInfo() != null && !parsedUrl.getUserInfo().isEmpty())
            || (parsedUrl.getPath() != null && !parsedUrl.getPath().isEmpty() && !"/".equals(parsedUrl.getPath()))
            || parsedUrl.getQuery() != null
            || parsedUrl.getRef() != null) {
            throw new NativeAuthHttpException(
                "Android auth bridge requires a bare API origin without userinfo, path, query, or fragment",
                0
            );
        }

        StringBuilder origin = new StringBuilder(parsedUrl.getProtocol())
            .append("://")
            .append(parsedUrl.getHost());

        if (parsedUrl.getPort() != -1 && parsedUrl.getPort() != parsedUrl.getDefaultPort()) {
            origin.append(":").append(parsedUrl.getPort());
        }

        return origin.toString();
    }

    static String buildErrorMessage(String responseBody, int statusCode) {
        try (JsonReader reader = new JsonReader(new StringReader(responseBody))) {
            if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                reader.beginObject();
                String message = null;
                while (reader.hasNext()) {
                    if ("message".equals(reader.nextName())) {
                        if (reader.peek() == JsonToken.STRING) {
                            message = reader.nextString();
                            continue;
                        }
                        message = null;
                    }
                    reader.skipValue();
                }
                reader.endObject();
                if (message != null && reader.peek() == JsonToken.END_DOCUMENT) {
                    return message;
                }
            }
        } catch (IOException | IllegalStateException | NumberFormatException ignored) {
            // Fall back to the HTTP status when the response cannot be parsed.
        }

        return "Android auth request failed with status " + statusCode;
    }

    static String normalizeHttpMethod(String method) throws NativeAuthHttpException {
        if (method == null || method.trim().isEmpty()) {
            throw new NativeAuthHttpException("Android auth bridge requires an HTTP method", 0);
        }

        String normalizedMethod = method.trim().toUpperCase(Locale.US);

        switch (normalizedMethod) {
            case "GET":
            case "POST":
            case "PUT":
            case "PATCH":
            case "DELETE":
                return normalizedMethod;
            default:
                throw new NativeAuthHttpException("Android auth bridge does not support method " + normalizedMethod, 0);
        }
    }

    static LoginResponse parseLoginResponse(JSONObject response) throws JSONException {
        return new LoginResponse(response.getString("token"), JSObject.fromJSONObject(response.getJSONObject("user")));
    }

    static JSObject parseMembershipContext(JSONObject response) throws JSONException {
        Object preference = response.get("preference");
        if (response.length() != 2 || !("ask".equals(preference) || "resume_last".equals(preference))) {
            throw new JSONException("Invalid Android membership context");
        }
        JSONArray memberships = response.getJSONArray("memberships");
        Set<String> ids = new HashSet<>();
        boolean selectedActive = false;
        for (int index = 0; index < memberships.length(); index++) {
            JSONObject row = memberships.getJSONObject(index);
            Object status = row.get("status");
            Object tenantName = row.get("tenant_name");
            Object selected = row.get("selected");
            boolean hasEmployee = row.has("employee_id");
            if (row.length() != (hasEmployee ? 5 : 4)
                || !(tenantName instanceof String name) || name.isEmpty()
                || !("active".equals(status) || "planned".equals(status))
                || !(selected instanceof Boolean chosen)
                || !ids.add(membershipUuid(row.get("membership_id")))
                || (chosen && (!"active".equals(status) || selectedActive))) {
                throw new JSONException("Invalid Android membership entry");
            }
            if (hasEmployee) {
                membershipUuid(row.get("employee_id"));
            }
            selectedActive |= chosen;
        }
        return JSObject.fromJSONObject(response);
    }

    static String selectedMembership(JSONObject context) throws JSONException {
        JSONArray members = context.getJSONArray("memberships");
        for (int index = 0; index < members.length(); index++) {
            JSONObject member = members.getJSONObject(index);
            if (Boolean.TRUE.equals(member.get("selected"))) {
                return member.getString("membership_id");
            }
        }
        return null;
    }

    private static JSObject unavailableMembershipAuthorization() throws JSONException {
        return JSObject.fromJSONObject(new JSONObject().put("authorization", JSONObject.NULL));
    }

    static JSObject parseMembershipAuthorization(JSONObject response, String selected, boolean resource, long now)
        throws JSONException {
        if (response.length() != 1 || !response.has("authorization")) {
            throw new JSONException("Invalid Android membership authorization response");
        }
        if (response.isNull("authorization")) {
            return unavailableMembershipAuthorization();
        }
        JSONObject authorization = response.getJSONObject("authorization");
        JSONObject context = authorization.getJSONObject("context");
        long checked = membershipTimestamp(context.get("checked_at"));
        long expiry = membershipTimestamp(context.get("expires_at"));
        if (context.length() != 3 || !selected.equals(membershipUuid(context.get("membership_id")))
            || expiry <= checked || expiry <= now || expiry - checked > MEMBERSHIP_PROJECTION_MAX_LEASE_MILLIS) {
            return unavailableMembershipAuthorization();
        }
        if (authorization.length() != (resource ? 2 : 4)) {
            throw new JSONException("Invalid Android membership authorization fields");
        }
        if (!resource) {
            validateScopeCoverage(authorization.getJSONObject("collections"), MEMBERSHIP_COLLECTIONS);
            validateScopeCoverage(authorization.getJSONObject("administration"), MEMBERSHIP_ADMINISTRATION);
        }
        JSONArray actions = authorization.getJSONArray(resource ? "actions" : "targetless_actions");
        Set<String> allowedActions = resource ? MEMBERSHIP_RESOURCE_ACTIONS : MEMBERSHIP_TARGETLESS_ACTIONS;
        Set<String> seen = new HashSet<>();
        for (int index = 0; index < actions.length(); index++) {
            if (!(actions.get(index) instanceof String name) || !allowedActions.contains(name) || !seen.add(name)) {
                throw new JSONException("Invalid Android membership authorization action");
            }
        }
        return JSObject.fromJSONObject(response);
    }

    private static void validateScopeCoverage(JSONObject coverage, Set<String> requiredKeys) throws JSONException {
        if (coverage.length() != requiredKeys.size()) {
            throw new JSONException("Invalid Android membership authorization coverage");
        }
        for (String key : requiredKeys) {
            Object value = coverage.opt(key);
            if (!("none".equals(value) || "scoped".equals(value) || "tenant".equals(value))) {
                throw new JSONException("Invalid Android membership authorization coverage");
            }
        }
    }

    private static long membershipTimestamp(Object value) throws JSONException {
        if (!(value instanceof String timestamp)
            || !timestamp.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z")) {
            throw new JSONException("Invalid Android membership authorization timestamp");
        }
        var time = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssX", Locale.ROOT);
        time.setLenient(false);
        var position = new ParsePosition(0);
        Date parsed = time.parse(timestamp, position);
        if (parsed == null || position.getIndex() != timestamp.length()) {
            throw new JSONException("Invalid Android membership authorization timestamp");
        }
        return parsed.getTime();
    }

    static String membershipUuid(Object value) throws JSONException {
        if (!(value instanceof String id)
            || !MEMBERSHIP_UUID.matcher(id).matches()) {
            throw new JSONException("Invalid Android membership identifier");
        }
        return id;
    }

    static PasskeyChallenge parsePasskeyChallengeResponse(JSONObject response)
        throws JSONException {
        JSONObject data = response.getJSONObject("data");

        return new PasskeyChallenge(
            data.getString("challenge_id"),
            data.getJSONObject("public_key")
        );
    }

    private static String normalizeChallengeId(String challengeId) throws NativeAuthHttpException {
        if (challengeId == null || challengeId.trim().isEmpty()) {
            throw new NativeAuthHttpException("Android auth bridge requires a passkey challenge id", 0);
        }

        return challengeId.trim();
    }

    static byte[] readResponseBodyBytes(
        InputStream inputStream,
        int maximumBytes,
        int responseErrorStatusCode
    )
        throws IOException, NativeAuthHttpException {
        if (inputStream == null) {
            return new byte[0];
        }

        try (ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int bytesRead;

            while ((bytesRead = inputStream.read(buffer)) != -1) {
                if (bytesRead > maximumBytes - outputStream.size()) {
                    throw new NativeAuthHttpException(
                        "Android auth bridge response exceeds the allowed size",
                        responseErrorStatusCode
                    );
                }
                outputStream.write(buffer, 0, bytesRead);
            }

            return outputStream.toByteArray();
        }
    }

    static void validateRequestBodyBase64(String requestBodyBase64) throws NativeAuthHttpException {
        if (requestBodyBase64 == null || requestBodyBase64.isEmpty()) {
            return;
        }

        if (requestBodyBase64.length() > MAX_REQUEST_BODY_BASE64_CHARACTERS) {
            throw new NativeAuthHttpException("Android auth bridge request exceeds the allowed size", 0);
        }
        if (!REQUEST_BODY_BASE64_PATTERN.matcher(requestBodyBase64).matches()) {
            throw new NativeAuthHttpException("Android auth bridge received an invalid Base64 request body", 0);
        }
    }

    static void rejectAuthenticatedRedirect(int statusCode) throws NativeAuthHttpException {
        if (statusCode == HttpURLConnection.HTTP_MOVED_PERM
            || statusCode == HttpURLConnection.HTTP_MOVED_TEMP
            || statusCode == HttpURLConnection.HTTP_SEE_OTHER
            || statusCode == 307
            || statusCode == 308) {
            throw new NativeAuthHttpException(
                "Android auth bridge does not follow authenticated redirects",
                statusCode
            );
        }
    }

    private static void validateResponseContentType(
        NativeAuthRequestPolicy.ResponseKind responseKind,
        int statusCode,
        int responseBodyLength,
        String contentType
    ) throws NativeAuthHttpException {
        if (responseBodyLength == 0) {
            return;
        }

        String mediaType = contentType == null
            ? ""
            : contentType.split(";", 2)[0].trim().toLowerCase(Locale.US);
        boolean json = "application/json".equals(mediaType) || mediaType.endsWith("+json");

        if (statusCode >= 400) {
            if (!json) {
                throw new NativeAuthHttpException(
                    "Android auth bridge received an unsupported error response content type",
                    statusCode
                );
            }
            return;
        }

        if (responseKind == NativeAuthRequestPolicy.ResponseKind.JSON && !json) {
            throw new NativeAuthHttpException(
                "Android auth bridge received an unsupported JSON response content type",
                0
            );
        }
    }

    static byte[] decodeRequestBody(String requestBodyBase64) throws NativeAuthHttpException {
        if (requestBodyBase64 == null || requestBodyBase64.isEmpty()) {
            return null;
        }

        validateRequestBodyBase64(requestBodyBase64);

        try {
            return Base64.decode(requestBodyBase64, Base64.NO_WRAP);
        } catch (IllegalArgumentException exception) {
            throw new NativeAuthHttpException("Android auth bridge received an invalid Base64 request body", 0);
        }
    }

    static int decodedRequestBodyLength(String requestBodyBase64) throws NativeAuthHttpException {
        if (requestBodyBase64 == null || requestBodyBase64.isEmpty()) {
            return 0;
        }
        validateRequestBodyBase64(requestBodyBase64);
        int padding = requestBodyBase64.endsWith("==")
            ? 2
            : requestBodyBase64.endsWith("=") ? 1 : 0;
        return (requestBodyBase64.length() / 4) * 3 - padding;
    }

    static final class CancellationSignal {
        private String reasonCode;
        private HttpURLConnection connection;
        private InputStream inputStream;
        private OutputStream outputStream;

        synchronized void registerConnection(HttpURLConnection value) {
            if (isCancelled()) {
                value.disconnect();
                return;
            }
            connection = value;
        }

        synchronized void clearConnection(HttpURLConnection value) {
            if (connection == value) {
                connection = null;
            }
        }

        synchronized void registerInputStream(InputStream value) throws IOException {
            if (isCancelled()) {
                value.close();
                throw cancelledException();
            }
            inputStream = value;
        }

        synchronized void clearInputStream(InputStream value) {
            if (inputStream == value) {
                inputStream = null;
            }
        }

        synchronized void registerOutputStream(OutputStream value) throws IOException {
            if (isCancelled()) {
                value.close();
                throw cancelledException();
            }
            outputStream = value;
        }

        synchronized void clearOutputStream(OutputStream value) {
            if (outputStream == value) {
                outputStream = null;
            }
        }

        synchronized void throwIfCancelled() throws InterruptedIOException {
            if (isCancelled()) {
                throw cancelledException();
            }
        }

        synchronized boolean isCancelled() {
            return reasonCode != null;
        }

        synchronized void cancel() {
            cancel("REQUEST_CANCELLED");
        }

        synchronized void cancelForTimeout() {
            cancel("REQUEST_TIMEOUT");
        }

        private void cancel(String reason) {
            if (reasonCode != null) {
                return;
            }
            reasonCode = reason;
            closeQuietly(outputStream);
            closeQuietly(inputStream);
            if (connection != null) {
                connection.disconnect();
            }
            outputStream = null;
            inputStream = null;
            connection = null;
        }

        private NativeAuthCancelledException cancelledException() {
            return new NativeAuthCancelledException(reasonCode, null);
        }

        private NativeAuthCancelledException cancelledException(
            IOException cause,
            int responseStatusCode
        ) {
            return new NativeAuthCancelledException(
                reasonCode,
                cause,
                responseStatusCode
            );
        }

        private static void closeQuietly(Closeable closeable) {
            if (closeable == null) {
                return;
            }
            try {
                closeable.close();
            } catch (IOException ignored) {
                // The connection is disconnected below as the final cancellation mechanism.
            }
        }
    }

    static final class NativeAuthCancelledException extends InterruptedIOException {
        private final String reasonCode;
        private final int responseStatusCode;

        NativeAuthCancelledException(String reasonCode, IOException cause) {
            this(reasonCode, cause, 0);
        }

        NativeAuthCancelledException(
            String reasonCode,
            IOException cause,
            int responseStatusCode
        ) {
            super(
                "REQUEST_TIMEOUT".equals(reasonCode)
                    ? "Android authenticated request exceeded its lifetime limit"
                    : "Android authenticated request was cancelled"
            );
            this.reasonCode = reasonCode;
            this.responseStatusCode = responseStatusCode;
            if (cause != null) {
                initCause(cause);
            }
        }

        String getReasonCode() {
            return reasonCode;
        }

        int getResponseStatusCode() {
            return responseStatusCode;
        }
    }

    static String buildDeviceName(String manufacturerValue, String modelValue) {
        String manufacturer = manufacturerValue == null ? "" : manufacturerValue.trim();
        String model = modelValue == null ? "" : modelValue.trim();
        String combined = (manufacturer + " " + model).trim();

        return combined.isEmpty() ? "android-device" : combined;
    }

    static final class LoginResponse {
        private final String token;
        private final JSObject user;

        LoginResponse(String token, JSObject user) {
            this.token = token;
            this.user = user;
        }

        String getToken() {
            return token;
        }

        JSObject getUser() {
            return user;
        }
    }

    interface ConnectionFactory {
        HttpURLConnection open(URL url) throws IOException;
    }

    static final class PasskeyChallenge {
        private final String challengeId;
        private final JSONObject publicKey;

        PasskeyChallenge(String challengeId, JSONObject publicKey) {
            this.challengeId = challengeId;
            this.publicKey = publicKey;
        }

        String getChallengeId() {
            return challengeId;
        }

        JSONObject getPublicKey() {
            return publicKey;
        }
    }

    static final class RequestResponse {
        private final int statusCode;
        private final byte[] responseBody;
        private final String contentType;
        private final String etag;
        private final String adoptionRevision;

        RequestResponse(int statusCode, byte[] responseBody, String contentType, String etag, String adoptionRevision) {
            this.statusCode = statusCode;
            this.responseBody = responseBody;
            this.contentType = contentType;
            this.etag = etag;
            this.adoptionRevision = adoptionRevision;
        }

        String getAdoptionRevision() { return adoptionRevision; }

        String getEtag() { return etag; }

        int getStatusCode() { return statusCode; }

        String getResponseBodyAsString() { return new String(responseBody, StandardCharsets.UTF_8); }

        String getResponseBodyBase64() {
            return responseBody.length == 0 ? "" : Base64.encodeToString(responseBody, Base64.NO_WRAP);
        }

        String getContentType() { return contentType; }
    }
}
