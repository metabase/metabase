import { createMockCollection } from "metabase-types/api/mocks";

import { createMockModelResult } from "./test-utils";
import type { ModelResult } from "./types";
import { getMaxRecentModelCount, sortModels } from "./utils";

describe("sortModels", () => {
  let id = 0;
  const modelMap: Record<string, ModelResult> = {
    "model named A, in collection Z": createMockModelResult({
      id: id++,
      name: "A",
      collection: createMockCollection({
        name: "Z",
      }),
    }),
    "model named C, in collection Y": createMockModelResult({
      id: id++,
      name: "C",
      collection: createMockCollection({ name: "Y" }),
    }),
    "model named B, in collection F": createMockModelResult({
      id: id++,
      name: "B",
      collection: createMockCollection({
        name: "F",
      }),
    }),
  };
  const mockSearchResults = Object.values(modelMap);

  it("can sort by name in ascending order", () => {
    const sortingOptions = {
      sort_column: "name",
      sort_direction: "asc",
    } as const;
    const sorted = sortModels(mockSearchResults, sortingOptions);
    expect(sorted?.map((model) => model.name)).toEqual(["A", "B", "C"]);
  });

  it("can sort by name in descending order", () => {
    const sortingOptions = {
      sort_column: "name",
      sort_direction: "desc",
    } as const;
    const sorted = sortModels(mockSearchResults, sortingOptions);
    expect(sorted?.map((model) => model.name)).toEqual(["C", "B", "A"]);
  });

  it("can sort by collection name in ascending order", () => {
    const sortingOptions = {
      sort_column: "collection",
      sort_direction: "asc",
    } as const;
    const sorted = sortModels(mockSearchResults, sortingOptions);
    expect(sorted?.map((model) => model.name)).toEqual(["B", "C", "A"]);
  });

  it("can sort by collection name in descending order", () => {
    const sortingOptions = {
      sort_column: "collection",
      sort_direction: "desc",
    } as const;
    const sorted = sortModels(mockSearchResults, sortingOptions);
    expect(sorted?.map((model) => model.name)).toEqual(["A", "C", "B"]);
  });

  describe("secondary sort", () => {
    modelMap["model named C, in collection Z"] = createMockModelResult({
      name: "C",
      collection: createMockCollection({ name: "Z" }),
    });
    modelMap["model named Bz, in collection F"] = createMockModelResult({
      name: "Bz",
      collection: createMockCollection({
        name: "F",
      }),
    });
    const mockSearchResults = Object.values(modelMap);

    it("can sort by collection name, ascending, and then does a secondary sort by name", () => {
      const sortingOptions = {
        sort_column: "collection",
        sort_direction: "asc",
      } as const;
      const sorted = sortModels(mockSearchResults, sortingOptions);
      expect(sorted).toEqual([
        modelMap["model named B, in collection F"],
        modelMap["model named Bz, in collection F"],
        modelMap["model named C, in collection Y"],
        modelMap["model named A, in collection Z"],
        modelMap["model named C, in collection Z"],
      ]);
    });

    it("can sort by collection name, descending, and then does a secondary sort by name", () => {
      const sortingOptions = {
        sort_column: "collection",
        sort_direction: "desc",
      } as const;
      const sorted = sortModels(mockSearchResults, sortingOptions);
      expect(sorted).toEqual([
        modelMap["model named C, in collection Z"],
        modelMap["model named A, in collection Z"],
        modelMap["model named C, in collection Y"],
        modelMap["model named Bz, in collection F"],
        modelMap["model named B, in collection F"],
      ]);
    });
  });
});

describe("getMaxRecentModelCount", () => {
  it("returns 8 for modelCount greater than 20", () => {
    expect(getMaxRecentModelCount(21)).toBe(8);
    expect(getMaxRecentModelCount(100)).toBe(8);
  });

  it("returns 4 for modelCount greater than 9 and less than or equal to 20", () => {
    expect(getMaxRecentModelCount(10)).toBe(4);
    expect(getMaxRecentModelCount(20)).toBe(4);
  });

  it("returns 0 for modelCount of 9 or less", () => {
    expect(getMaxRecentModelCount(0)).toBe(0);
    expect(getMaxRecentModelCount(5)).toBe(0);
    expect(getMaxRecentModelCount(9)).toBe(0);
  });
});
