import userEvent from "@testing-library/user-event";
import { type Ref, createRef, useImperativeHandle, useState } from "react";

import {
  editPill,
  focusBar,
  getEditor,
  getPillTexts,
  getTiptapEditor,
  typeText,
} from "__support__/filter-bar";
import { setupDatabaseEndpoints } from "__support__/server-mocks";
import {
  act,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import { columnFinder } from "metabase-lib/test-helpers";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

import {
  createQuery,
  createQueryWithNumberFilter,
  createSummarizedQuery,
  findStringColumn,
  storeInitialState,
} from "../FilterPicker/test-utils";

import { QueryFilterBar } from "./QueryFilterBar";

type SetupOpts = {
  query?: Lib.Query;
};

type HostHandle = {
  setQuery: (query: Lib.Query) => void;
};

const setup = async ({ query = createQuery() }: SetupOpts = {}) => {
  const onChange = jest.fn<void, [Lib.Query]>();

  setupDatabaseEndpoints(createSampleDatabase());

  const hostRef = createRef<HostHandle>();

  const Wrapper = ({ ref }: { ref: Ref<HostHandle> }) => {
    const [currentQuery, setCurrentQuery] = useState(query);
    useImperativeHandle(ref, () => ({ setQuery: setCurrentQuery }));
    const handleChange = (newQuery: Lib.Query) => {
      setCurrentQuery(newQuery);
      onChange(newQuery);
    };
    const filterQuery = Lib.ensureFilterStage(currentQuery);
    return <QueryFilterBar query={filterQuery} onChange={handleChange} />;
  };

  renderWithProviders(<Wrapper ref={hostRef} />, { storeInitialState });
  await act(() => Promise.resolve());

  const getNewQuery = () => checkNotNull(onChange.mock.lastCall)[0];

  const sendQuery = (nextQuery: Lib.Query) =>
    act(async () => hostRef.current?.setQuery(nextQuery));

  return { getNewQuery, onChange, sendQuery };
};

const createQueryWithOpaqueFilters = (values: string[]) => {
  const query = createQuery();
  const column = findStringColumn(query);
  return values.reduce(
    (query, value) =>
      Lib.filter(
        query,
        0,
        Lib.stringFilterClause({
          operator: "contains",
          column,
          values: [value],
          options: { caseSensitive: true },
        }),
      ),
    query,
  );
};

const getFilterNames = (query: Lib.Query, stageIndex: number) =>
  Lib.filters(query, stageIndex).map(
    (filter) => Lib.displayInfo(query, stageIndex, filter).displayName,
  );

describe("QueryFilterBar", () => {
  it("shows a number operator as a math symbol", async () => {
    const { query } = createQueryWithNumberFilter({
      operator: "!=",
      values: [5],
    });
    await setup({ query });

    expect(getPillTexts()).toEqual(["Total≠5"]);
  });

  it("adds a filter typed by column, operator and value", async () => {
    const { getNewQuery } = await setup();
    await focusBar();

    await typeText("tax");
    await userEvent.keyboard("{Enter}");
    await typeText("greater than");
    await userEvent.keyboard("{Enter}");
    await typeText("5");
    await userEvent.keyboard("{Enter}");

    expect(getFilterNames(getNewQuery(), 0)).toEqual(["Tax is greater than 5"]);
  });

  it("does not add a number filter with a text value", async () => {
    const { onChange } = await setup();
    await focusBar();

    await typeText("tax");
    await userEvent.keyboard("{Enter}");
    await typeText("greater than");
    await userEvent.keyboard("{Enter}");
    await typeText("abc");
    await userEvent.keyboard("{Enter}");

    expect(onChange).not.toHaveBeenCalled();
  });

  it("puts a filter on a summary into the next stage", async () => {
    const { getNewQuery } = await setup({ query: createSummarizedQuery() });
    await focusBar();

    await typeText("count");
    await userEvent.click(screen.getByRole("option", { name: /Count$/ }));
    await typeText("greater than");
    await userEvent.keyboard("{Enter}");
    await typeText("5");
    await userEvent.keyboard("{Enter}");

    expect(getFilterNames(getNewQuery(), 1)).toEqual([
      "Count is greater than 5",
    ]);
  });

  it("opens the filter picker with the edited filter", async () => {
    await setup({ query: createQueryWithOpaqueFilters(["Gi", "Ba"]) });

    await editPill(0);

    expect(screen.getByText("Gi")).toBeInTheDocument();
    expect(screen.queryByText("Ba")).not.toBeInTheDocument();
  });

  it("adds a filter from the custom expression editor", async () => {
    const { getNewQuery } = await setup();
    await focusBar();

    await userEvent.click(screen.getByText("Custom expression"));
    const input = await screen.findByTestId("custom-expression-query-editor");
    await waitFor(() => expect(input).toHaveProperty("readOnly", false));
    await userEvent.type(input, "[[Total] > [[Discount]");
    await userEvent.tab();
    const button = screen.getByRole("button", { name: "Done" });
    await waitFor(() => expect(button).toBeEnabled());
    await userEvent.click(button);

    const [filter] = Lib.filters(getNewQuery(), 0);
    expect(Lib.displayInfo(getNewQuery(), 0, filter).displayName).toBe(
      "Total is greater than Discount",
    );
  });

  it("shows the filters of a query changed outside the bar", async () => {
    const { onChange, sendQuery } = await setup();

    const { query } = createQueryWithNumberFilter({
      operator: ">",
      values: [5],
    });
    await sendQuery(query);

    expect(getPillTexts()).toEqual(["Total>5"]);
    expect(onChange).not.toHaveBeenCalled();
  });

  it("shows the filters of a query that lost a stage outside the bar", async () => {
    const filterQuery = Lib.ensureFilterStage(createSummarizedQuery());
    const column = columnFinder(
      filterQuery,
      Lib.filterableColumns(filterQuery, 1),
    )(null, "count");
    const query = Lib.filter(
      filterQuery,
      1,
      Lib.numberFilterClause({ operator: ">", column, values: [5] }),
    );
    const { sendQuery } = await setup({ query });

    await sendQuery(createQuery());

    expect(getPillTexts()).toEqual([]);
  });

  it("keeps the typed parentheses after its own change", async () => {
    const { query } = createQueryWithNumberFilter({
      operator: ">",
      values: [5],
    });
    const { onChange } = await setup({ query });
    act(() => {
      const editor = getTiptapEditor();
      editor?.view.focus();
      editor?.commands.setTextSelection(editor.state.doc.content.size);
    });

    await typeText("and");
    await userEvent.keyboard("{Enter}");
    await typeText("(");
    await typeText("tax");
    await userEvent.keyboard("{Enter}");
    await typeText("greater than");
    await userEvent.keyboard("{Enter}");
    await typeText("5");
    await userEvent.keyboard("{Enter}");

    expect(onChange).toHaveBeenCalledTimes(1);
    expect(within(getEditor()).getByText("(")).toBeInTheDocument();
  });
});
