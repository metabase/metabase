import { CLAUSE_ALIASES } from "./aliases";
import { MBQL_CLAUSES } from "./clauses";

describe("CLAUSE_ALIASES", () => {
  it("should not repeat the name of the function, which matches before any alias", () => {
    const names = new Map(
      Object.entries(MBQL_CLAUSES).map(([clause, { displayName }]) => [
        clause,
        displayName.toLowerCase(),
      ]),
    );
    const repeated = Object.entries(CLAUSE_ALIASES).filter(
      ([clause, aliases = []]) => aliases.includes(names.get(clause) ?? ""),
    );
    expect(repeated).toEqual([]);
  });
});
