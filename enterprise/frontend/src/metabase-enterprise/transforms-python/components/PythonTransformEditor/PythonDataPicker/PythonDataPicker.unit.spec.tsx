import userEvent from "@testing-library/user-event";
import { useState } from "react";

import { setupTablesEndpoints } from "__support__/server-mocks";
import { act, renderWithProviders, screen, waitFor } from "__support__/ui";
import type { PythonTransformTableAliases } from "metabase-types/api";
import { createMockTable } from "metabase-types/api/mocks";

import { PythonDataPicker } from "./PythonDataPicker";

const DATABASE_ID = 17;

function PickerWithSource() {
  const [tables, setTables] = useState<PythonTransformTableAliases>([]);

  return (
    <PythonDataPicker
      database={DATABASE_ID}
      tables={tables}
      onChange={(_database, nextTables) => setTables(nextTables)}
    />
  );
}

describe("PythonDataPicker", () => {
  it("leaves an empty selector when the final source row is removed", async () => {
    setupTablesEndpoints([
      createMockTable({ db_id: DATABASE_ID, active: true }),
    ]);
    renderWithProviders(<PickerWithSource />);

    await userEvent.click(
      await screen.findByRole("button", { name: "Remove this table" }),
    );

    expect(
      screen.getByRole("button", { name: "Select a table…" }),
    ).toBeInTheDocument();
    expect(screen.getByPlaceholderText("Enter alias")).toHaveValue("");
  });

  it("does not move keyboard focus onto a different row's remove button", async () => {
    setupTablesEndpoints([
      createMockTable({ db_id: DATABASE_ID, active: true }),
    ]);
    renderWithProviders(<PickerWithSource />);

    const addTable = screen.getByRole("button", { name: /Add a table/ });
    await waitFor(() => expect(addTable).toBeEnabled());
    await userEvent.click(addTable);
    await userEvent.click(addTable);
    const removeButtons = screen.getAllByRole("button", {
      name: "Remove this table",
    });
    act(() => removeButtons[0].focus());

    await userEvent.keyboard("{Enter}{Enter}");

    expect(
      screen.getAllByRole("button", { name: "Remove this table" }),
    ).toHaveLength(2);
  });

  it("keeps unfinished source rows when the parent reflects the saved table list", async () => {
    setupTablesEndpoints([
      createMockTable({ db_id: DATABASE_ID, active: true }),
    ]);
    renderWithProviders(<PickerWithSource />);

    const addTable = screen.getByRole("button", { name: /Add a table/ });
    await waitFor(() => expect(addTable).toBeEnabled());
    await userEvent.click(addTable);
    const aliases = screen.getAllByPlaceholderText("Enter alias");
    expect(aliases).toHaveLength(2);

    await userEvent.type(aliases[1], "sales");
    await userEvent.tab();

    expect(screen.getAllByPlaceholderText("Enter alias")).toHaveLength(2);
    expect(screen.getByDisplayValue("sales")).toBeVisible();
  });
});
