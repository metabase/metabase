import {
  setupGetTransformEndpoint,
  setupMeasureEndpoint,
} from "__support__/server-mocks";
import { screen, within } from "__support__/ui";
import type { Measure } from "metabase-types/api";
import {
  createMockTestSuiteMember,
  createMockTransform,
} from "metabase-types/api/mocks";

export const PAID_ORDERS_TRANSFORM_ID = 10;

export const PAID_ORDERS_TEST = createMockTestSuiteMember({
  test_entity_id: "paid-orders-test",
  test_id: 1,
  name: "Keeps only paid orders",
  subject_id: PAID_ORDERS_TRANSFORM_ID,
});

export const REFUNDS_TEST = createMockTestSuiteMember({
  test_entity_id: "refunds-test",
  test_id: 2,
  name: "Counts refunds as revenue",
  subject_id: PAID_ORDERS_TRANSFORM_ID,
});

type SuiteSubjectsOpts = {
  measures?: Measure[];
};

export function setupSuiteSubjects({ measures = [] }: SuiteSubjectsOpts = {}) {
  measures.forEach(setupMeasureEndpoint);
  setupGetTransformEndpoint(
    createMockTransform({ id: PAID_ORDERS_TRANSFORM_ID, name: "Paid orders" }),
  );
}

export function getCell(row: HTMLElement, columnName: string) {
  const headers = screen
    .getAllByRole("columnheader")
    .map((header) => header.textContent);
  const index = headers.indexOf(columnName);
  if (index === -1) {
    throw new Error(`No column named ${columnName}`);
  }
  return within(row).getAllByRole("gridcell")[index];
}

export function getDataRows() {
  return screen
    .getAllByRole("row")
    .filter((row) => within(row).queryAllByRole("gridcell").length > 0);
}

export async function findDataRows() {
  await screen.findAllByRole("gridcell");
  return getDataRows();
}

export function getColumnCells(columnName: string) {
  return getDataRows().map((row) => getCell(row, columnName));
}
