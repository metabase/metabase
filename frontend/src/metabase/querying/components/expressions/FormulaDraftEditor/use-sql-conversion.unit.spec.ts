import { act, renderHook } from "@testing-library/react";

import * as Analytics from "metabase/analytics";
import {
  DiagnosticError,
  diagnoseAndCompile,
} from "metabase/querying/expressions";
import { defer } from "metabase/utils/promise";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { ORDERS_ID, PRODUCTS_ID } from "metabase-types/api/mocks/presets";

import { convertSqlToExpression } from "./sql-conversion";
import { useSqlConversion } from "./use-sql-conversion";

const JOIN_CASE = `CASE WHEN products.category IN ('Gadget', 'Widget') THEN 'Gizmo-like'
    WHEN discount IS NULL THEN 'No discount applied'
    ELSE 'Something else entirely here' END`;

const RUN_ERROR = new DiagnosticError("Unknown column: products.category");

function createOrdersQuery({ withProducts = true } = {}) {
  return Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        joins: withProducts
          ? [
              {
                source: { type: "table", id: PRODUCTS_ID },
                strategy: "left-join",
                conditions: [
                  {
                    operator: "=",
                    left: { type: "column", name: "PRODUCT_ID" },
                    right: { type: "column", name: "ID" },
                  },
                ],
              },
            ]
          : [],
      },
    ],
  });
}

/** Builds an equal query as a new object, as the notebook does when it renders again. */
function rebuild(query: Lib.Query) {
  return Lib.fromJsQuery(SAMPLE_PROVIDER, Lib.toJsQuery(query));
}

function getColumnNames(query: Lib.Query) {
  return Lib.expressionableColumns(query, 0).map(
    (column) => Lib.displayInfo(query, 0, column).longDisplayName,
  );
}

type HookProps = { source: string; query: Lib.Query; isCodeMode?: boolean };

function setup({ source = JOIN_CASE } = {}) {
  const initialQuery = createOrdersQuery();
  const converted = convertSqlToExpression(
    source,
    getColumnNames(initialQuery),
  );
  const formatting = defer<string | null>();
  const formatIfValid = jest.fn<Promise<string | null>, [string]>(
    () => formatting.promise,
  );
  const onSourceChange = jest.fn<void, [string]>();
  const onChoose = jest.fn<void, []>();
  const initialProps: HookProps = { source, query: initialQuery };

  const { result, rerender } = renderHook(
    ({ source, query, isCodeMode = true }: HookProps) => {
      const availableColumns = Lib.expressionableColumns(query, 0);
      return useSqlConversion({
        draft: {
          location: "notebook_custom_column",
          source,
          error: RUN_ERROR,
          compile: (source: string) =>
            diagnoseAndCompile({
              source,
              expressionMode: "expression",
              query,
              stageIndex: 0,
              availableColumns,
            }),
          formatIfValid,
          onSourceChange,
        },
        isEnabled: isCodeMode,
        query,
        stageIndex: 0,
        availableColumns,
        onChoose,
      });
    },
    { initialProps },
  );

  async function openReview() {
    await act(async () => {
      formatting.resolve(converted);
      await result.current.convert();
    });
  }

  return {
    result,
    rerender,
    initialQuery,
    converted,
    formatting,
    openReview,
    onSourceChange,
  };
}

describe("useSqlConversion", () => {
  it("doesn't insert a small conversion that finishes formatting after the draft has changed", async () => {
    const source = "discount IS NULL";
    const { result, rerender, initialQuery, formatting, onSourceChange } =
      setup({ source });
    expect(result.current.hint).toEqual({ canConvert: true });

    let conversion: Promise<void> | undefined;
    act(() => {
      conversion = result.current.convert();
    });
    rerender({ source: `${source} OR`, query: initialQuery });
    await act(async () => {
      formatting.resolve("isNull([Discount])");
      await conversion;
    });

    expect(onSourceChange).not.toHaveBeenCalled();
  });

  it("doesn't insert a small conversion that finishes formatting after its column is gone", async () => {
    const source = "products.category IS NULL";
    const { result, rerender, converted, formatting, onSourceChange } = setup({
      source,
    });
    expect(converted).toBe("isNull([Products → Category])");

    let conversion: Promise<void> | undefined;
    act(() => {
      conversion = result.current.convert();
    });
    rerender({ source, query: createOrdersQuery({ withProducts: false }) });
    await act(async () => {
      formatting.resolve(converted);
      await conversion;
    });

    expect(onSourceChange).not.toHaveBeenCalled();
  });

  it("converts and tracks once when the user clicks twice before the formatting ends", async () => {
    const trackSimpleEvent = jest
      .spyOn(Analytics, "trackSimpleEvent")
      .mockClear();
    const { result, converted, formatting, onSourceChange } = setup({
      source: "discount IS NULL",
    });

    await act(async () => {
      const conversions = [result.current.convert(), result.current.convert()];
      formatting.resolve(converted);
      await Promise.all(conversions);
    });

    expect(onSourceChange).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent.mock.calls).toEqual([
      [
        {
          event: "custom_expression_sql_conversion_offered",
          triggered_from: "notebook_custom_column",
        },
      ],
      [
        {
          event: "custom_expression_sql_conversion_completed",
          triggered_from: "notebook_custom_column",
          result: "converted",
        },
      ],
    ]);
  });

  it("drops a review when the draft changes, and doesn't show it again for the same text", async () => {
    const { result, rerender, initialQuery, converted, openReview } = setup();

    await openReview();
    expect(result.current.review).toEqual({
      original: JOIN_CASE,
      converted,
      proposed: converted,
      acceptError: null,
    });

    rerender({ source: "", query: initialQuery });
    expect(result.current.review).toBeNull();
    rerender({ source: JOIN_CASE, query: initialQuery });
    expect(result.current.review).toBeNull();
  });

  it("drops a review when the editor leaves code mode", async () => {
    const { result, rerender, initialQuery, openReview } = setup();

    await openReview();
    rerender({ source: JOIN_CASE, query: initialQuery, isCodeMode: false });
    rerender({ source: JOIN_CASE, query: initialQuery, isCodeMode: true });

    expect(result.current.review).toBeNull();
  });

  it("keeps a review when an equal query renders again", async () => {
    const { result, rerender, initialQuery, converted, openReview } = setup();

    await openReview();
    rerender({ source: JOIN_CASE, query: rebuild(initialQuery) });

    expect(result.current.review?.proposed).toBe(converted);
  });

  it("drops an unedited review when the query loses a column of the conversion, so Accept keeps the original", async () => {
    const { result, rerender, openReview, onSourceChange } = setup();

    await openReview();
    rerender({
      source: JOIN_CASE,
      query: createOrdersQuery({ withProducts: false }),
    });
    expect(result.current.review).toBeNull();

    act(() => result.current.accept());
    expect(onSourceChange).not.toHaveBeenCalled();
  });

  it("keeps a review that the user has edited when the query changes", async () => {
    const { result, rerender, openReview, onSourceChange } = setup();

    await openReview();
    act(() => result.current.changeProposed('"Edited"'));
    rerender({
      source: JOIN_CASE,
      query: createOrdersQuery({ withProducts: false }),
    });
    act(() => result.current.accept());

    expect(onSourceChange).toHaveBeenCalledWith('"Edited"');
  });

  it.each(["bogus(", ""])(
    "keeps the review with an error when Accept finds that the proposal %p doesn't compile, until the next edit",
    async (proposal) => {
      const { result, openReview, onSourceChange } = setup();

      await openReview();
      act(() => result.current.changeProposed(proposal));
      act(() => result.current.accept());

      expect(onSourceChange).not.toHaveBeenCalled();
      expect(result.current.review?.proposed).toBe(proposal);
      expect(result.current.review?.acceptError).toEqual(expect.any(String));

      act(() => result.current.changeProposed('"Fixed"'));
      expect(result.current.review?.acceptError).toBeNull();
      act(() => result.current.accept());

      expect(onSourceChange).toHaveBeenCalledWith('"Fixed"');
      expect(result.current.review).toBeNull();
    },
  );

  it("doesn't accept an edited proposal that uses a removed join, and keeps the original on Reject", async () => {
    const { result, rerender, converted, openReview, onSourceChange } = setup();

    await openReview();
    act(() => result.current.changeProposed(`${converted}  `));
    rerender({
      source: JOIN_CASE,
      query: createOrdersQuery({ withProducts: false }),
    });
    act(() => result.current.accept());

    expect(result.current.review?.acceptError).toMatch(/Products/);
    expect(onSourceChange).not.toHaveBeenCalled();

    act(() => result.current.reject());
    expect(result.current.review).toBeNull();
    expect(onSourceChange).not.toHaveBeenCalled();
  });
});
