/*
 * SPDX-FileCopyrightText: 2026 SecPal Contributors
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

import { execFileSync, spawnSync } from "node:child_process";
import {
  existsSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { describe, expect, it } from "vitest";

const repoRoot = resolve(import.meta.dirname, "..");
const obsoleteLicenseReference = ["LicenseRef", "SecPal", "Attribution"].join(
  "-"
);
const obsoleteLicenseExpression = [
  "AGPL-3.0-or-later",
  obsoleteLicenseReference,
].join(" AND ");
const plainAgplSpdxHeader =
  ["SPDX", "License-Identifier"].join("-") + ": AGPL-3.0-or-later";

describe("licensing metadata migration", () => {
  it("rejects obsolete addendum references in the tracked source", () => {
    const references = spawnSync(
      "git",
      ["grep", "-n", "-F", "--", obsoleteLicenseReference],
      { cwd: repoRoot, encoding: "utf8" }
    );

    expect(references.error).toBeUndefined();
    expect(references.status, references.stdout || references.stderr).toBe(1);
    expect(
      existsSync(
        resolve(
          repoRoot,
          "LICENSES",
          `${["LicenseRef", "SecPal", "Attribution"].join("-")}.txt`
        )
      )
    ).toBe(false);
  });

  it("declares plain AGPL for SecPal package and generated metadata", () => {
    const packageMetadata = JSON.parse(
      readFileSync(resolve(repoRoot, "package.json"), "utf8")
    ) as { license: string };
    expect(packageMetadata.license).toBe("AGPL-3.0-or-later");

    for (const path of [
      "android/app/aapt-ignore-assets.json",
      "android/app/src/main/web-assets-fallback.json",
    ]) {
      expect(readFileSync(resolve(repoRoot, path), "utf8")).toContain(
        plainAgplSpdxHeader
      );
    }
  });

  it("generates web-asset metadata with plain AGPL", () => {
    const assetRoot = mkdtempSync(join(tmpdir(), "secpal-license-metadata-"));

    try {
      writeFileSync(join(assetRoot, "index.html"), "<!doctype html>\n");
      execFileSync(
        process.execPath,
        ["scripts/generate-android-web-asset-inventory.mjs", assetRoot],
        { cwd: repoRoot, encoding: "utf8" }
      );

      const inventory = readFileSync(
        join(assetRoot, "secpal-web-assets.json"),
        "utf8"
      );
      expect(inventory).toContain(plainAgplSpdxHeader);
      expect(inventory).not.toContain(obsoleteLicenseExpression);
    } finally {
      rmSync(assetRoot, { recursive: true, force: true });
    }
  });
});
