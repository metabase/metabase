import { getBins, getNearestIndex, moveThumb } from "./utils";

describe("getBins", () => {
  it("splits the range into equal bins", () => {
    expect(getBins({ min: 0, max: 20, step: 1, counts: [3, 1] })).toEqual([
      { start: 0, end: 10, isLast: false },
      { start: 10, end: 20, isLast: true },
    ]);
  });
});

describe("getNearestIndex", () => {
  it("finds the value closest to the target", () => {
    expect(getNearestIndex([10, 50], 20)).toBe(0);
    expect(getNearestIndex([10, 50], 40)).toBe(1);
  });

  it("picks the thumb that can move to the target when the thumbs overlap", () => {
    expect(getNearestIndex([30, 30], 40)).toBe(1);
    expect(getNearestIndex([30, 30], 20)).toBe(0);
  });
});

describe("moveThumb", () => {
  it("moves the only thumb", () => {
    expect(moveThumb([10], 0, 30)).toEqual([30]);
  });

  it("does not move a thumb past the other one", () => {
    expect(moveThumb([10, 50], 0, 70)).toEqual([50, 50]);
    expect(moveThumb([10, 50], 1, 5)).toEqual([10, 10]);
  });
});
