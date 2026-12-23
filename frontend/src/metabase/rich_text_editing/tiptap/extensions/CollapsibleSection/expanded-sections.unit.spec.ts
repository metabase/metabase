import {
  EXPANDED_SECTIONS_STORAGE_KEY,
  MAX_EXPANDED_SECTIONS,
  isSectionExpanded,
  resetExpandedSections,
  setSectionExpanded,
} from "./expanded-sections";

const getStoredIds = (): unknown =>
  JSON.parse(localStorage.getItem(EXPANDED_SECTIONS_STORAGE_KEY) ?? "[]");

describe("expanded sections", () => {
  beforeEach(() => {
    localStorage.clear();
    resetExpandedSections();
  });

  it("treats a section as collapsed until the user expands it", () => {
    expect(isSectionExpanded("a")).toBe(false);

    setSectionExpanded("a", true);

    expect(isSectionExpanded("a")).toBe(true);
    expect(isSectionExpanded("b")).toBe(false);
  });

  it("keeps the expanded sections in the browser storage", () => {
    setSectionExpanded("a", true);
    setSectionExpanded("b", true);
    setSectionExpanded("a", false);
    expect(getStoredIds()).toEqual(["b"]);

    resetExpandedSections();

    expect(isSectionExpanded("a")).toBe(false);
    expect(isSectionExpanded("b")).toBe(true);
  });

  it("ignores stored data that is damaged", () => {
    localStorage.setItem(EXPANDED_SECTIONS_STORAGE_KEY, "{not json");

    expect(isSectionExpanded("a")).toBe(false);
  });

  it("forgets the oldest sections over the limit", () => {
    for (let index = 0; index <= MAX_EXPANDED_SECTIONS; index++) {
      setSectionExpanded(`section-${index}`, true);
    }

    expect(isSectionExpanded("section-0")).toBe(false);
    expect(isSectionExpanded("section-1")).toBe(true);
    expect(isSectionExpanded(`section-${MAX_EXPANDED_SECTIONS}`)).toBe(true);
  });
});
