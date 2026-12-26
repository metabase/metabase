import {
  createMockCollection,
  createMockColumn,
  createMockDataset,
  createMockDatasetData,
} from "metabase-types/api/mocks";

import { createMockMetricResult } from "./test-utils";
import type { MetricResult } from "./types";
import {
  getDatasetValueForMetric,
  isDatasetScalar,
  sortMetrics,
} from "./utils";

describe("sortMetrics", () => {
  let id = 0;
  const metricMap: Record<string, MetricResult> = {
    "model named A, in collection Z": createMockMetricResult({
      id: id++,
      name: "A",
      collection: createMockCollection({
        name: "Z",
      }),
    }),
    "model named C, in collection Y": createMockMetricResult({
      id: id++,
      name: "C",
      collection: createMockCollection({ name: "Y" }),
    }),
    "model named B, in collection F": createMockMetricResult({
      id: id++,
      name: "B",
      collection: createMockCollection({
        name: "F",
      }),
    }),
  };
  const mockSearchResults = Object.values(metricMap);

  it("can sort by name in ascending order", () => {
    const sortingOptions = {
      sort_column: "name",
      sort_direction: "asc",
    } as const;
    const sorted = sortMetrics(mockSearchResults, sortingOptions);
    expect(sorted?.map((model) => model.name)).toEqual(["A", "B", "C"]);
  });

  it("can sort by name in descending order", () => {
    const sortingOptions = {
      sort_column: "name",
      sort_direction: "desc",
    } as const;
    const sorted = sortMetrics(mockSearchResults, sortingOptions);
    expect(sorted?.map((model) => model.name)).toEqual(["C", "B", "A"]);
  });

  it("can sort by collection name in ascending order", () => {
    const sortingOptions = {
      sort_column: "collection",
      sort_direction: "asc",
    } as const;
    const sorted = sortMetrics(mockSearchResults, sortingOptions);
    expect(sorted?.map((model) => model.name)).toEqual(["B", "C", "A"]);
  });

  it("can sort by collection name in descending order", () => {
    const sortingOptions = {
      sort_column: "collection",
      sort_direction: "desc",
    } as const;
    const sorted = sortMetrics(mockSearchResults, sortingOptions);
    expect(sorted?.map((model) => model.name)).toEqual(["A", "C", "B"]);
  });

  describe("secondary sort", () => {
    metricMap["model named C, in collection Z"] = createMockMetricResult({
      name: "C",
      collection: createMockCollection({ name: "Z" }),
    });
    metricMap["model named Bz, in collection F"] = createMockMetricResult({
      name: "Bz",
      collection: createMockCollection({
        name: "F",
      }),
    });
    const mockSearchResults = Object.values(metricMap);

    it("can sort by collection name, ascending, and then does a secondary sort by name", () => {
      const sortingOptions = {
        sort_column: "collection",
        sort_direction: "asc",
      } as const;
      const sorted = sortMetrics(mockSearchResults, sortingOptions);
      expect(sorted).toEqual([
        metricMap["model named B, in collection F"],
        metricMap["model named Bz, in collection F"],
        metricMap["model named C, in collection Y"],
        metricMap["model named A, in collection Z"],
        metricMap["model named C, in collection Z"],
      ]);
    });

    it("can sort by collection name, descending, and then does a secondary sort by name", () => {
      const sortingOptions = {
        sort_column: "collection",
        sort_direction: "desc",
      } as const;
      const sorted = sortMetrics(mockSearchResults, sortingOptions);
      expect(sorted).toEqual([
        metricMap["model named C, in collection Z"],
        metricMap["model named A, in collection Z"],
        metricMap["model named C, in collection Y"],
        metricMap["model named Bz, in collection F"],
        metricMap["model named B, in collection F"],
      ]);
    });
  });
});

describe("isDatasetScalar", () => {
  it("should return true for a dataset with a single column and a single row", () => {
    const dataset = createMockDataset({
      data: createMockDatasetData({
        cols: [createMockColumn({ name: "col1" })],
        rows: [[1]],
      }),
    });

    expect(isDatasetScalar(dataset)).toBe(true);
  });

  it("should return false for a dataset with more than one column", () => {
    const dataset = createMockDataset({
      data: createMockDatasetData({
        cols: [
          createMockColumn({ name: "col1" }),
          createMockColumn({ name: "col2" }),
        ],
        rows: [[1, 2]],
      }),
    });

    expect(isDatasetScalar(dataset)).toBe(false);
  });

  it("should return false for a dataset with more than one row", () => {
    const dataset = createMockDataset({
      data: createMockDatasetData({
        cols: [createMockColumn({ name: "col1" })],
        rows: [[1], [2]],
      }),
    });

    expect(isDatasetScalar(dataset)).toBe(false);
  });

  it("should return false for a dataset with errors", () => {
    const dataset = createMockDataset({
      error: "error",
      data: createMockDatasetData({
        cols: [createMockColumn({ name: "col1" })],
        rows: [[1]],
      }),
    });

    expect(isDatasetScalar(dataset)).toBe(false);
  });
});

describe("getDatasetValueForMetric", () => {
  describe("scalar metric", () => {
    it("should return null if the dataset is not scalar", () => {
      const dataset = createMockDataset({
        data: createMockDatasetData({
          cols: [createMockColumn({ name: "col1" })],
          rows: [[1], [2]],
        }),
      });
      expect(getDatasetValueForMetric(dataset)).toBe(null);
    });

    it("should return null for a scalar dataset with errors", () => {
      const dataset = createMockDataset({
        error: "error",
        data: createMockDatasetData({
          cols: [createMockColumn({ name: "col1" })],
          rows: [[1]],
        }),
      });

      expect(getDatasetValueForMetric(dataset)).toBe(null);
    });

    it("should return the value if the dataset is scalar", () => {
      const value = 42;
      const column = createMockColumn({ name: "col1" });
      const dataset = createMockDataset({
        data: createMockDatasetData({
          cols: [column],
          rows: [[value]],
        }),
      });
      expect(getDatasetValueForMetric(dataset)).toEqual({
        value: "42",
        label: "Overall",
      });
    });

    it("should return null for a scalar dataset with no value", () => {
      const dataset = createMockDataset({
        data: createMockDatasetData({
          cols: [createMockColumn({ name: "col2" })],
          rows: [],
        }),
      });

      expect(getDatasetValueForMetric(dataset)).toEqual(null);
    });
  });

  describe("temporal metric", () => {
    it("should return null for a timeseries dataset with errors", () => {
      const dataset = createMockDataset({
        error: "error",
        data: createMockDatasetData({
          cols: [
            createMockColumn({ name: "col1", base_type: "type/DateTime" }),
            createMockColumn({ name: "col2" }),
          ],
          rows: [["2024-01-01T00:00:00.000Z", 1]],
        }),
      });

      expect(getDatasetValueForMetric(dataset)).toBe(null);
    });

    it("should return the last row value a timeseries dataset", () => {
      const dataset = createMockDataset({
        data: createMockDatasetData({
          cols: [
            createMockColumn({ name: "col1", base_type: "type/DateTime" }),
            createMockColumn({ name: "col2" }),
          ],
          rows: [["2024-01-01T00:00:00.000Z", 1]],
        }),
      });

      expect(getDatasetValueForMetric(dataset)).toEqual({
        value: "1",
        label: "January 1, 2024, 12:00 AM",
      });
    });

    it("should return null for a temporal dataset with no value", () => {
      const dataset = createMockDataset({
        data: createMockDatasetData({
          cols: [
            createMockColumn({ name: "col1", base_type: "type/DateTime" }),
            createMockColumn({ name: "col2" }),
          ],
          rows: [],
        }),
      });

      expect(getDatasetValueForMetric(dataset)).toEqual(null);
    });
  });
});
