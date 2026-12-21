import userEvent from "@testing-library/user-event";
import { useState } from "react";

import { createMockMetadata } from "__support__/metadata";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import {
  SAMPLE_PROVIDER,
  createMetadataProvider,
} from "metabase-lib/test-helpers";
import { createMockField } from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  createOrdersTable,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { getBreakoutClause, getTableQuery } from "../../test-utils";

import { BreakoutButton } from "./BreakoutButton";

const TABLE_QUERY = getTableQuery(SAMPLE_PROVIDER, ORDERS_ID);

/** A breakout by a column that `TABLE_QUERY`'s table no longer has. */
const MISSING_COLUMN_BREAKOUT = getBreakoutClause(
  getTableQuery(
    createMetadataProvider({
      metadata: createMockMetadata({
        databases: [
          createSampleDatabase({
            tables: [
              createOrdersTable({
                fields: [
                  createMockField({
                    id: 999999,
                    table_id: ORDERS_ID,
                    name: "PLAN",
                    display_name: "Plan",
                    base_type: "type/Text",
                  }),
                ],
              }),
            ],
          }),
        ],
      }),
    }),
    ORDERS_ID,
  ),
  "Plan",
);

type SetupOpts = {
  query?: Lib.Query;
  value?: Lib.BreakoutClause | null;
};

const setup = ({ query = TABLE_QUERY, value = null }: SetupOpts = {}) => {
  const onChange = jest.fn<void, [Lib.BreakoutClause | null]>();

  const StatefulBreakoutButton = () => {
    const [breakout, setBreakout] = useState(value);
    return (
      <BreakoutButton
        query={query}
        value={breakout}
        onChange={(newValue) => {
          onChange(newValue);
          setBreakout(newValue);
        }}
      />
    );
  };

  renderWithProviders(<StatefulBreakoutButton />);
  return { onChange };
};

describe("BreakoutButton", () => {
  it("breaks out by a column of a linked table", async () => {
    const { onChange } = setup();

    await userEvent.click(screen.getByRole("button", { name: "Break out" }));
    await userEvent.click(await screen.findByText("Product"));
    await userEvent.click(await screen.findByText("Category"));

    expect(
      await screen.findByRole("button", { name: "By Product → Category" }),
    ).toBeInTheDocument();
    expect(onChange).toHaveBeenCalledTimes(1);
  });

  it("shows the column of a stored breakout, with its bucket", () => {
    setup({ value: getBreakoutClause(TABLE_QUERY, "Created At", "month") });

    expect(
      screen.getByRole("button", { name: "By Created At: Month" }),
    ).toBeInTheDocument();
  });

  it("checks the stored breakout's column in the picker", async () => {
    setup({ value: getBreakoutClause(TABLE_QUERY, "Tax") });

    await userEvent.click(screen.getByRole("button", { name: "By Tax" }));

    expect(await screen.findByRole("option", { name: /Tax/ })).toHaveAttribute(
      "aria-selected",
      "true",
    );
    expect(screen.getByRole("option", { name: /Total/ })).toHaveAttribute(
      "aria-selected",
      "false",
    );
  });

  it("checks only the stored breakout's column of a query that breaks out by another", async () => {
    const taxColumn = checkNotNull(
      Lib.breakoutableColumns(TABLE_QUERY, -1).find(
        (column) =>
          Lib.displayInfo(TABLE_QUERY, -1, column).longDisplayName === "Tax",
      ),
    );
    setup({
      query: Lib.breakout(TABLE_QUERY, -1, taxColumn),
      value: getBreakoutClause(TABLE_QUERY, "Total"),
    });

    await userEvent.click(screen.getByRole("button", { name: "By Total" }));

    expect(
      await screen.findByRole("option", { name: /Total/ }),
    ).toHaveAttribute("aria-selected", "true");
    expect(screen.getByRole("option", { name: /Tax/ })).toHaveAttribute(
      "aria-selected",
      "false",
    );
  });

  it("closes the picker when the stored breakout's column is picked again", async () => {
    const { onChange } = setup({
      value: getBreakoutClause(TABLE_QUERY, "Tax"),
    });

    await userEvent.click(screen.getByRole("button", { name: "By Tax" }));
    await userEvent.click(await screen.findByText("Tax"));

    await waitFor(() =>
      expect(
        screen.queryByRole("option", { name: /Tax/ }),
      ).not.toBeInTheDocument(),
    );
    expect(onChange).not.toHaveBeenCalled();
  });

  it("removes the breakout", async () => {
    const { onChange } = setup({
      value: getBreakoutClause(TABLE_QUERY, "Product → Category"),
    });

    await userEvent.click(
      screen.getByRole("button", { name: "Remove breakout" }),
    );

    expect(onChange).toHaveBeenCalledWith(null);
    expect(
      screen.getByRole("button", { name: "Break out" }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Remove breakout" }),
    ).not.toBeInTheDocument();
  });

  it("can remove a breakout whose column is gone", async () => {
    const { onChange } = setup({ value: MISSING_COLUMN_BREAKOUT });

    await userEvent.click(
      screen.getByRole("button", { name: "Remove breakout" }),
    );

    expect(onChange).toHaveBeenCalledWith(null);
  });
});
