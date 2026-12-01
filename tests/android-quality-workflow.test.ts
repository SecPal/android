/*
 * SPDX-FileCopyrightText: 2026 SecPal Contributors
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */

import { spawnSync } from "node:child_process";
import { readFileSync, readdirSync } from "node:fs";
import { resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { load } from "js-yaml";
import { describe, expect, it } from "vitest";

const repoRoot = resolve(fileURLToPath(new URL(".", import.meta.url)), "..");

type WorkflowStep = {
  id?: string;
  if?: string;
  name?: string;
  run?: string;
  uses?: string;
  "working-directory"?: string;
  with?: Record<string, unknown>;
};

type WorkflowJob = {
  needs?: string;
  if?: string;
  uses?: string;
  with?: Record<string, unknown>;
  "runs-on"?: string;
  steps?: WorkflowStep[];
  "timeout-minutes"?: number;
};

type Workflow = {
  jobs?: Record<string, WorkflowJob>;
};

describe("Android quality workflow", () => {
  it("requires runtime lock verification in the existing release security job", () => {
    const workflow = load(
      readFileSync(resolve(repoRoot, ".github/workflows/quality.yml"), "utf8")
    ) as Workflow;
    const steps = workflow.jobs?.["android-network-security"]?.steps ?? [];
    expect(steps).toContainEqual({
      name: "Verify Android release runtime dependency locks",
      "working-directory": "android",
      run: "./gradlew --no-daemon verifyReleaseRuntimeDependencies",
    });
  });

  it("runs bounded lint for every supported app variant and uploads failure reports", () => {
    const workflow = load(
      readFileSync(resolve(repoRoot, ".github/workflows/quality.yml"), "utf8")
    ) as Workflow;
    const lintJob = workflow.jobs?.["android-lint"];
    const steps = lintJob?.steps ?? [];
    const packageJson = JSON.parse(
      readFileSync(resolve(repoRoot, "package.json"), "utf8")
    ) as { scripts: Record<string, string> };

    expect(lintJob?.["runs-on"]).toBe("ubuntu-latest");
    expect(lintJob?.["timeout-minutes"]).toBeGreaterThan(0);
    expect(lintJob?.["timeout-minutes"]).toBeLessThanOrEqual(30);
    expect(steps).toContainEqual(
      expect.objectContaining({
        uses: expect.stringMatching(/^actions\/checkout@[0-9a-f]{40}$/),
      })
    );
    expect(steps).toContainEqual(
      expect.objectContaining({
        uses: expect.stringMatching(/^actions\/setup-node@[0-9a-f]{40}$/),
        with: { "node-version": expect.any(String), cache: "npm" },
      })
    );
    expect(steps).toContainEqual(
      expect.objectContaining({
        uses: expect.stringMatching(/^actions\/setup-java@[0-9a-f]{40}$/),
        with: {
          distribution: "temurin",
          "java-version": "21",
          cache: "gradle",
        },
      })
    );
    expect(steps).toContainEqual(expect.objectContaining({ run: "npm ci" }));
    expect(steps).toContainEqual(
      expect.objectContaining({
        id: "android_lint",
        run: "npm run native:lint",
      })
    );
    expect(packageJson.scripts["native:lint"]).toBe(
      "bash ./scripts/with-android-env.sh ./android/gradlew --no-daemon --continue -p android :app:lintDebug :app:lintRelease :app:lintCtRegression :app:lintStoreListing :dpc:lintDebug :dpc:lintRelease :dpc:lintCtRegression :work:lintDebug :work:lintRelease"
    );
    expect(steps).toContainEqual(
      expect.objectContaining({
        if: "${{ failure() && steps.android_lint.outcome == 'failure' }}",
        uses: expect.stringMatching(/^actions\/upload-artifact@[0-9a-f]{40}$/),
        with: {
          name: "android-lint-reports",
          path: "android/app/build/reports/lint-results-*\nandroid/dpc/build/reports/lint-results-*\nandroid/work/build/reports/lint-results-*\n",
          "if-no-files-found": "error",
          "retention-days": 7,
        },
      })
    );
  });

  it("runs the debug JVM unit tests and uploads reports only on failure", () => {
    const workflow = load(
      readFileSync(resolve(repoRoot, ".github/workflows/quality.yml"), "utf8")
    ) as Workflow;
    const unitTestJob = workflow.jobs?.["android-jvm-unit-tests"];
    const steps = unitTestJob?.steps ?? [];
    const packageJson = JSON.parse(
      readFileSync(resolve(repoRoot, "package.json"), "utf8")
    ) as { scripts: Record<string, string> };

    expect(unitTestJob?.["runs-on"]).toBe("ubuntu-latest");
    expect(unitTestJob?.["timeout-minutes"]).toBeGreaterThan(0);
    expect(unitTestJob?.["timeout-minutes"]).toBeLessThanOrEqual(30);
    expect(steps).toContainEqual(
      expect.objectContaining({
        uses: expect.stringMatching(/^actions\/checkout@[0-9a-f]{40}$/),
      })
    );
    expect(steps).toContainEqual(
      expect.objectContaining({
        uses: expect.stringMatching(/^actions\/setup-node@[0-9a-f]{40}$/),
        with: { "node-version": expect.any(String), cache: "npm" },
      })
    );
    expect(steps).toContainEqual(
      expect.objectContaining({
        uses: expect.stringMatching(/^actions\/setup-java@[0-9a-f]{40}$/),
        with: {
          distribution: "temurin",
          "java-version": "21",
          cache: "gradle",
        },
      })
    );
    expect(steps).toContainEqual(expect.objectContaining({ run: "npm ci" }));
    expect(steps).toContainEqual(
      expect.objectContaining({
        id: "android_jvm_unit_tests",
        run: "npm run native:test:unit",
      })
    );
    expect(steps).toContainEqual(
      expect.objectContaining({
        run: "bash ./scripts/with-android-env.sh ./android/gradlew --no-daemon -p android :work:assembleDebug :work:assembleRelease :work:bundleRelease",
      })
    );
    expect(packageJson.scripts["native:test:unit"]).toBe(
      "bash ./scripts/with-android-env.sh ./android/gradlew --no-daemon -p android :app:testDebugUnitTest :dpc:testDebugUnitTest :work:testDebugUnitTest"
    );
    const reportUpload = steps.find((step) =>
      step.uses?.startsWith("actions/upload-artifact@")
    );
    expect(reportUpload).toEqual(
      expect.objectContaining({
        if: "${{ failure() && steps.android_jvm_unit_tests.outcome == 'failure' }}",
        uses: expect.stringMatching(/^actions\/upload-artifact@[0-9a-f]{40}$/),
        with: expect.objectContaining({
          name: "android-jvm-unit-test-reports",
          "if-no-files-found": "warn",
          "retention-days": 7,
        }),
      })
    );
    expect(String(reportUpload?.with?.path).trim().split("\n")).toEqual(
      expect.arrayContaining([
        "android/app/build/reports/tests/testDebugUnitTest",
        "android/app/build/test-results/testDebugUnitTest",
        "android/dpc/build/reports/tests/testDebugUnitTest",
        "android/dpc/build/test-results/testDebugUnitTest",
        "android/work/build/reports/tests/testDebugUnitTest",
        "android/work/build/test-results/testDebugUnitTest",
      ])
    );
  });
});

describe("Android CodeQL workflow", () => {
  it("requires a traced application and DPC build through the protected CodeQL check", () => {
    const workflow = load(
      readFileSync(resolve(repoRoot, ".github/workflows/codeql.yml"), "utf8")
    ) as Workflow;
    const native = workflow.jobs?.native?.steps ?? [];
    const init = native.findIndex((step) =>
      step.uses?.startsWith("github/codeql-action/init@")
    );
    const compile = native.findIndex((step) =>
      step.run?.includes(":app:compileReleaseJavaWithJavac")
    );
    const analyze = native.findIndex((step) =>
      step.uses?.startsWith("github/codeql-action/analyze@")
    );
    expect(init).toBeGreaterThanOrEqual(0);
    expect(native[init]?.with).toEqual({
      languages: "java-kotlin",
      "build-mode": "manual",
    });
    expect(compile).toBeGreaterThan(init);
    expect(native[compile]?.run).toContain(":dpc:compileReleaseJavaWithJavac");
    expect(native[compile]?.run).toContain("--no-build-cache --rerun-tasks");
    expect(analyze).toBeGreaterThan(compile);
    expect(native[analyze + 1]?.run).toContain(
      'os.environ["DATABASES"])["java"]'
    );
    expect(native[analyze + 1]?.run).toContain('ZipFile(database / "src.zip")');
    const protectedAnalysis = workflow.jobs?.analyze;
    expect(protectedAnalysis?.needs).toBe("native");
    expect(protectedAnalysis?.if).toBe("${{ always() }}");
    const [cancellation, gate, checkout] = protectedAnalysis?.steps ?? [];
    expect(cancellation).toMatchObject({
      if: "${{ cancelled() }}",
      run: "exit 1",
    });
    expect(checkout?.uses).toMatch(/^actions\/checkout@[0-9a-f]{40}$/);
    expect(gate).toMatchObject({
      if: "always()",
      env: { NATIVE_RESULT: "${{ needs.native.result }}" },
    });
    for (const outcome of ["success", "failure", "cancelled", "skipped", ""]) {
      const result = spawnSync("bash", ["-e", "-c", gate?.run ?? ""], {
        env: { NATIVE_RESULT: outcome },
      });
      expect(result.status).toBe(outcome === "success" ? 0 : 1);
    }
  });
});

describe("Android Node toolchain contract", () => {
  it("aligns the supported runtime, engine, locked metadata, types and exact CI selectors", () => {
    type NodeMetadata = {
      engines: Record<string, string>;
      devDependencies: Record<string, string>;
    };
    const packageJson = JSON.parse(
      readFileSync(resolve(repoRoot, "package.json"), "utf8")
    ) as NodeMetadata;
    const lock = JSON.parse(
      readFileSync(resolve(repoRoot, "package-lock.json"), "utf8")
    ) as {
      packages: Record<string, NodeMetadata & { version: string }>;
    };
    const major = readFileSync(resolve(repoRoot, ".nvmrc"), "utf8").trim();

    expect(major).toBe("26");
    expect(packageJson.engines.node).toMatch(/^>=26\.\d+\.\d+ <27$/);
    expect(lock.packages[""].engines).toEqual(packageJson.engines);
    expect(packageJson.devDependencies["@types/node"]).toMatch(/^\^26\./);
    expect(lock.packages[""].devDependencies["@types/node"]).toBe(
      packageJson.devDependencies["@types/node"]
    );
    expect(lock.packages["node_modules/@types/node"].version).toMatch(/^26\./);

    const exactNode = packageJson.engines.node.split(" ")[0].slice(2);
    const workflowDirectory = resolve(repoRoot, ".github/workflows");
    const selectors: string[] = [];
    for (const filename of readdirSync(workflowDirectory)) {
      if (!/\.ya?ml$/.test(filename)) continue;
      const workflow = load(
        readFileSync(resolve(workflowDirectory, filename), "utf8")
      ) as Workflow;
      for (const [name, job] of Object.entries(workflow.jobs ?? {})) {
        const assertSelector = (
          inputs: Record<string, unknown> | undefined
        ) => {
          expect(inputs?.["node-version"], `${filename}: ${name}`).toBe(
            exactNode
          );
          expect(
            inputs?.["node-version-file"],
            `${filename}: ${name}`
          ).toBeUndefined();
          selectors.push(`${filename}: ${name}`);
        };
        if (
          job.uses &&
          /\/reusable-(?:node-(?:lint|build)|prettier|markdown-lint|ai-instructions)\.yml@/.test(
            job.uses
          )
        ) {
          assertSelector(job.with);
        }
        for (const step of job.steps ?? []) {
          if (step.uses?.startsWith("actions/setup-node@")) {
            assertSelector(step.with);
          }
        }
      }
    }
    expect(selectors.length).toBeGreaterThan(0);
  });
});
