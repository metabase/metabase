import fetchMock from "fetch-mock";

import {
  setupSearchEndpoints,
  setupSearchErrorEndpoint,
} from "__support__/server-mocks";
import { renderHookWithProviders, waitFor } from "__support__/ui";
import { defer } from "metabase/utils/promise";
import type { SearchResponse } from "metabase-types/api";
import { createMockSearchResult } from "metabase-types/api/mocks";

import { useSettledSearch } from "./use-settled-search";

const ERROR = { status: 503, data: "Search is unavailable." };

function setup() {
  return renderHookWithProviders(
    ({ q }: { q: string }) =>
      useSettledSearch({ q, context: "search-bar" }, { skip: q === "" }),
    { initialProps: { q: "o" } },
  );
}

function setupPendingSearch() {
  const response = defer<Pick<SearchResponse, "data" | "total">>();
  fetchMock.removeRoute("search");
  fetchMock.get("path:/api/search", response.promise, { name: "search" });
  return response;
}

describe("useSettledSearch", () => {
  it("should keep the results of the last search while a new one runs", async () => {
    setupSearchEndpoints([createMockSearchResult({ name: "Orders" })]);
    const { result, rerender } = setup();
    expect(result.current).toMatchObject({ isLoading: true, isFetching: true });
    await waitFor(() =>
      expect(result.current.data?.data[0].name).toBe("Orders"),
    );

    const response = setupPendingSearch();
    rerender({ q: "or" });

    expect(result.current).toMatchObject({
      isLoading: false,
      isFetching: true,
      error: undefined,
    });
    expect(result.current.data?.data[0].name).toBe("Orders");

    response.resolve({ data: [], total: 0 });
    await waitFor(() => expect(result.current.data?.data).toEqual([]));
  });

  it("should keep the error of the last search while a new one runs, and not bring back earlier results", async () => {
    setupSearchEndpoints([createMockSearchResult({ name: "Orders" })]);
    const { result, rerender } = setup();
    await waitFor(() => expect(result.current.data).toBeDefined());

    setupSearchErrorEndpoint({ status: 503, message: ERROR.data });
    rerender({ q: "ox" });
    await waitFor(() => expect(result.current.error).toMatchObject(ERROR));
    expect(result.current.data).toBeUndefined();

    const response = setupPendingSearch();
    rerender({ q: "oxy" });
    await waitFor(() => expect(result.current.isFetching).toBe(true));
    // A re-render while the search runs must not bring them back either.
    rerender({ q: "oxy" });
    expect(result.current).toMatchObject({ isLoading: false, error: ERROR });
    expect(result.current.data).toBeUndefined();

    response.resolve({
      data: [createMockSearchResult({ name: "Oxygen" })],
      total: 1,
    });
    await waitFor(() =>
      expect(result.current.data?.data[0].name).toBe("Oxygen"),
    );
    expect(result.current.error).toBeUndefined();
  });

  it("should not bring back results from before a failure once the search is cleared and typed again", async () => {
    setupSearchEndpoints([createMockSearchResult({ name: "Orders" })]);
    const { result, rerender } = setup();
    await waitFor(() => expect(result.current.data).toBeDefined());

    setupSearchErrorEndpoint({ status: 503, message: ERROR.data });
    rerender({ q: "ox" });
    await waitFor(() => expect(result.current.error).toMatchObject(ERROR));

    rerender({ q: "" });
    expect(result.current.error).toBeUndefined();
    expect(result.current.data).toBeUndefined();

    const response = setupPendingSearch();
    rerender({ q: "p" });
    await waitFor(() => expect(result.current.isFetching).toBe(true));
    expect(result.current.data).toBeUndefined();

    response.resolve({
      data: [createMockSearchResult({ name: "People" })],
      total: 1,
    });
    await waitFor(() =>
      expect(result.current.data?.data[0].name).toBe("People"),
    );
  });

  it("should not report loading again after a first search that failed", async () => {
    setupSearchErrorEndpoint({ status: 503, message: ERROR.data });
    const { result, rerender } = setup();
    await waitFor(() => expect(result.current.error).toMatchObject(ERROR));

    const response = setupPendingSearch();
    rerender({ q: "or" });

    expect(result.current).toMatchObject({
      isLoading: false,
      isFetching: true,
      error: ERROR,
    });

    response.resolve({ data: [], total: 0 });
    await waitFor(() => expect(result.current.error).toBeUndefined());
  });
});
