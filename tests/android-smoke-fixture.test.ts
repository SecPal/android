/*
 * SPDX-FileCopyrightText: 2026 SecPal Contributors
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

import { spawnSync } from "node:child_process";
import {
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { afterEach, beforeEach, describe, expect, it } from "vitest";

const fixtureSource = readFileSync(
  resolve(import.meta.dirname, "../scripts/android-smoke-fixture.bash"),
  "utf8"
);
const verifySource = `
case "$1" in
  tls)
    prepare_tls_identity
    test ! -e "$state/ca.key"
    openssl verify -x509_strict -purpose sslserver -verify_ip 10.0.2.2 \\
      -CAfile "$state/ca.pem" "$state/https.pem"
    if openssl verify -x509_strict -purpose sslserver -verify_ip 127.0.0.1 \\
        -CAfile "$state/ca.pem" "$state/https.pem"; then
      exit 1
    fi
    ;;
  cors) require_browser_origin https://app.secpal.dev ;;
  bootstrap) require_android_bootstrap ;;
  *) exit 2 ;;
esac
`;

describe("disposable Android API fixture admission", () => {
  let temporary: string;
  let state: string;

  beforeEach(() => {
    temporary = mkdtempSync(join(tmpdir(), "android-smoke-fixture-"));
    state = join(temporary, "secpal-android-smoke-api");
    mkdirSync(state);
  });

  afterEach(() => rmSync(temporary, { recursive: true, force: true }));

  function run(verification: "tls" | "cors" | "bootstrap") {
    const result = spawnSync(
      "bash",
      ["--noprofile", "--norc", "-p", "-s", "--", verification],
      {
        env: {
          PATH: process.env.PATH,
          RUNNER_TEMP: temporary,
          SMOKE_STEP_FILE: join(temporary, "stage"),
        },
        input: fixtureSource + verifySource,
        encoding: "utf8",
        timeout: 5000,
      }
    );
    expect(result.error).toBeUndefined();
    return result.status;
  }

  it("generates a valid HTTPS server chain for the exact emulator address", () => {
    expect(run("tls")).toBe(0);
  });

  it("recognizes one exact origin in real HTTP header syntax", () => {
    const accepted = "access-control-allow-origin: https://app.secpal.dev\r\n";
    for (const [headers, expected] of [
      [accepted, 0],
      [accepted + accepted, 1],
      ["Access-Control-Allow-Origin: *\r\n", 1],
      ["Access-Control-Allow-Origin: https://app.secpal.dev.invalid\r\n", 1],
    ] as const) {
      writeFileSync(
        join(state, "headers"),
        `HTTP/1.1 204 No Content\r\n${headers}\r\n`
      );
      expect(run("cors")).toBe(expected);
    }
  });

  it("admits only a schema-4 Android bootstrap for this HTTPS origin", () => {
    const response = {
      client_platform: "android",
      api_base_url: "https://10.0.2.2:18443/v1",
      compatibility: { schema_version: 4 },
      features: { password_login: true },
    };
    for (const [data, expected] of [
      [response, 0],
      [{ ...response, api_base_url: "https://api.secpal.dev/v1" }, 1],
      [{ ...response, compatibility: { schema_version: "4" } }, 1],
      [{ ...response, client_platform: "browser" }, 1],
    ] as const) {
      writeFileSync(join(state, "body"), JSON.stringify({ data }));
      expect(run("bootstrap")).toBe(expected);
    }
  });
});
