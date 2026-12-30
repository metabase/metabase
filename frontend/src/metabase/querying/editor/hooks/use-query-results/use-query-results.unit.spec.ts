import fetchMock from "fetch-mock";
import { useState } from "react";

import { createMockMetadata } from "__support__/metadata";
import { setupCardDataset } from "__support__/server-mocks";
import { act, renderHookWithProviders, waitFor } from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type {
  Dataset,
  DatasetQuery,
  ParameterValuesMap,
} from "metabase-types/api";
import { createMockDataset } from "metabase-types/api/mocks";

import type { QueryEditorUiState, SelectionRange } from "../../types";

import { useQueryResults } from "./use-query-results";

const NATIVE_QUERY = Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
  query: "SELECXT 1",
});

const MULTILINE_NATIVE_QUERY = Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
  query: "SELECT ID\nFROM ORDERS\nLIMIT 1",
});

const FIRST_TWO_LINES_RANGE: SelectionRange = {
  start: { row: 0, column: 0 },
  end: { row: 1, column: 11 },
};

const FIRST_LINE_RANGE: SelectionRange = {
  start: { row: 0, column: 0 },
  end: { row: 0, column: 9 },
};

const CURSOR_RANGE: SelectionRange = {
  start: { row: 2, column: 0 },
  end: { row: 2, column: 0 },
};

const ERROR_DATASET = createMockDataset({
  error: 'ERROR: syntax error at or near "SELECXT"',
  error_type: "invalid-query",
  status: "failed",
});

type SetupOpts = {
  query?: DatasetQuery;
  parameterValues?: ParameterValuesMap;
  selectionRange?: SelectionRange[];
  mockResponse: { status?: number; dataset?: Dataset };
  onChangeUiState: (uiState: QueryEditorUiState) => void;
  transformRunQuery?: (query: DatasetQuery) => Promise<DatasetQuery>;
};

function setup({
  query = NATIVE_QUERY,
  parameterValues,
  selectionRange = [],
  mockResponse,
  onChangeUiState,
  transformRunQuery,
}: SetupOpts) {
  setupCardDataset({
    status: mockResponse.status,
    dataset: mockResponse.dataset,
  });

  const question = Question.create({
    dataset_query: query,
    metadata: createMockMetadata(),
    parameterValues,
  });

  const initialUiState = createUiState(selectionRange);

  const { result, unmount } = renderHookWithProviders(
    () =>
      useQueryResults(
        question,
        initialUiState,
        onChangeUiState,
        undefined,
        transformRunQuery,
      ),
    {},
  );

  return { result, unmount, onChangeUiState };
}

type SetupWithUiStateOpts = {
  selectionRange: SelectionRange[];
};

function setupWithUiState({ selectionRange }: SetupWithUiStateOpts) {
  setupCardDataset({ dataset: createMockDataset() });

  const question = Question.create({
    dataset_query: MULTILINE_NATIVE_QUERY,
    metadata: createMockMetadata(),
  });

  const { result } = renderHookWithProviders(() => {
    const [uiState, setUiState] = useState(() => createUiState(selectionRange));
    const queryResults = useQueryResults(question, uiState, setUiState);
    const setSelectionRange = (newSelectionRange: SelectionRange[]) =>
      setUiState((prevUiState) => ({
        ...prevUiState,
        selectionRange: newSelectionRange,
      }));
    return { ...queryResults, uiState, setSelectionRange };
  }, {});

  return { result };
}

function createUiState(selectionRange: SelectionRange[]): QueryEditorUiState {
  return {
    lastRunResult: null,
    lastRunQuery: null,
    selectionRange,
    modalSnippet: null,
    modalType: null,
    sidebarType: null,
  };
}

describe("useQueryResults", () => {
  it("should propagate a successful dataset result", async () => {
    const successDataset = createMockDataset();
    const onChangeUiState = jest.fn();
    const { result } = setup({
      mockResponse: { dataset: successDataset },
      onChangeUiState,
    });

    await act(async () => {
      await result.current.runQuery();
    });

    await waitFor(() => {
      expect(onChangeUiState).toHaveBeenCalled();
    });

    const call = onChangeUiState.mock.calls[0][0];
    expect(call.lastRunResult).toEqual(successDataset);
    expect(call.lastRunQuery).toEqual(NATIVE_QUERY);
  });

  it("should propagate error.data as lastRunResult when the API returns a 400", async () => {
    const onChangeUiState = jest.fn();
    const { result } = setup({
      onChangeUiState,
      mockResponse: { status: 400, dataset: ERROR_DATASET },
    });

    await act(async () => {
      await result.current.runQuery();
    });

    await waitFor(() => {
      expect(onChangeUiState).toHaveBeenCalled();
    });

    const call = onChangeUiState.mock.calls[0][0];
    expect(call.lastRunResult).toEqual(ERROR_DATASET);
    expect(call.lastRunResult.error).toBe(
      'ERROR: syntax error at or near "SELECXT"',
    );
    expect(call.lastRunQuery).toEqual(NATIVE_QUERY);
  });

  it("should run only selected text", async () => {
    const onChangeUiState = jest.fn<void, [QueryEditorUiState]>();
    const { result } = setup({
      query: MULTILINE_NATIVE_QUERY,
      selectionRange: [
        { start: { row: 0, column: 0 }, end: { row: 1, column: 11 } },
      ],
      mockResponse: { dataset: createMockDataset() },
      onChangeUiState,
    });

    await act(async () => {
      await result.current.runQuery();
    });

    const selectedQuery = { stages: [{ native: "SELECT ID\nFROM ORDERS" }] };
    expect(getRunRequestBody()).toMatchObject(selectedQuery);
    expect(onChangeUiState).toHaveBeenCalledTimes(1);
    expect(onChangeUiState.mock.calls[0][0].lastRunQuery).toMatchObject(
      selectedQuery,
    );
  });

  it("should run all selected ranges joined in order", async () => {
    const { result } = setup({
      query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
        query: "SELECT ID, USER_ID FROM ORDERS",
      }),
      selectionRange: [
        { start: { row: 0, column: 0 }, end: { row: 0, column: 9 } },
        { start: { row: 0, column: 18 }, end: { row: 0, column: 30 } },
      ],
      mockResponse: { dataset: createMockDataset() },
      onChangeUiState: jest.fn<void, [QueryEditorUiState]>(),
    });

    await act(async () => {
      await result.current.runQuery();
    });

    expect(getRunRequestBody()).toMatchObject({
      stages: [{ native: "SELECT ID FROM ORDERS" }],
    });
  });

  it("should run whole query when selection is empty", async () => {
    const { result } = setup({
      query: MULTILINE_NATIVE_QUERY,
      selectionRange: [
        { start: { row: 1, column: 4 }, end: { row: 1, column: 4 } },
      ],
      mockResponse: { dataset: createMockDataset() },
      onChangeUiState: jest.fn<void, [QueryEditorUiState]>(),
    });

    await act(async () => {
      await result.current.runQuery();
    });

    expect(getRunRequestBody()).toMatchObject({
      stages: [{ native: "SELECT ID\nFROM ORDERS\nLIMIT 1" }],
    });
  });

  it("should keep parameter values when running selected text", async () => {
    const { result } = setup({
      query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
        query: "SELECT {{x}} AS X\nFROM ORDERS",
        templateTags: {
          x: { type: "text", id: "x-tag-id", name: "x", "display-name": "X" },
        },
      }),
      parameterValues: { "x-tag-id": "5" },
      selectionRange: [
        { start: { row: 0, column: 0 }, end: { row: 0, column: 17 } },
      ],
      mockResponse: { dataset: createMockDataset() },
      onChangeUiState: jest.fn<void, [QueryEditorUiState]>(),
    });

    await act(async () => {
      await result.current.runQuery();
    });

    expect(getRunRequestBody()).toMatchObject({
      stages: [{ native: "SELECT {{x}} AS X" }],
      parameters: [
        { value: ["5"], target: ["variable", ["template-tag", "x"]] },
      ],
    });
  });

  it("should run whole query when selection is cleared while run is pending", async () => {
    const { result } = setupWithUiState({
      selectionRange: [FIRST_TWO_LINES_RANGE],
    });

    let pendingRun = Promise.resolve();
    act(() => {
      pendingRun = result.current.runQuery();
    });
    act(() => result.current.setSelectionRange([CURSOR_RANGE]));
    expect(result.current.uiState.lastRunResult).toBeNull();
    await act(async () => {
      await pendingRun;
    });

    expect(getRunRequestBody()).toMatchObject({
      stages: [{ native: "SELECT ID\nFROM ORDERS" }],
    });

    await act(async () => {
      await result.current.runQuery();
    });

    expect(getRunRequestBody()).toMatchObject({
      stages: [{ native: "SELECT ID\nFROM ORDERS\nLIMIT 1" }],
    });
  });

  it("should run selected text when text is selected while run is pending", async () => {
    const { result } = setupWithUiState({ selectionRange: [CURSOR_RANGE] });

    let pendingRun = Promise.resolve();
    act(() => {
      pendingRun = result.current.runQuery();
    });
    act(() => result.current.setSelectionRange([FIRST_LINE_RANGE]));
    expect(result.current.uiState.lastRunResult).toBeNull();
    await act(async () => {
      await pendingRun;
    });

    expect(getRunRequestBody()).toMatchObject({
      stages: [{ native: "SELECT ID\nFROM ORDERS\nLIMIT 1" }],
    });

    await act(async () => {
      await result.current.runQuery();
    });

    expect(getRunRequestBody()).toMatchObject({
      stages: [{ native: "SELECT ID" }],
    });
  });

  describe("transformRunQuery", () => {
    const TRANSFORMED_QUERY = Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
      query: "SELECT 2",
    });

    it("sends the transformed query, keeps the query it was given as the last run, and is running while it waits", async () => {
      let finishTransform: (query: DatasetQuery) => void = () => undefined;
      const transformRunQuery = jest.fn(
        () =>
          new Promise<DatasetQuery>((resolve) => {
            finishTransform = resolve;
          }),
      );
      const onChangeUiState = jest.fn<void, [QueryEditorUiState]>();
      const { result } = setup({
        mockResponse: { dataset: createMockDataset() },
        onChangeUiState,
        transformRunQuery,
      });

      let pendingRun = Promise.resolve();
      act(() => {
        pendingRun = result.current.runQuery();
      });
      expect(result.current.isRunning).toBe(true);
      expect(transformRunQuery).toHaveBeenCalledWith(NATIVE_QUERY);

      await act(async () => {
        finishTransform(TRANSFORMED_QUERY);
        await pendingRun;
      });

      expect(getRunRequestBody()).toMatchObject({
        stages: [{ native: "SELECT 2" }],
      });
      expect(onChangeUiState.mock.calls[0][0].lastRunQuery).toEqual(
        NATIVE_QUERY,
      );
      expect(result.current.isRunning).toBe(false);
    });

    it.each([
      {
        name: "cancelled",
        stop: ({ result }: ReturnType<typeof setup>) =>
          act(() => result.current.cancelQuery()),
      },
      {
        name: "unmounted",
        stop: ({ unmount }: ReturnType<typeof setup>) => unmount(),
      },
    ])("runs nothing when $name while it waits", async ({ stop }) => {
      let finishTransform: (query: DatasetQuery) => void = () => undefined;
      const onChangeUiState = jest.fn<void, [QueryEditorUiState]>();
      const hook = setup({
        mockResponse: { dataset: createMockDataset() },
        onChangeUiState,
        transformRunQuery: () =>
          new Promise<DatasetQuery>((resolve) => {
            finishTransform = resolve;
          }),
      });

      let pendingRun = Promise.resolve();
      act(() => {
        pendingRun = hook.result.current.runQuery();
      });
      expect(hook.result.current.isRunning).toBe(true);
      stop(hook);
      await act(async () => {
        finishTransform(TRANSFORMED_QUERY);
        await pendingRun;
      });

      expect(
        fetchMock.callHistory.calls("path:/api/dataset", { method: "POST" }),
      ).toHaveLength(0);
      expect(onChangeUiState).not.toHaveBeenCalled();
    });

    it("is not running once it is cancelled while it waits", async () => {
      const { result } = setup({
        mockResponse: { dataset: createMockDataset() },
        onChangeUiState: jest.fn<void, [QueryEditorUiState]>(),
        transformRunQuery: () => new Promise<DatasetQuery>(() => undefined),
      });

      act(() => {
        result.current.runQuery();
      });
      expect(result.current.isRunning).toBe(true);
      act(() => result.current.cancelQuery());

      expect(result.current.isRunning).toBe(false);
    });

    it("runs nothing when the transform fails", async () => {
      const onChangeUiState = jest.fn<void, [QueryEditorUiState]>();
      const { result } = setup({
        mockResponse: { dataset: createMockDataset() },
        onChangeUiState,
        transformRunQuery: () => Promise.reject(new Error("no")),
      });

      await act(async () => {
        await result.current.runQuery();
      });

      expect(
        fetchMock.callHistory.calls("path:/api/dataset", { method: "POST" }),
      ).toHaveLength(0);
      expect(onChangeUiState.mock.calls[0][0]).toMatchObject({
        lastRunResult: null,
        lastRunQuery: NATIVE_QUERY,
      });
      expect(result.current.isRunning).toBe(false);
    });
  });
});

function getRunRequestBody(): unknown {
  const call = checkNotNull(
    fetchMock.callHistory.lastCall("path:/api/dataset", { method: "POST" }),
  );
  return JSON.parse(String(call.options.body));
}
