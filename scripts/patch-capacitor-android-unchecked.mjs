#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 SecPal Contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

import { readFileSync, writeFileSync } from "node:fs";
import { resolve } from "node:path";
import { fileURLToPath } from "node:url";

const replacements = [
  [
    "new CopyOnWriteArrayList(listeners)",
    "new CopyOnWriteArrayList<>(listeners)",
  ],
  [
    "private ActivityResultLauncher permissionLauncher;",
    "private ActivityResultLauncher<String[]> permissionLauncher;",
  ],
  [
    "private ActivityResultLauncher activityLauncher;",
    "private ActivityResultLauncher<Intent> activityLauncher;",
  ],
];

const insecureMessageHandler = `        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) && !bridge.getConfig().isUsingLegacyBridge()) {
            WebViewCompat.WebMessageListener capListener = (view, message, sourceOrigin, isMainFrame, replyProxy) -> {
                if (isMainFrame) {
                    postMessage(message.getData());
                    javaScriptReplyProxy = replyProxy;
                } else {
                    Logger.warn("Plugin execution is allowed in Main Frame only");
                }
            };
            try {
                WebViewCompat.addWebMessageListener(webView, "androidBridge", bridge.getAllowedOriginRules(), capListener);
            } catch (Exception ex) {
                webView.addJavascriptInterface(this, "androidBridge");
            }
        } else {
            webView.addJavascriptInterface(this, "androidBridge");
        }`;

const previousFailClosedMessageHandler = `        if (bridge.getConfig().isUsingLegacyBridge()) {
            throw new IllegalStateException("Origin-aware WebView bridge is unavailable");
        }
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            throw new IllegalStateException("Origin-aware WebView bridge is unavailable");
        }

        WebViewCompat.WebMessageListener capListener = (view, message, sourceOrigin, isMainFrame, replyProxy) -> {
            if (isMainFrame) {
                postMessage(message.getData());
                javaScriptReplyProxy = replyProxy;
            } else {
                Logger.warn("Plugin execution is allowed in Main Frame only");
            }
        };
        try {
            WebViewCompat.addWebMessageListener(webView, "androidBridge", bridge.getAllowedOriginRules(), capListener);
        } catch (Exception ex) {
            throw new IllegalStateException("Origin-aware WebView bridge installation failed", ex);
        }`;

const replyAfterDispatchFailClosedMessageHandler = `        if (bridge.getConfig().isUsingLegacyBridge()) {
            throw new IllegalStateException("Origin-aware WebView bridge is unavailable");
        }
        final boolean webMessageListenerSupported;
        try {
            webMessageListenerSupported = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER);
        } catch (RuntimeException exception) {
            throw new IllegalStateException("Origin-aware WebView bridge is unavailable", exception);
        }
        if (!webMessageListenerSupported) {
            throw new IllegalStateException("Origin-aware WebView bridge is unavailable");
        }

        WebViewCompat.WebMessageListener capListener = (view, message, sourceOrigin, isMainFrame, replyProxy) -> {
            if (isMainFrame) {
                postMessage(message.getData());
                javaScriptReplyProxy = replyProxy;
            } else {
                Logger.warn("Plugin execution is allowed in Main Frame only");
            }
        };
        try {
            WebViewCompat.addWebMessageListener(webView, "androidBridge", bridge.getAllowedOriginRules(), capListener);
        } catch (Exception ex) {
            throw new IllegalStateException("Origin-aware WebView bridge installation failed", ex);
        }`;

const failClosedMessageHandler = `        if (bridge.getConfig().isUsingLegacyBridge()) {
            throw new IllegalStateException("Origin-aware WebView bridge is unavailable");
        }
        final boolean webMessageListenerSupported;
        try {
            webMessageListenerSupported = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER);
        } catch (RuntimeException exception) {
            throw new IllegalStateException("Origin-aware WebView bridge is unavailable", exception);
        }
        if (!webMessageListenerSupported) {
            throw new IllegalStateException("Origin-aware WebView bridge is unavailable");
        }

        WebViewCompat.WebMessageListener capListener = (view, message, sourceOrigin, isMainFrame, replyProxy) -> {
            if (isMainFrame) {
                javaScriptReplyProxy = replyProxy;
                postMessage(message.getData());
            } else {
                Logger.warn("Plugin execution is allowed in Main Frame only");
            }
        };
        try {
            WebViewCompat.addWebMessageListener(webView, "androidBridge", bridge.getAllowedOriginRules(), capListener);
        } catch (Exception ex) {
            throw new IllegalStateException("Origin-aware WebView bridge installation failed", ex);
        }`;

const upstreamResponseDispatch = `                if (bridge.getConfig().isUsingLegacyBridge()) {
                    legacySendResponseMessage(data);
                } else if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) && javaScriptReplyProxy != null) {
                    javaScriptReplyProxy.postMessage(data.toString());
                } else {
                    legacySendResponseMessage(data);
                }`;
const upstreamLegacyResponse = `    private void legacySendResponseMessage(PluginResult data) {
        final String runScript = "window.Capacitor.fromNative(" + data.toString() + ")";
        final WebView webView = this.webView;
        webView.post(() -> webView.evaluateJavascript(runScript, null));
    }

`;
const replyProxyResponseDispatch = `                final JavaScriptReplyProxy replyProxy = javaScriptReplyProxy;
                if (replyProxy != null) {
                    replyProxy.postMessage(data.toString());
                } else {
                    Logger.warn("Origin-aware WebView reply proxy is unavailable");
                }`;

const messageHandlerConstruction =
  "        this.msgHandler = new MessageHandler(this, webView, pluginManager);";
const failClosedMessageHandlerConstruction = `        try {
            this.msgHandler = new MessageHandler(this, webView, pluginManager);
        } catch (RuntimeException exception) {
            handlerThread.quitSafely();
            throw exception;
        }`;

const upstreamCorePluginRegistration = `        this.registerPlugin(com.getcapacitor.plugin.CapacitorCookies.class);
        this.registerPlugin(com.getcapacitor.plugin.WebView.class);
        this.registerPlugin(com.getcapacitor.plugin.CapacitorHttp.class);
        this.registerPlugin(com.getcapacitor.plugin.SystemBars.class);`;
const retainedSystemBarsRegistration =
  "        this.registerPlugin(com.getcapacitor.plugin.SystemBars.class);";
const hardenedCorePluginRegistration = `        // SecPal: retain SystemBars for native lifecycle behavior only.
${retainedSystemBarsRegistration}`;
const forbiddenCorePluginClasses = [
  "CapacitorCookies",
  "WebView",
  "CapacitorHttp",
];
const upstreamSystemBarsDispatch = `    public void callPluginMethod(String pluginId, final String methodName, final PluginCall call) {
        try {
            final PluginHandle plugin = this.getPlugin(pluginId);`;
const hardenedSystemBarsDispatch = `    public void callPluginMethod(String pluginId, final String methodName, final PluginCall call) {
        if ("SystemBars".equals(pluginId)) {
            Logger.error("unable to find plugin : " + pluginId);
            call.errorCallback("unable to find plugin : " + pluginId);
            return;
        }

        try {
            final PluginHandle plugin = this.getPlugin(pluginId);`;
const upstreamPluginExport = `        for (PluginHandle plugin : plugins) {
            lines.add(`;
const hardenedPluginExport = `        for (PluginHandle plugin : plugins) {
            if (plugin.getId().equals("SystemBars")) {
                continue;
            }

            lines.add(`;
const systemBarsPluginMethods = ["hide", "setAnimation", "setStyle", "show"];
const upstreamCapacitorHttpInterceptor = (
  guard,
  comment = ""
) => `        if (null != loadingUrl.getPath() && loadingUrl.getPath().startsWith(Bridge.CAPACITOR_HTTP_INTERCEPTOR_START)) {
${comment}            boolean httpEnabled = bridge.getConfig().getPluginConfiguration("CapacitorHttp").getBoolean("enabled", false);
            if (${guard}) {
                return null;
            }
            Logger.debug("Handling CapacitorHttp request: " + loadingUrl);
            try {
                return handleCapacitorHttpRequest(request);
            } catch (Exception e) {
                Logger.error(e.getLocalizedMessage());
                return null;
            }
        }`;
const upstreamProxyRouteGuard = `        if (Bridge.isInternalProxyPath(loadingUrl.getPath()) && !isProxyRequestAllowed(request)) {
            // Internal proxy routes are only for sub-resources requested at the app's own origin.
            Logger.warn("Blocked request to internal proxy route: " + loadingUrl);
            return buildBlockedResponse();
        }`;
const hardenedCapacitorHttpInterceptor = `        if (null != loadingUrl.getPath() && loadingUrl.getPath().startsWith(Bridge.CAPACITOR_HTTP_INTERCEPTOR_START)) {
            Logger.warn("Blocked direct Capacitor native HTTP interceptor request");
            return new WebResourceResponse(
                "text/plain",
                "UTF-8",
                403,
                "Forbidden",
                java.util.Collections.emptyMap(),
                new java.io.ByteArrayInputStream(new byte[0])
            );
        }`;
const pluginDispatchEntryPointPattern = /\bvoid\s+callPluginMethod\s*\(/g;
const javaAnnotationPattern = String.raw`@[A-Za-z_$][A-Za-z0-9_$.]*(?:\s*\([^\r\n)]*\))?`;
const pluginExportLoopPattern = new RegExp(
  String.raw`\bfor\s*\(\s*(?:(?:${javaAnnotationPattern}|final)\s+)*(?:com\.getcapacitor\.)?PluginHandle\s+[A-Za-z_$][A-Za-z0-9_$]*\s*:`,
  "g"
);
const systemBarsRegistrationPattern =
  /\bregisterPlugin\s*\(\s*(?:com\.getcapacitor\.plugin\.)?SystemBars\s*\.\s*class\b/g;
const anyPluginMethodAnnotationPattern =
  /@(?:[A-Za-z_$][A-Za-z0-9_$]*\.)*PluginMethod\b/;

function stripJavaComments(source) {
  let result = "";
  let state = "code";

  for (let index = 0; index < source.length; index += 1) {
    const current = source[index];
    const next = source[index + 1];
    const following = source[index + 2];

    if (state === "line-comment") {
      if (current === "\n" || current === "\r") {
        result += current;
        state = "code";
      }
      continue;
    }

    if (state === "block-comment") {
      if (current === "*" && next === "/") {
        index += 1;
        state = "code";
      } else if (current === "\n" || current === "\r") {
        result += current;
      }
      continue;
    }

    if (state === "text-block") {
      if (current === '"' && next === '"' && following === '"') {
        index += 2;
        state = "code";
      } else if (current === "\n" || current === "\r") {
        result += current;
      }
      continue;
    }

    if (state === "string" || state === "character") {
      result += current;
      if (current === "\\") {
        if (next !== undefined) {
          result += next;
          index += 1;
        }
      } else if (
        (state === "string" && current === '"') ||
        (state === "character" && current === "'")
      ) {
        state = "code";
      }
      continue;
    }

    if (current === "/" && next === "/") {
      index += 1;
      state = "line-comment";
    } else if (current === "/" && next === "*") {
      index += 1;
      state = "block-comment";
    } else if (current === '"' && next === '"' && following === '"') {
      index += 2;
      state = "text-block";
    } else {
      result += current;
      if (current === '"') {
        state = "string";
      } else if (current === "'") {
        state = "character";
      }
    }
  }

  return result;
}

function countMatches(source, pattern) {
  return Array.from(source.matchAll(pattern)).length;
}

function removeJavascriptInterfaceAnnotations(source) {
  return source
    .replace("import android.webkit.JavascriptInterface;\n", "")
    .replace(/^[ \t]*@JavascriptInterface[ \t]*\r?\n/gm, "");
}

function containsForbiddenCorePluginRegistration(source) {
  const sourceWithoutComments = stripJavaComments(source);

  return forbiddenCorePluginClasses.some((className) => {
    const qualifiedClassName = `(?:com\\s*\\.\\s*getcapacitor\\s*\\.\\s*plugin\\s*\\.\\s*)?${className}`;

    return [
      new RegExp(`\\b${qualifiedClassName}\\s*\\.\\s*class\\b`),
      new RegExp(`\\bnew\\s+${qualifiedClassName}\\s*\\(`),
      new RegExp(`\\b${qualifiedClassName}\\s*::\\s*new\\b`),
    ].some((pattern) => pattern.test(sourceWithoutComments));
  });
}

function hasPreviousHardenedCorePluginRegistration(source) {
  const sourceWithoutComments = stripJavaComments(source);

  return (
    sourceWithoutComments.includes(retainedSystemBarsRegistration) &&
    countMatches(sourceWithoutComments, systemBarsRegistrationPattern) === 1 &&
    sourceWithoutComments.includes(failClosedMessageHandlerConstruction) &&
    sourceWithoutComments.includes(hardenedSystemBarsDispatch)
  );
}

export function patchCapacitorMessageHandlerSource(source) {
  let patchedSource;

  if (source.includes(insecureMessageHandler)) {
    patchedSource = source.replace(
      insecureMessageHandler,
      failClosedMessageHandler
    );
  } else if (source.includes(previousFailClosedMessageHandler)) {
    patchedSource = source.replace(
      previousFailClosedMessageHandler,
      failClosedMessageHandler
    );
  } else if (source.includes(replyAfterDispatchFailClosedMessageHandler)) {
    patchedSource = source.replace(
      replyAfterDispatchFailClosedMessageHandler,
      failClosedMessageHandler
    );
  } else if (source.includes(failClosedMessageHandler)) {
    patchedSource = source;
  } else {
    throw new Error(
      "Expected Capacitor WebView message-handler source pattern was not found"
    );
  }

  if (
    patchedSource.includes(upstreamResponseDispatch) &&
    patchedSource.includes(upstreamLegacyResponse)
  ) {
    patchedSource = patchedSource
      .replace(upstreamResponseDispatch, replyProxyResponseDispatch)
      .replace(upstreamLegacyResponse, "")
      .replace("    private WebView webView;\n", "")
      .replace("        this.webView = webView;\n", "");
  }
  const replySource = stripJavaComments(patchedSource);
  if (
    !replySource.includes(replyProxyResponseDispatch) ||
    /\b(?:legacySendResponseMessage|evaluateJavascript)\s*\(/.test(replySource)
  ) {
    throw new Error(
      "Expected Capacitor WebView reply dispatch source pattern was not found"
    );
  }

  return removeJavascriptInterfaceAnnotations(patchedSource);
}

export function patchCapacitorBridgeCleanupSource(source) {
  if (source.includes(failClosedMessageHandlerConstruction)) {
    return source;
  }
  if (!source.includes(messageHandlerConstruction)) {
    throw new Error(
      "Expected Capacitor bridge message-handler construction pattern was not found"
    );
  }

  return source.replace(
    messageHandlerConstruction,
    failClosedMessageHandlerConstruction
  );
}

export function patchCapacitorCorePluginRegistrationSource(source) {
  const sourceWithoutComments = stripJavaComments(source);
  let patchedSource;

  if (sourceWithoutComments.includes(upstreamCorePluginRegistration)) {
    patchedSource = source.replace(
      upstreamCorePluginRegistration,
      hardenedCorePluginRegistration
    );
    if (patchedSource === source) {
      throw new Error(
        "Expected Capacitor core plugin registration pattern was not found"
      );
    }
  } else if (containsForbiddenCorePluginRegistration(source)) {
    throw new Error("Forbidden Capacitor core plugin registration remains");
  } else if (
    source.includes(hardenedCorePluginRegistration) &&
    countMatches(sourceWithoutComments, systemBarsRegistrationPattern) === 1
  ) {
    patchedSource = source;
  } else if (hasPreviousHardenedCorePluginRegistration(source)) {
    patchedSource = source.replace(
      retainedSystemBarsRegistration,
      hardenedCorePluginRegistration
    );
  } else {
    throw new Error(
      "Expected Capacitor core plugin registration pattern was not found"
    );
  }

  if (containsForbiddenCorePluginRegistration(patchedSource)) {
    throw new Error("Forbidden Capacitor core plugin registration remains");
  }

  return patchedSource;
}

export function patchCapacitorSystemBarsDispatchSource(source) {
  const sourceWithoutComments = stripJavaComments(source);

  if (
    countMatches(sourceWithoutComments, pluginDispatchEntryPointPattern) > 1
  ) {
    throw new Error(
      "Expected exactly one Capacitor plugin dispatch entry point"
    );
  }

  if (sourceWithoutComments.includes(hardenedSystemBarsDispatch)) {
    if (source.includes(hardenedSystemBarsDispatch)) {
      return source;
    }
    throw new Error(
      "Expected Capacitor SystemBars bridge dispatch pattern was not found"
    );
  }
  if (!sourceWithoutComments.includes(upstreamSystemBarsDispatch)) {
    throw new Error(
      "Expected Capacitor SystemBars bridge dispatch pattern was not found"
    );
  }

  const patchedSource = source.replace(
    upstreamSystemBarsDispatch,
    hardenedSystemBarsDispatch
  );
  if (patchedSource === source) {
    throw new Error(
      "Expected Capacitor SystemBars bridge dispatch pattern was not found"
    );
  }

  return patchedSource;
}

export function patchCapacitorPluginExportSource(source) {
  const sourceWithoutComments = stripJavaComments(source);

  if (countMatches(sourceWithoutComments, pluginExportLoopPattern) > 1) {
    throw new Error("Expected exactly one Capacitor plugin export loop");
  }

  if (sourceWithoutComments.includes(hardenedPluginExport)) {
    if (source.includes(hardenedPluginExport)) {
      return source;
    }
    throw new Error(
      "Expected Capacitor SystemBars plugin export pattern was not found"
    );
  }
  if (!sourceWithoutComments.includes(upstreamPluginExport)) {
    throw new Error(
      "Expected Capacitor SystemBars plugin export pattern was not found"
    );
  }

  const patchedSource = source.replace(
    upstreamPluginExport,
    hardenedPluginExport
  );
  if (patchedSource === source) {
    throw new Error(
      "Expected Capacitor SystemBars plugin export pattern was not found"
    );
  }

  return patchedSource;
}

export function patchCapacitorHttpInterceptorSource(source) {
  const sourceWithoutComments = stripJavaComments(source);

  if (sourceWithoutComments.includes(hardenedCapacitorHttpInterceptor)) {
    if (
      source.includes(hardenedCapacitorHttpInterceptor) &&
      !sourceWithoutComments.includes("handleCapacitorHttpRequest(request)")
    ) {
      return source;
    }
    throw new Error(
      "Expected Capacitor native HTTP interceptor pattern was not found"
    );
  }
  // Keep the shared file/content protection in 8.6.3. Reject HTTP first so
  // the request cannot fall through to the WebView or log its target URL.
  const newerInterceptor = `${upstreamProxyRouteGuard}

${upstreamCapacitorHttpInterceptor("!httpEnabled")}`;
  const olderInterceptor = upstreamCapacitorHttpInterceptor(
    "!httpEnabled || isDocumentRequest(request)",
    "            // Only fetch/XHR should reach the proxy; a document would run remote content at the app origin.\n"
  );
  const patchedSource = sourceWithoutComments.includes(
    stripJavaComments(newerInterceptor)
  )
    ? source.replace(
        newerInterceptor,
        `${hardenedCapacitorHttpInterceptor}

${upstreamProxyRouteGuard}`
      )
    : sourceWithoutComments.includes(stripJavaComments(olderInterceptor))
      ? source.replace(olderInterceptor, hardenedCapacitorHttpInterceptor)
      : source;

  if (
    patchedSource === source ||
    stripJavaComments(patchedSource).includes(
      "handleCapacitorHttpRequest(request)"
    )
  ) {
    throw new Error(
      "Expected Capacitor native HTTP interceptor pattern was not found"
    );
  }

  return patchedSource;
}

export function patchCapacitorLegacyInterfaceSource(source, interfaceName) {
  const expectedClassNames = {
    CapacitorCookiesAndroidInterface: "CapacitorCookies",
    CapacitorHttpAndroidInterface: "CapacitorHttp",
    CapacitorSystemBarsAndroidInterface: "SystemBars",
  };
  const expectedClassName = expectedClassNames[interfaceName];
  const registration = source
    .split("\n")
    .find(
      (line) =>
        line.includes("addJavascriptInterface(this") &&
        line.includes(`"${interfaceName}"`)
    );

  let patchedSource;

  if (registration) {
    patchedSource = removeJavascriptInterfaceAnnotations(
      source.replace(`${registration}\n`, "")
    );
  } else if (
    !source.includes(interfaceName) &&
    !source.includes("@JavascriptInterface") &&
    expectedClassName &&
    source.includes(`class ${expectedClassName}`)
  ) {
    patchedSource = source;
  } else {
    throw new Error(
      `Expected Capacitor legacy interface source pattern was not found for ${interfaceName}`
    );
  }

  return patchedSource;
}

export function patchSystemBarsCallableSurfaceSource(source) {
  const pluginMethodPattern =
    /^[ \t]*@PluginMethod(?:\([^)]*\))?[ \t]*\r?\n[ \t]*public void ([A-Za-z0-9_]+)\(/gm;
  const annotatedMethods = Array.from(
    source.matchAll(pluginMethodPattern),
    (match) => match[1]
  ).sort();
  const hasExpectedPublicMethods = systemBarsPluginMethods.every((method) =>
    source.includes(`public void ${method}(`)
  );

  if (annotatedMethods.length === 0) {
    if (
      hasExpectedPublicMethods &&
      !source.includes("import com.getcapacitor.PluginMethod;") &&
      !anyPluginMethodAnnotationPattern.test(source)
    ) {
      return source;
    }

    throw new Error(
      "Expected Capacitor SystemBars plugin methods were not found"
    );
  }

  if (
    annotatedMethods.length !== systemBarsPluginMethods.length ||
    annotatedMethods.some(
      (method, index) => method !== systemBarsPluginMethods[index]
    )
  ) {
    throw new Error(
      "Expected Capacitor SystemBars plugin methods were not found"
    );
  }

  const patchedSource = source
    .replace("import com.getcapacitor.PluginMethod;\n", "")
    .replace(pluginMethodPattern, (match) =>
      match.replace(/^[ \t]*@PluginMethod(?:\([^)]*\))?[ \t]*\r?\n/, "")
    );

  if (anyPluginMethodAnnotationPattern.test(patchedSource)) {
    throw new Error(
      "Expected Capacitor SystemBars plugin methods were not found"
    );
  }

  return patchedSource;
}

export function patchCapacitorAndroidSource(
  source,
  expectedReplacements = replacements
) {
  let patchedSource = source;

  for (const [unpatched, patched] of expectedReplacements) {
    if (patchedSource.includes(unpatched)) {
      patchedSource = patchedSource.replaceAll(unpatched, patched);
    } else if (patchedSource.includes(patched)) {
      continue;
    } else {
      throw new Error(
        "Expected Capacitor unchecked Java source pattern was not found"
      );
    }
  }

  return patchedSource;
}

export function patchCapacitorAndroidSources(repoRoot) {
  const sourceFiles = [
    {
      sourcePath:
        "node_modules/@capacitor/android/capacitor/src/main/java/com/getcapacitor/Plugin.java",
      patch: (source) =>
        patchCapacitorAndroidSource(source, replacements.slice(0, 1)),
    },
    {
      sourcePath:
        "node_modules/@capacitor/android/capacitor/src/main/java/com/getcapacitor/BridgeWebChromeClient.java",
      patch: (source) =>
        patchCapacitorAndroidSource(source, replacements.slice(1)),
    },
    {
      sourcePath:
        "node_modules/@capacitor/android/capacitor/src/main/java/com/getcapacitor/Bridge.java",
      patch: (source) =>
        patchCapacitorCorePluginRegistrationSource(
          patchCapacitorSystemBarsDispatchSource(
            patchCapacitorBridgeCleanupSource(source)
          )
        ),
    },
    {
      sourcePath:
        "node_modules/@capacitor/android/capacitor/src/main/java/com/getcapacitor/JSExport.java",
      patch: patchCapacitorPluginExportSource,
    },
    {
      sourcePath:
        "node_modules/@capacitor/android/capacitor/src/main/java/com/getcapacitor/WebViewLocalServer.java",
      patch: patchCapacitorHttpInterceptorSource,
    },
    {
      sourcePath:
        "node_modules/@capacitor/android/capacitor/src/main/java/com/getcapacitor/MessageHandler.java",
      patch: patchCapacitorMessageHandlerSource,
    },
    ...[
      ["CapacitorCookies.java", "CapacitorCookiesAndroidInterface"],
      ["CapacitorHttp.java", "CapacitorHttpAndroidInterface"],
      ["SystemBars.java", "CapacitorSystemBarsAndroidInterface"],
    ].map(([fileName, interfaceName]) => ({
      sourcePath: `node_modules/@capacitor/android/capacitor/src/main/java/com/getcapacitor/plugin/${fileName}`,
      patch: (source) => {
        const patchedSource = patchCapacitorLegacyInterfaceSource(
          source,
          interfaceName
        );

        return interfaceName === "CapacitorSystemBarsAndroidInterface"
          ? patchSystemBarsCallableSurfaceSource(patchedSource)
          : patchedSource;
      },
    })),
  ];

  const patchedFiles = sourceFiles.map(({ sourcePath, patch }) => {
    const absolutePath = resolve(repoRoot, sourcePath);
    const source = readFileSync(absolutePath, "utf8");
    const patchedSource = patch(source);

    return { absolutePath, source, patchedSource };
  });

  for (const { absolutePath, source, patchedSource } of patchedFiles) {
    if (patchedSource !== source) {
      writeFileSync(absolutePath, patchedSource, "utf8");
    }
  }
}

if (import.meta.url === `file://${process.argv[1]}`) {
  const repoRoot = resolve(fileURLToPath(new URL("..", import.meta.url)));
  patchCapacitorAndroidSources(repoRoot);
}
