import type { DataTestColumn, DataTestRow } from "./data-test";
import type { DataTestId } from "./data-test-run";
import type { TableId } from "./table";
import type { UserId } from "./user";

export type TestFixtureId = number;

export type TestFixture = {
  id: TestFixtureId;
  entity_id: string;
  name: string;
  format: "rows";
  columns: DataTestColumn[];
  rows: DataTestRow[];
  creator_id: UserId;
  created_at: string;
  updated_at: string;
};

export type TestFixtureTestType =
  | "transform"
  | "card"
  | "segment"
  | "action"
  | "measure";

export type TestFixtureTest = {
  test_type: TestFixtureTestType;
  id: DataTestId;
  name: string;
  subject_id: number;
  table_id?: TableId | null;
};

export type TestFixtureTests = {
  tests: TestFixtureTest[];
  unreadable_test_count: number;
};
