import { indexedRecord } from "./indexed-records";

describe("urls > indexedRecord", () => {
  it("should return the detail URL of a table row", () => {
    expect(indexedRecord(10, 42)).toBe("/table/10/detail/42");
  });
});
