import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import { useState } from "react";

import {
  setupGroupsEndpoint,
  setupTableQueryMetadataEndpoint,
} from "__support__/server-mocks";
import { act, renderWithProviders, screen } from "__support__/ui";
import { defer } from "metabase/utils/promise";
import type { Table } from "metabase-types/api";
import { createMockField, createMockTable } from "metabase-types/api/mocks";

import {
  RlsDataSelector,
  type TableColumnSelection,
  createEmptyTableColumnSelection,
} from "./RlsDataSelector";

it("does not display the removed table's metadata while a remaining table loads", async () => {
  const orders = createMockTable({
    id: 1,
    display_name: "Orders",
    fields: [createMockField({ id: 11, display_name: "Order account" })],
  });
  const customers = createMockTable({
    id: 2,
    display_name: "Customers",
    fields: [createMockField({ id: 22, display_name: "Customer account" })],
  });
  const pendingCustomers = defer<Table>();
  setupGroupsEndpoint([]);
  setupTableQueryMetadataEndpoint(orders);
  fetchMock.get(
    `path:/api/table/${customers.id}/query_metadata`,
    () => pendingCustomers.promise,
  );

  function Harness() {
    const [selections, setSelections] = useState<TableColumnSelection[]>(() => [
      {
        ...createEmptyTableColumnSelection(),
        tableId: orders.id,
        columnId: 11,
      },
      { ...createEmptyTableColumnSelection(), tableId: customers.id },
    ]);
    return (
      <RlsDataSelector
        selections={selections}
        onSelectionsChange={setSelections}
        onSuccess={() => undefined}
      />
    );
  }

  renderWithProviders(<Harness />);
  try {
    expect(await screen.findByText("Orders")).toBeVisible();
    const [removeOrders] = screen.getAllByRole("button", {
      name: "Remove table",
    });
    await userEvent.click(removeOrders);

    expect(screen.queryByText("Orders")).not.toBeInTheDocument();
    expect(screen.getByPlaceholderText("Pick a column")).toBeDisabled();
  } finally {
    await act(async () => {
      pendingCustomers.resolve(customers);
      await fetchMock.callHistory.flush(true);
    });
  }

  expect(await screen.findByText("Customers")).toBeVisible();
  await userEvent.click(screen.getByPlaceholderText("Pick a column"));
  expect(
    screen.getByRole("option", { name: "Customer account" }),
  ).toBeVisible();
  expect(
    screen.queryByRole("option", { name: "Order account" }),
  ).not.toBeInTheDocument();
});
