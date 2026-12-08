import type { DataTestColumn, DataTestRow } from "./data-test";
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
