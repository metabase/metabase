import {
  setupGetTransformEndpoint,
  setupListDataTestsEndpoint,
  setupMeasureEndpoint,
  setupMeasuresEndpoints,
  setupSegmentsEndpoints,
} from "__support__/server-mocks";
import { screen, within } from "__support__/ui";
import type { Measure, MeasureTest } from "metabase-types/api";
import {
  createMockTransform,
  createMockTransformTest,
} from "metabase-types/api/mocks";

export const PAID_ORDERS_TEST = createMockTransformTest({
  id: 1,
  entity_id: "paid-orders-test",
  name: "Keeps only paid orders",
  transform_id: 10,
});

export const REFUNDS_TEST = createMockTransformTest({
  id: 2,
  entity_id: "refunds-test",
  name: "Counts refunds as revenue",
  transform_id: 10,
});

type SuiteTestCatalogOpts = {
  measureTests?: MeasureTest[];
  measures?: Measure[];
};

export function setupSuiteTestCatalog({
  measureTests = [],
  measures = [],
}: SuiteTestCatalogOpts = {}) {
  setupListDataTestsEndpoint("transform", [PAID_ORDERS_TEST, REFUNDS_TEST]);
  setupListDataTestsEndpoint("card", []);
  setupListDataTestsEndpoint("segment", []);
  setupListDataTestsEndpoint("action", []);
  setupListDataTestsEndpoint("measure", measureTests);
  setupSegmentsEndpoints([]);
  setupMeasuresEndpoints(measures);
  measures.forEach(setupMeasureEndpoint);
  setupGetTransformEndpoint(
    createMockTransform({ id: 10, name: "Paid orders" }),
  );
}

export function getCell(row: HTMLElement, columnName: string) {
  const headers = screen
    .getAllByRole("columnheader")
    .map((header) => header.textContent);
  return within(row).getAllByRole("gridcell")[headers.indexOf(columnName)];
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
