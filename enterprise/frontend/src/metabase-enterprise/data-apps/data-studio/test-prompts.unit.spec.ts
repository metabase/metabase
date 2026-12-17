import { getFixTestPrompt } from "./test-prompts";

const failure = {
  appName: "Project Linter",
  dependencyName: "Project score",
  testName: "A project with no lead fails “Has an owner”",
  testEntityId: "project-owner-test",
  failedExpectations: ["Has an owner", "No archived projects"],
};

describe("getFixTestPrompt", () => {
  it("identifies the dependency and failed test without copying result data", () => {
    const context = { ...failure, rows: [{ name: "Private project" }] };

    expect(getFixTestPrompt(context)).toBe(
      [
        'In the "Project Linter" data app, the test "A project with no lead fails “Has an owner”" (test ID "project-owner-test") failed for "Project score".',
        'The expectation "Has an owner" failed.',
        'The expectation "No archived projects" failed.',
        "Find and fix the cause without changing the test expectations. Rerun the test to verify the fix.",
      ].join("\n"),
    );
  });

  it("keeps quoted names on one line without directional controls", () => {
    const prompt = getFixTestPrompt({
      ...failure,
      dependencyName: 'Project "score"\r\nby month',
      failedExpectations: ["Has\u202ean\u2028owner\u0000today"],
    });

    expect(prompt).toContain('failed for "Project \\"score\\" by month".');
    expect(prompt).toContain('The expectation "Has an owner today" failed.');
    expect(prompt.split("\n")).toHaveLength(3);
  });

  it("bounds long names and large failure lists while preserving the test ID and instructions", () => {
    const longName = "🧪".repeat(500);
    const prompt = getFixTestPrompt({
      ...failure,
      appName: longName,
      dependencyName: longName,
      testName: longName,
      failedExpectations: Array.from({ length: 500 }, () => longName),
    });

    expect(prompt).toContain('"project-owner-test"');
    expect(prompt).toContain("…");
    expect(prompt).not.toContain(longName);
    expect(prompt).toContain("Rerun the test to verify the fix.");
    expect(encodeURIComponent(prompt).length).toBeLessThan(8192);
  });
});
