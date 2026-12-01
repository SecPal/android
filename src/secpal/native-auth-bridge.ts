/*
 * SPDX-FileCopyrightText: 2026 SecPal Contributors
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

import { registerPlugin } from "@capacitor/core";

const NATIVE_AUTH_LOGOUT_EVENT_NAME = "secpal:native-auth-logout";
const MAX_NATIVE_AUTH_REQUEST_BODY_BASE64_CHARACTERS = 16 * 1024 * 1024;

export interface NativePasskeyCredentialParameter {
  type: "public-key";
  alg: number;
}

export interface NativePasskeyCredentialDescriptor {
  type: "public-key";
  id: string;
  transports?: string[];
}

export interface NativePasskeyRegistrationPublicKeyOptions {
  challenge: string;
  rp: { id: string; name: string };
  user: { id: string; name: string; display_name: string };
  pub_key_cred_params: NativePasskeyCredentialParameter[];
  timeout?: number;
  exclude_credentials?: NativePasskeyCredentialDescriptor[];
  authenticator_selection?: {
    authenticator_attachment?: "cross-platform" | "platform";
    resident_key?: "discouraged" | "preferred" | "required";
    require_resident_key?: boolean;
    user_verification?: "discouraged" | "preferred" | "required";
  };
  attestation?: "direct" | "enterprise" | "indirect" | "none" | string;
}

export interface NativePasskeyRegistrationCredential {
  id: string;
  raw_id: string;
  type: "public-key";
  response: {
    client_data_json: string;
    attestation_object: string;
    transports?: string[];
  };
  client_extension_results?: Record<string, unknown>;
}

export interface NativePasskeyCapabilities {
  passkeysAvailable: boolean;
  reason?: string;
}

export interface AuthCredentials {
  email: string;
  password: string;
}

export interface AndroidPushRegistrationDisabledError {
  apiOrigin: string | null;
  code: string;
  message: string;
  retryable: false;
}

export interface AndroidPushRegistrationState {
  disabledError: AndroidPushRegistrationDisabledError | null;
}

export interface NativeMembershipContext {
  preference: "ask" | "resume_last";
  memberships: {
    membership_id: string;
    tenant_name: string;
    status: "active" | "planned";
    selected: boolean;
    employee_id?: string;
  }[];
}

type MembershipCoverage = "none" | "scoped" | "tenant";
type MembershipResourceKind = "customer" | "site" | "employee";
interface MembershipAuthorizationContext {
  membership_id: string;
  checked_at: string;
  expires_at: string;
}

interface MembershipUiAuthorization {
  authorization: {
    context: MembershipAuthorizationContext;
    collections: Record<string, MembershipCoverage>;
    administration: Record<string, MembershipCoverage>;
    targetless_actions: string[];
  } | null;
}

interface MembershipResourceUiAuthorization {
  authorization: {
    context: MembershipAuthorizationContext;
    actions: string[];
  } | null;
}

export interface NativeAuthBridge {
  login(credentials: AuthCredentials): Promise<unknown>;
  loginWithPasskey?(): Promise<unknown>;
  getPasskeyCapabilities(): Promise<NativePasskeyCapabilities>;
  createPasskeyAttestation?(
    options: NativePasskeyRegistrationPublicKeyOptions
  ): Promise<NativePasskeyRegistrationCredential>;
  logout(): Promise<void>;
  getCurrentUser(): Promise<unknown>;
  getMembershipContext(): Promise<NativeMembershipContext>;
  selectMembership(membershipId: string): Promise<NativeMembershipContext>;
  getMembershipUiAuthorization(): Promise<MembershipUiAuthorization>;
  getMembershipResourceUiAuthorization(
    resourceKind: MembershipResourceKind,
    resourceId: string
  ): Promise<MembershipResourceUiAuthorization>;
  isNetworkAvailable(): Promise<boolean>;
  getAndroidPushRegistrationState(): Promise<AndroidPushRegistrationState>;
  request(
    request: NativeAuthenticatedRequest
  ): Promise<NativeAuthenticatedResponse>;
}

export interface NativeAuthenticatedRequest {
  method: "GET" | "POST" | "PUT" | "PATCH" | "DELETE";
  path: string;
  bodyBase64?: string;
  contentType?: string;
  accept?: string;
  ifMatch?: string;
  signal?: AbortSignal;
}

export interface NativeAuthenticatedResponse {
  status: number;
  bodyBase64?: string;
  contentType?: string;
  etag?: string;
}

interface SecPalNativeAuthPlugin {
  login(options: { email: string; password: string }): Promise<unknown>;
  loginWithPasskey?(): Promise<unknown>;
  getPasskeyCapabilities(): Promise<NativePasskeyCapabilities>;
  createPasskeyAttestation?(options: {
    publicKey: NativePasskeyRegistrationPublicKeyOptions;
  }): Promise<{ credential: NativePasskeyRegistrationCredential }>;
  logout(): Promise<void>;
  getCurrentUser(): Promise<unknown>;
  getMembershipContext(): Promise<NativeMembershipContext>;
  selectMembership(options: {
    membershipId: string;
  }): Promise<NativeMembershipContext>;
  getMembershipUiAuthorization(): Promise<MembershipUiAuthorization>;
  getMembershipResourceUiAuthorization(options: {
    resourceKind: MembershipResourceKind;
    resourceId: string;
  }): Promise<MembershipResourceUiAuthorization>;
  isNetworkAvailable(): Promise<{ available?: boolean }>;
  request(options: {
    requestId: string;
    method: string;
    path: string;
    bodyBase64?: string;
    contentType?: string;
    accept?: string;
    ifMatch?: string;
  }): Promise<NativeAuthenticatedResponse>;
  cancelRequest(options: {
    requestId: string;
  }): Promise<{ cancelled?: boolean }>;
}

const secPalNativeAuthPlugin =
  registerPlugin<SecPalNativeAuthPlugin>("SecPalNativeAuth");

let nativeRequestSequence = 0;

function createNativeRequestId(): string {
  if (typeof globalThis.crypto?.randomUUID === "function") {
    return globalThis.crypto.randomUUID();
  }
  nativeRequestSequence += 1;
  return `webview-${Date.now().toString(36)}-${nativeRequestSequence.toString(36)}`;
}

function createAbortError(): DOMException {
  return new DOMException(
    "The authenticated request was aborted.",
    "AbortError"
  );
}

function createRequestTooLargeError(): Error & { code: string } {
  return Object.assign(
    new Error("The authenticated request exceeds the allowed size."),
    { code: "NATIVE_AUTH_REQUEST_TOO_LARGE" }
  );
}

function createEmptyAndroidPushRegistrationState(): AndroidPushRegistrationState {
  return {
    disabledError: null,
  };
}

export function createNativeAuthBridge(): NativeAuthBridge {
  const bridge: NativeAuthBridge = {
    login(credentials) {
      return secPalNativeAuthPlugin.login({
        email: credentials.email,
        password: credentials.password,
      });
    },
    async logout() {
      await secPalNativeAuthPlugin.logout();
      globalThis.dispatchEvent?.(new Event(NATIVE_AUTH_LOGOUT_EVENT_NAME));
    },
    getCurrentUser() {
      return secPalNativeAuthPlugin.getCurrentUser();
    },
    getMembershipContext() {
      return secPalNativeAuthPlugin.getMembershipContext();
    },
    selectMembership(membershipId) {
      return secPalNativeAuthPlugin.selectMembership({ membershipId });
    },
    getMembershipUiAuthorization() {
      return secPalNativeAuthPlugin.getMembershipUiAuthorization();
    },
    getMembershipResourceUiAuthorization(resourceKind, resourceId) {
      return secPalNativeAuthPlugin.getMembershipResourceUiAuthorization({
        resourceKind,
        resourceId,
      });
    },
    async isNetworkAvailable() {
      const result = await secPalNativeAuthPlugin.isNetworkAvailable();

      return result.available === true;
    },
    async getAndroidPushRegistrationState() {
      return createEmptyAndroidPushRegistrationState();
    },
    getPasskeyCapabilities() {
      return secPalNativeAuthPlugin.getPasskeyCapabilities();
    },
    async request(request) {
      const requestId = createNativeRequestId();
      const signal = request.signal;
      if (signal?.aborted) {
        throw createAbortError();
      }
      if (
        typeof request.bodyBase64 === "string" &&
        request.bodyBase64.length >
          MAX_NATIVE_AUTH_REQUEST_BODY_BASE64_CHARACTERS
      ) {
        throw createRequestTooLargeError();
      }

      const cancel = () => {
        void secPalNativeAuthPlugin.cancelRequest({ requestId }).catch(() => {
          // The request may already have reached its one terminal callback.
        });
      };
      signal?.addEventListener("abort", cancel, { once: true });
      try {
        const response = await secPalNativeAuthPlugin.request({
          requestId,
          method: request.method,
          path: request.path,
          bodyBase64: request.bodyBase64,
          contentType: request.contentType,
          accept: request.accept,
          ...(request.ifMatch !== undefined
            ? { ifMatch: request.ifMatch }
            : {}),
        });
        if (signal?.aborted) {
          throw createAbortError();
        }
        return response;
      } catch (error) {
        if (signal?.aborted) {
          throw createAbortError();
        }
        throw error;
      } finally {
        signal?.removeEventListener("abort", cancel);
      }
    },
  };

  if (typeof secPalNativeAuthPlugin.loginWithPasskey === "function") {
    const loginWithPasskey = secPalNativeAuthPlugin.loginWithPasskey;

    bridge.loginWithPasskey = () => loginWithPasskey();
  }

  if (typeof secPalNativeAuthPlugin.createPasskeyAttestation === "function") {
    const createPasskeyAttestation =
      secPalNativeAuthPlugin.createPasskeyAttestation;

    bridge.createPasskeyAttestation = async (options) => {
      const result = await createPasskeyAttestation({ publicKey: options });

      return result.credential;
    };
  }

  return bridge;
}

export function installNativeAuthBridge(
  target: typeof globalThis = globalThis
): NativeAuthBridge {
  const bridge = createNativeAuthBridge();

  (
    target as typeof globalThis & {
      SecPalNativeAuthBridge?: NativeAuthBridge;
    }
  ).SecPalNativeAuthBridge = bridge;

  return bridge;
}
