import userEvent from "@testing-library/user-event";
import { Suspense, startTransition } from "react";

import { setupUsersEndpoints } from "__support__/server-mocks";
import {
  act,
  fireEvent,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  within,
} from "__support__/ui";
import { defer } from "metabase/utils/promise";

import { SelectionProvider } from "../../contexts/SelectionContext";
import type { RootNode, TableNode } from "../types";

import { TablePickerTreeTable } from "./TablePickerTreeTable";

const databaseId = 1;
const schemaName = "PUBLIC";
const table = (tableId: number, label: string): TableNode => ({
  type: "table",
  label,
  key: `table:${tableId}`,
  value: { databaseId, schemaName, tableId },
  children: [],
});
const orders = table(1, "Orders");
const products = table(2, "Products");
const accounts = table(3, "Accounts");
const tree = (children: TableNode[]): RootNode => ({
  type: "root",
  key: "root",
  label: "",
  value: {},
  children: [
    {
      type: "database",
      key: "db:1",
      label: "Data",
      value: { databaseId },
      children: [
        {
          type: "schema",
          key: "schema:1:PUBLIC",
          label: "PUBLIC",
          value: { databaseId, schemaName },
          children,
        },
      ],
    },
  ],
});

it("shift-selects the visible table range while a new row order is suspended", async () => {
  setupUsersEndpoints([]);
  mockGetBoundingClientRect({ width: 800, height: 500 });
  const unresolved = defer<void>();
  function PendingUpdate({ pending }: { pending: boolean }) {
    if (pending) {
      throw unresolved.promise;
    }
    return null;
  }
  const renderPicker = (pending: boolean) => (
    <SelectionProvider>
      <Suspense fallback="Loading tables">
        <TablePickerTreeTable
          tree={tree(
            pending
              ? [orders, { ...accounts, label: "Partner accounts" }, products]
              : [orders, products, accounts],
          )}
          path={{}}
          isLibraryEnabled={false}
          isExpanded={() => true}
          onToggle={() => {}}
        />
        <PendingUpdate pending={pending} />
      </Suspense>
    </SelectionProvider>
  );
  const { rerender } = renderWithProviders(renderPicker(false));
  const checkbox = (name: string) =>
    within(screen.getByRole("row", { name: new RegExp(name) })).getByRole(
      "checkbox",
    );
  await userEvent.click(checkbox("Orders"));
  expect(checkbox("Orders")).toBeChecked();
  act(() => startTransition(() => rerender(renderPicker(true))));

  expect(screen.queryByText("Loading tables")).not.toBeInTheDocument();
  fireEvent.click(checkbox("Products"), { shiftKey: true });
  expect(checkbox("Products")).toBeChecked();
  expect(checkbox("Accounts")).not.toBeChecked();
});
