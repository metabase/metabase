import userEvent from "@testing-library/user-event";
import { useState } from "react";

import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { JsBreakoutClause } from "metabase-types/api";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import { getTableQuery } from "../../base-query";
import { getJsBreakout } from "../../test-utils";

import { BreakoutButton } from "./BreakoutButton";

const TABLE_QUERY = getTableQuery(SAMPLE_PROVIDER, ORDERS_ID);

const MISSING_FIELD_ID = 999999;

/** A breakout by a field the table's metadata doesn't have. */
const MISSING_COLUMN_BREAKOUT = Lib.toJsBreakoutClause(
  checkNotNull(
    Lib.fromJsBreakoutClause([
      "field",
      {
        "lib/uuid": "00000000-0000-0000-0000-000000000000",
        "base-type": "type/Text",
      },
      MISSING_FIELD_ID,
    ]),
  ),
);

type SetupOpts = {
  query?: Lib.Query;
  value?: JsBreakoutClause | null;
};

const setup = ({ query = TABLE_QUERY, value = null }: SetupOpts = {}) => {
  const onChange = jest.fn<void, [JsBreakoutClause | null]>();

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
    setup({ value: getJsBreakout(TABLE_QUERY, "Created At", "month") });

    expect(
      screen.getByRole("button", { name: "By Created At: Month" }),
    ).toBeInTheDocument();
  });

  it("checks the stored breakout's column in the picker", async () => {
    setup({ value: getJsBreakout(TABLE_QUERY, "Tax") });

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
      value: getJsBreakout(TABLE_QUERY, "Total"),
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
    const { onChange } = setup({ value: getJsBreakout(TABLE_QUERY, "Tax") });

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
      value: getJsBreakout(TABLE_QUERY, "Product → Category"),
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
