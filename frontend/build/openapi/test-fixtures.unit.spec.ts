import ts from "typescript";

import { cleanupFixtures, programFrom } from "./test-fixtures";

afterEach(cleanupFixtures);

describe("programFrom", () => {
  it("should isolate same-named fixtures and DOM augmentations", () => {
    const first = programFrom({
      "fixture.ts": `
        type FixtureValue = "first";
        interface Window { contractFixtureValue: FixtureValue }
        const value: FixtureValue = window.contractFixtureValue;
      `,
    });
    const second = programFrom(
      {
        "fixture.ts": `type FixtureValue = "second"; const value: FixtureValue = "second";`,
        "unchecked.ts": "window.contractFixtureValue;",
      },
      { checked: ["fixture.ts"] },
    );
    expect(
      second.program.getSemanticDiagnostics().map(({ code }) => code),
    ).toEqual([2339]);

    const windowType = first.checker.resolveName(
      "Window",
      undefined,
      ts.SymbolFlags.Type,
      false,
    );
    if (!windowType) {
      throw new Error("The fixture is missing the DOM Window type.");
    }
    const fixtureProperty = first.checker.getPropertyOfType(
      first.checker.getDeclaredTypeOfSymbol(windowType),
      "contractFixtureValue",
    );
    expect(
      fixtureProperty &&
        first.checker.typeToString(
          first.checker.getTypeOfSymbol(fixtureProperty),
        ),
    ).toBe('"first"');
  });

  it("should still reject semantic errors in a checked fixture", () => {
    expect(() =>
      programFrom({ "fixture.ts": 'const value: number = "wrong";' }),
    ).toThrow("Type 'string' is not assignable to type 'number'.");
  });
});
