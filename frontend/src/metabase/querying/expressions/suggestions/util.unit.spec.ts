import { hasLettersInOrder } from "./util";

describe("hasLettersInOrder", () => {
  it("should match the letters of the word in order, anywhere in the label", () => {
    expect(hasLettersInOrder("datetimeDiff", "ddf")).toBe(true);
    expect(hasLettersInOrder("datetimeDiff", "fdd")).toBe(false);
  });

  it("should match a one-letter word only at the start of the label or of a column name", () => {
    expect(hasLettersInOrder("True", "t")).toBe(true);
    expect(hasLettersInOrder("[Title]", "t")).toBe(true);
    expect(hasLettersInOrder("True", "u")).toBe(false);
    expect(hasLettersInOrder("[Subtotal]", "t")).toBe(false);
  });
});
