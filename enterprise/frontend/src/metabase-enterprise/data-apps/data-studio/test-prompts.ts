import { t } from "ttag";

const MAX_NAME_LENGTH = 96;
const MAX_EXPECTATIONS = 3;

type FixTestPromptOptions = {
  appName: string;
  dependencyName: string;
  testName: string;
  testEntityId: string;
  failedExpectations: readonly string[];
};

function quoteName(name: string) {
  const characters = Array.from(
    name.replace(/[\p{Cc}\p{Bidi_Control}\p{Zl}\p{Zp}]+/gu, " "),
  );
  const displayName =
    characters.length > MAX_NAME_LENGTH
      ? characters.slice(0, MAX_NAME_LENGTH - 1).join("") + "…"
      : characters.join("");
  return JSON.stringify(displayName);
}

export function getFixTestPrompt({
  appName,
  dependencyName,
  testName,
  testEntityId,
  failedExpectations,
}: FixTestPromptOptions) {
  const app = quoteName(appName);
  const dependency = quoteName(dependencyName);
  const test = quoteName(testName);
  const id = JSON.stringify(testEntityId);

  return [
    t`In the ${app} data app, the test ${test} (test ID ${id}) failed for ${dependency}.`,
    ...failedExpectations
      .slice(0, MAX_EXPECTATIONS)
      .map((name) => t`The expectation ${quoteName(name)} failed.`),
    t`Find and fix the cause without changing the test expectations. Rerun the test to verify the fix.`,
  ].join("\n");
}
