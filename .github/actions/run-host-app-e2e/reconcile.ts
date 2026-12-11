#!/usr/bin/env bun

import { appendFileSync, mkdirSync, readFileSync } from "node:fs";
import { dirname } from "node:path";

type CypressResultSummary = {
  status: string;
  totalTests: number;
  totalFailed: number;
  hasSpecError: boolean;
};

type QuarantineRecord = {
  test_name: string;
  test_path: string | null;
  file_path: string | null;
};

export type ReconcileOutcome =
  | { status: "passed" }
  | { status: "failed" }
  | { status: "incomplete"; reason: string };

function isRecord(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

function isNullableString(value: unknown): value is string | null {
  return value === null || typeof value === "string";
}

function parseResultSummary(
  resultFile: string,
): { ok: true; result: CypressResultSummary } | { ok: false; reason: string } {
  let raw: string;
  try {
    raw = readFileSync(resultFile, "utf8");
  } catch {
    return {
      ok: false,
      reason: `missing Cypress result file at ${resultFile}`,
    };
  }

  let parsed: unknown;
  try {
    parsed = JSON.parse(raw);
  } catch {
    return {
      ok: false,
      reason: `unparseable Cypress result file ${resultFile}`,
    };
  }

  if (
    !isRecord(parsed) ||
    typeof parsed.status !== "string" ||
    typeof parsed.totalTests !== "number" ||
    !Number.isInteger(parsed.totalTests) ||
    typeof parsed.totalFailed !== "number" ||
    !Number.isInteger(parsed.totalFailed) ||
    typeof parsed.hasSpecError !== "boolean"
  ) {
    return {
      ok: false,
      reason: `invalid Cypress result shape in ${resultFile}`,
    };
  }

  return {
    ok: true,
    result: {
      status: parsed.status,
      totalTests: parsed.totalTests,
      totalFailed: parsed.totalFailed,
      hasSpecError: parsed.hasSpecError,
    },
  };
}

function parseQuarantineRecords(
  quarantineFile: string,
): { ok: true; records: QuarantineRecord[] } | { ok: false; reason: string } {
  let raw: string;
  try {
    raw = readFileSync(quarantineFile, "utf8");
  } catch {
    return {
      ok: false,
      reason: `missing quarantine failures file at ${quarantineFile}`,
    };
  }

  const lines = raw
    .split("\n")
    .map((line) => line.trim())
    .filter((line) => line !== "");

  const records: QuarantineRecord[] = [];
  for (let i = 0; i < lines.length; i += 1) {
    let parsed: unknown;
    try {
      parsed = JSON.parse(lines[i]);
    } catch {
      return {
        ok: false,
        reason: `malformed JSONL at line ${i + 1} of ${quarantineFile}`,
      };
    }

    if (
      !isRecord(parsed) ||
      typeof parsed.test_name !== "string" ||
      parsed.test_name.length === 0 ||
      !isNullableString(parsed.test_path) ||
      !isNullableString(parsed.file_path)
    ) {
      return {
        ok: false,
        reason: `invalid quarantine record at line ${i + 1} of ${quarantineFile}`,
      };
    }

    records.push({
      test_name: parsed.test_name,
      test_path: parsed.test_path,
      file_path: parsed.file_path,
    });
  }

  return { ok: true, records };
}

export function reconcileVariantRun({
  exitCode,
  resultFile,
  comboQuarantineFile,
  targetQuarantineFile,
}: {
  exitCode: number;
  resultFile: string;
  comboQuarantineFile: string;
  targetQuarantineFile: string;
}): ReconcileOutcome {
  const resultCheck = parseResultSummary(resultFile);
  if (!resultCheck.ok) {
    return { status: "incomplete", reason: resultCheck.reason };
  }

  const { result } = resultCheck;
  if (result.status !== "finished") {
    return {
      status: "incomplete",
      reason: `Cypress did not finish cleanly (status=${result.status})`,
    };
  }

  if (result.hasSpecError) {
    return {
      status: "incomplete",
      reason: "Cypress reported a spec-level error",
    };
  }

  if (exitCode === 0) {
    if (result.totalFailed !== 0 || result.totalTests <= 0) {
      return {
        status: "incomplete",
        reason: `unexpected passing summary (totalTests=${result.totalTests}, totalFailed=${result.totalFailed})`,
      };
    }
    return { status: "passed" };
  }

  if (result.totalFailed <= 0) {
    return {
      status: "incomplete",
      reason: `Cypress exited ${exitCode} with totalFailed=${result.totalFailed}`,
    };
  }

  const quarantineCheck = parseQuarantineRecords(comboQuarantineFile);
  if (!quarantineCheck.ok) {
    return { status: "incomplete", reason: quarantineCheck.reason };
  }

  if (quarantineCheck.records.length !== result.totalFailed) {
    return {
      status: "incomplete",
      reason: `quarantine record count (${quarantineCheck.records.length}) does not match Cypress totalFailed (${result.totalFailed})`,
    };
  }

  const payload = `${quarantineCheck.records.map((r) => JSON.stringify(r)).join("\n")}\n`;
  mkdirSync(dirname(targetQuarantineFile), { recursive: true });
  appendFileSync(targetQuarantineFile, payload);
  return { status: "failed" };
}

if (require.main === module) {
  const [exitCodeRaw, resultFile, comboQuarantineFile, targetQuarantineFile] =
    process.argv.slice(2);
  const exitCode = Number(exitCodeRaw);
  if (
    !Number.isInteger(exitCode) ||
    !resultFile ||
    !comboQuarantineFile ||
    !targetQuarantineFile
  ) {
    console.error(
      "Usage: reconcile.ts <exitCode> <resultFile> <comboQuarantineFile> <targetQuarantineFile>",
    );
    process.exit(1);
  }

  const outcome = reconcileVariantRun({
    exitCode,
    resultFile,
    comboQuarantineFile,
    targetQuarantineFile,
  });

  if (outcome.status === "incomplete") {
    console.error(`[run-host-app-e2e] incomplete: ${outcome.reason}`);
  }
  process.stdout.write(`${outcome.status}\n`);
}
