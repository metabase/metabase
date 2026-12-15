import { act } from "@testing-library/react";

import { renderHookWithProviders } from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import type * as LibAnalysis from "metabase-lib/analysis";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { JsProductAnalysis } from "metabase-types/api";

import { findReturnedColumn } from "./columns";
import {
  ORDERS_EVENT_TABLE,
  createJsHabitAnalysis,
  getHabitDrill,
  getHabitQuery,
  getTableQuery,
} from "./test-utils";
import { decodeAnalysis, encodeAnalysis } from "./url-state";
import { useStoredAnalysis } from "./use-stored-analysis";

const PATH = "/product-analysis/new";
const SEARCH = "?kind=habit&table=1";

const getJsAnalysis = (changes: LibAnalysis.AnalysisChanges = {}) =>
  createJsHabitAnalysis(ORDERS_EVENT_TABLE, SAMPLE_PROVIDER, changes);

const SAVED = getJsAnalysis({ granularity: "week" });

const DRILL = getHabitDrill(
  getHabitQuery(ORDERS_EVENT_TABLE, SAMPLE_PROVIDER),
  6,
);

type SetupOpts = {
  hash?: string;
  savedAnalysis?: JsProductAnalysis;
};

const setup = ({ hash = "", savedAnalysis = SAVED }: SetupOpts = {}) => {
  const { result, router } = renderHookWithProviders(
    () =>
      useStoredAnalysis({ savedAnalysis, metadataProvider: SAMPLE_PROVIDER }),
    { withRouter: true, initialRoute: `${PATH}${SEARCH}${hash}` },
  );
  const testRouter = checkNotNull(router);
  const getHash = () => testRouter.location.hash.replace(/^#/, "");
  const getHashAnalysis = () => decodeAnalysis(getHash());
  return { result, router: testRouter, getHash, getHashAnalysis };
};

describe("useStoredAnalysis", () => {
  describe("before the saved analysis is known", () => {
    const setupUnknown = (hash: string) =>
      renderHookWithProviders(
        () =>
          useStoredAnalysis({
            savedAnalysis: undefined,
            metadataProvider: SAMPLE_PROVIDER,
          }),
        { withRouter: true, initialRoute: `${PATH}${SEARCH}${hash}` },
      );

    it("has no analysis, and counts a hash as a query change", () => {
      const { result } = setupUnknown(`#${encodeAnalysis(SAVED)}`);

      expect(result.current.analysis).toBeUndefined();
      expect(result.current.analysisInfo).toBeUndefined();
      expect(result.current.hasUnsavedChanges).toBe(false);
      expect(result.current.hasUnsavedQueryChanges).toBe(true);
    });

    it("counts no query change without a hash", () => {
      const { result } = setupUnknown("");

      expect(result.current.hasUnsavedQueryChanges).toBe(false);
    });
  });

  it("starts from the saved analysis, with no unsaved changes", () => {
    const { result, getHash } = setup();

    expect(result.current.analysisInfo?.granularity).toBe("week");
    expect(result.current.hasUnsavedChanges).toBe(false);
    expect(result.current.hasUnsavedQueryChanges).toBe(false);
    expect(getHash()).toBe("");
  });

  it("reads the analysis from the hash", () => {
    const { result } = setup({
      hash: `#${encodeAnalysis(getJsAnalysis({ granularity: "day" }))}`,
    });

    expect(result.current.analysisInfo?.granularity).toBe("day");
    expect(result.current.hasUnsavedChanges).toBe(true);
  });

  it("drops a hash that isn't an analysis", () => {
    const { result, getHash } = setup({ hash: "#not-an-analysis" });

    expect(result.current.analysisInfo?.granularity).toBe("week");
    expect(result.current.hasUnsavedChanges).toBe(false);
    expect(getHash()).toBe("");
  });

  it("drops a hash that holds the saved analysis", () => {
    const { result, getHash } = setup({ hash: `#${encodeAnalysis(SAVED)}` });

    expect(result.current.hasUnsavedChanges).toBe(false);
    expect(getHash()).toBe("");
  });

  it("writes each change to the hash, keeping the path and query string", () => {
    const { result, router, getHashAnalysis } = setup();

    act(() => result.current.onChangeAnalysis({ granularity: "day" }));
    act(() => result.current.onChangeAnalysis({ "habit.values": "percent" }));

    expect(result.current.analysisInfo).toMatchObject({
      granularity: "day",
      "habit.values": "percent",
    });
    expect(getHashAnalysis()).toEqual(
      getJsAnalysis({ granularity: "day", "habit.values": "percent" }),
    );
    expect(router.location.pathname).toBe(PATH);
    expect(router.location.search).toBe(SEARCH);
  });

  it("steps through changes with browser back and forward", () => {
    const { result, router, getHash } = setup();

    act(() => result.current.onChangeAnalysis({ granularity: "day" }));
    act(() => result.current.onChangeAnalysis({ "habit.values": "percent" }));

    act(() => router.back());
    expect(result.current.analysisInfo).toMatchObject({
      granularity: "day",
      "habit.values": "count",
    });

    act(() => router.back());
    expect(result.current.analysisInfo?.granularity).toBe("week");
    expect(getHash()).toBe("");

    act(() => router.forward());
    act(() => router.forward());
    expect(result.current.analysisInfo).toMatchObject({
      granularity: "day",
      "habit.values": "percent",
    });
  });

  it("doesn't add a history entry for a change that changes nothing", () => {
    const { result, router } = setup();

    act(() => result.current.onChangeAnalysis({ granularity: "day" }));
    act(() => result.current.onChangeAnalysis({ granularity: "day" }));

    act(() => router.back());
    expect(result.current.analysisInfo?.granularity).toBe("week");
  });

  it("counts a change to the query as an unsaved query change", () => {
    const { result } = setup();

    act(() => result.current.onChangeAnalysis({ granularity: "day" }));

    expect(result.current.hasUnsavedChanges).toBe(true);
    expect(result.current.hasUnsavedQueryChanges).toBe(true);
  });

  it.each<[string, LibAnalysis.AnalysisChanges]>([
    ["chart settings", { "display.settings": { "graph.show_values": true } }],
    ["colors", { "display.colors": { series: "#EF8C8C" } }],
  ])(
    "counts a change to the display's %s as unsaved, but not as a query change",
    (_description, changes) => {
      const { result } = setup();

      act(() => result.current.onChangeAnalysis(changes));

      expect(result.current.hasUnsavedChanges).toBe(true);
      expect(result.current.hasUnsavedQueryChanges).toBe(false);
    },
  );

  it("counts an event's new name as unsaved, but not as a query change", () => {
    const tableQuery = getTableQuery(SAMPLE_PROVIDER, ORDERS_EVENT_TABLE.id);
    const total = checkNotNull(findReturnedColumn(tableQuery, "TOTAL"));
    const conditions = Lib.filters(
      Lib.filter(
        tableQuery,
        -1,
        Lib.numberFilterClause({ operator: ">", column: total, values: [100] }),
      ),
      -1,
    );
    const { result } = setup({
      savedAnalysis: getJsAnalysis({
        "habit.active": { name: null, conditions },
      }),
    });

    act(() =>
      result.current.onChangeAnalysis({
        "habit.active": { name: "Big orders", conditions },
      }),
    );

    expect(result.current.hasUnsavedChanges).toBe(true);
    expect(result.current.hasUnsavedQueryChanges).toBe(false);
  });

  it("counts a change the query can't be built with as a query change", () => {
    const { result } = setup();

    act(() => result.current.onChangeAnalysis({ date_range: "2026-04" }));

    expect(result.current.hasUnsavedQueryChanges).toBe(true);
  });

  it("counts a query change made alongside a display change", () => {
    const { result } = setup();

    act(() =>
      result.current.onChangeAnalysis({
        "display.colors": { series: "#EF8C8C" },
      }),
    );
    act(() => result.current.onChangeAnalysis({ granularity: "day" }));

    expect(result.current.hasUnsavedChanges).toBe(true);
    expect(result.current.hasUnsavedQueryChanges).toBe(true);
  });

  it("clears the hash when a change goes back to the saved analysis", () => {
    const { result, getHash } = setup();

    act(() => result.current.onChangeAnalysis({ granularity: "day" }));
    act(() => result.current.onChangeAnalysis({ granularity: "week" }));

    expect(result.current.hasUnsavedChanges).toBe(false);
    expect(getHash()).toBe("");
  });

  it("keeps a drill in the hash, without it being an unsaved change", () => {
    const { result, getHashAnalysis } = setup();

    act(() => result.current.onChangeAnalysis({ drill: DRILL }));

    expect(result.current.analysisInfo?.drill).toEqual(DRILL);
    expect(result.current.hasUnsavedChanges).toBe(false);
    expect(result.current.hasUnsavedQueryChanges).toBe(false);
    expect(getHashAnalysis()).toEqual(
      getJsAnalysis({ granularity: "week", drill: DRILL }),
    );
  });

  it("clears the hash when the drill is cleared and the rest is saved", () => {
    const { result, getHash } = setup();

    act(() => result.current.onChangeAnalysis({ drill: DRILL }));
    act(() => result.current.onChangeAnalysis({ drill: null }));

    expect(result.current.hasUnsavedChanges).toBe(false);
    expect(getHash()).toBe("");
  });

  it("counts a change made alongside a drill", () => {
    const { result } = setup();

    act(() => result.current.onChangeAnalysis({ drill: DRILL }));
    act(() => result.current.onChangeAnalysis({ granularity: "day" }));

    expect(result.current.hasUnsavedChanges).toBe(true);
  });

  it("discards the unsaved changes, and browser back brings them back", () => {
    const { result, router, getHash } = setup();
    act(() => result.current.onChangeAnalysis({ granularity: "day" }));
    expect(result.current.hasUnsavedChanges).toBe(true);

    act(() => result.current.onDiscardChanges());

    expect(getHash()).toBe("");
    expect(result.current.analysisInfo?.granularity).toBe("week");
    expect(result.current.hasUnsavedChanges).toBe(false);

    act(() => router.back());
    expect(result.current.analysisInfo?.granularity).toBe("day");
    expect(result.current.hasUnsavedChanges).toBe(true);
  });

  it("adds no history entry when there's nothing to discard", () => {
    const { result, router } = setup();
    const navigate = jest.spyOn(router, "navigate");

    act(() => result.current.onDiscardChanges());

    expect(navigate).not.toHaveBeenCalled();
  });
});
