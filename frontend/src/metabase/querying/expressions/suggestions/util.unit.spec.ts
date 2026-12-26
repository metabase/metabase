import { hasLettersInOrder } from "./util";

describe("hasLettersInOrder", () => {
  it("should match the letters of the word in order, anywhere in the label", () => {
    expect(hasLettersInOrder("datetimeDiff", "ddf")).toBe(true);
    expect(hasLettersInOrder("datetimeDiff", "fdd")).toBe(false);
  });

  it("should match a one-letter word only at the start of a word of the label", () => {
    expect(hasLettersInOrder("abs", "a")).toBe(true);
    expect(hasLettersInOrder("datetimeAdd", "a")).toBe(true);
    expect(hasLettersInOrder("[Created At]", "a")).toBe(true);
    expect(hasLettersInOrder("[Category]", "a")).toBe(false);
    expect(hasLettersInOrder("True", "u")).toBe(false);
  });
});
