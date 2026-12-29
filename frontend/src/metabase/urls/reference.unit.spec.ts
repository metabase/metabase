import {
  referenceSegment,
  referenceSegmentField,
  referenceSegmentFields,
  referenceSegmentQuestions,
  referenceSegmentRevisions,
} from "./reference";

describe("urls > reference", () => {
  const segment = { id: 3, name: "Big Orders" };

  it("should return segment URLs with a slug when the name is given", () => {
    expect(referenceSegment(segment)).toBe("/reference/segments/3-big-orders");
    expect(referenceSegmentFields(segment)).toBe(
      "/reference/segments/3-big-orders/fields",
    );
    expect(referenceSegmentField(segment, 9)).toBe(
      "/reference/segments/3-big-orders/fields/9",
    );
    expect(referenceSegmentQuestions(segment)).toBe(
      "/reference/segments/3-big-orders/questions",
    );
    expect(referenceSegmentRevisions(segment)).toBe(
      "/reference/segments/3-big-orders/revisions",
    );
  });

  it("should return segment URLs without a slug when there is no name", () => {
    expect(referenceSegment({ id: 3 })).toBe("/reference/segments/3");
  });
});
