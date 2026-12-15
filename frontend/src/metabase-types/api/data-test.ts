import type { WritebackAction, WritebackActionId } from "./actions";
import type { Card, CardId } from "./card";
import type { DataTestRun } from "./data-test-run";
import type { DatabaseId } from "./database";
import type { Measure, MeasureId } from "./measure";
import type { Segment, SegmentId } from "./segment";
import type { SchemaName, TableId } from "./table";
import type { Transform, TransformId } from "./transform";
import type { UserId } from "./user";

export type DataTestTable = {
  schema?: string | null;
  name: string;
};

export type DataTestSubjectTable = {
  id: TableId;
  db_id: DatabaseId;
  schema: SchemaName | null;
};

export type DataTestColumn = {
  name: string;
  cast_type: string;
};

export type DataTestRowValue = string | number | boolean | null;
export type DataTestRow = Record<string, DataTestRowValue>;

export type DataTestRowsData = {
  format: "rows";
  columns: DataTestColumn[];
  rows: DataTestRow[];
};

export type DataTestSqlData = {
  format: "sql";
  sql: string;
};

export type DataTestFixtureData = {
  format: "fixture";
  fixture_id: string;
};

export type DataTestData = DataTestRowsData | DataTestSqlData;

export type DataTestInputData = DataTestData | DataTestFixtureData;

export type DataTestInput = {
  table: DataTestTable;
} & DataTestInputData;

export type DataTestEqualsExpectation = {
  type: "equals";
  name: string;
} & DataTestData;

export type DataTestEmptyExpectation = {
  type: "empty";
  name: string;
  sql: string;
};

export type DataTestExpectation =
  | DataTestEqualsExpectation
  | DataTestEmptyExpectation;

export type DataTestExpectationType = DataTestExpectation["type"];

export type DataTestRequest = {
  name: string;
  description?: string | null;
  inputs: DataTestInput[];
  expectations: DataTestExpectation[];
};

export type TransformTestId = number;

export type TransformTest = {
  id: TransformTestId;
  entity_id: string;
  transform_id: TransformId;
  creator_id: UserId;
  name: string;
  description: string | null;
  now: string | null;
  inputs: DataTestInput[];
  expectations: DataTestExpectation[];
  created_at: string;
  updated_at: string;
  last_run: DataTestRun | null;
  can_run: boolean;
  transform?: Transform;
};

export type CreateTransformTestRequest = DataTestRequest & {
  transform_id: TransformId;
  now?: string | null;
};

export type UpdateTransformTestRequest = { id: TransformTestId } & Partial<
  Omit<CreateTransformTestRequest, "transform_id">
>;

export type ListTransformTestsRequest = {
  "transform-id"?: TransformId;
};

export type TransformTestResultStatus = "passed" | "failed" | "error";

export type DataTestResultColumn = {
  name: string;
  database_type: string;
};

export type DataTestCellMismatch = {
  column: string;
  expected: DataTestRowValue;
  actual: DataTestRowValue;
};

type DataTestExpectationResultBase<TType extends DataTestExpectation["type"]> =
  {
    name: string;
    type: TType;
  };

type DataTestExpectationErrorResult<TType extends DataTestExpectation["type"]> =
  DataTestExpectationResultBase<TType> & {
    status: "error";
    columns?: DataTestResultColumn[];
    error?: { type: string; message: string };
  };

export type DataTestEqualsExpectationResult =
  | DataTestExpectationErrorResult<"equals">
  | (DataTestExpectationResultBase<"equals"> & {
      status: "passed" | "failed";
      columns: DataTestResultColumn[];
      "row-counts": { actual: number; expected: number };
      "extra-rows": DataTestRow[];
      "missing-rows": DataTestRow[];
      "cell-mismatches": DataTestCellMismatch[];
      truncated: number;
    });

export type DataTestEmptyExpectationResult =
  | DataTestExpectationErrorResult<"empty">
  | (DataTestExpectationResultBase<"empty"> & { status: "passed" })
  | (DataTestExpectationResultBase<"empty"> & {
      status: "failed";
      columns: DataTestResultColumn[];
      sample: DataTestRow[];
      truncated: number;
    });

export type TransformTestExpectationResult =
  | DataTestEqualsExpectationResult
  | DataTestEmptyExpectationResult;

export type RunTransformTestResponse = {
  status: TransformTestResultStatus;
  expectations: TransformTestExpectationResult[];
  tables: Record<string, string>;
};

export type CardTestId = number;

export type CardTest = {
  id: CardTestId;
  entity_id: string;
  card_id: CardId;
  creator_id: UserId;
  name: string;
  description: string | null;
  now: string | null;
  inputs: DataTestInput[];
  expectations: DataTestExpectation[];
  created_at: string;
  updated_at: string;
  last_run: DataTestRun | null;
  can_run: boolean;
  card?: Card;
};

export type CreateCardTestRequest = DataTestRequest & {
  card_id: CardId;
  now?: string | null;
};

export type UpdateCardTestRequest = { id: CardTestId } & Partial<
  Omit<CreateCardTestRequest, "card_id">
>;

export type ListCardTestsRequest = {
  "card-id"?: CardId;
  "include-archived"?: boolean;
};

export type RunCardTestResponse = RunTransformTestResponse;

export type ActionTestId = number;

export type ActionTestParameterValue = string | number | boolean | null;

export type ActionTestParameters = Record<string, ActionTestParameterValue>;

export type ActionTest = {
  id: ActionTestId;
  entity_id: string;
  action_id: WritebackActionId;
  creator_id: UserId;
  name: string;
  description: string | null;
  parameters: ActionTestParameters | null;
  inputs: DataTestInput[];
  expectations: DataTestExpectation[];
  created_at: string;
  updated_at: string;
  last_run: DataTestRun | null;
  can_run: boolean;
  action?: WritebackAction;
};

export type CreateActionTestRequest = DataTestRequest & {
  action_id: WritebackActionId;
  parameters?: ActionTestParameters | null;
};

export type UpdateActionTestRequest = { id: ActionTestId } & Partial<
  Omit<CreateActionTestRequest, "action_id">
>;

export type ListActionTestsRequest = {
  "action-id"?: WritebackActionId;
  "include-archived"?: boolean;
};

export type RunActionTestResponse = RunTransformTestResponse;

export type SegmentTestId = number;

export type SegmentTest = {
  id: SegmentTestId;
  entity_id: string;
  segment_id: SegmentId;
  creator_id: UserId;
  name: string;
  description: string | null;
  now: string | null;
  inputs: DataTestInput[];
  expectations: DataTestExpectation[];
  created_at: string;
  updated_at: string;
  last_run: DataTestRun | null;
  can_run: boolean;
  segment?: Segment;
};

export type CreateSegmentTestRequest = DataTestRequest & {
  segment_id: SegmentId;
  now?: string | null;
};

export type UpdateSegmentTestRequest = { id: SegmentTestId } & Partial<
  Omit<CreateSegmentTestRequest, "segment_id">
>;

export type ListSegmentTestsRequest = {
  "segment-id"?: SegmentId;
  "include-archived"?: boolean;
};

export type RunSegmentTestResponse = RunTransformTestResponse;

export type MeasureTestId = number;

export type MeasureTest = {
  id: MeasureTestId;
  entity_id: string;
  measure_id: MeasureId;
  creator_id: UserId;
  name: string;
  description: string | null;
  now: string | null;
  inputs: DataTestInput[];
  expectations: DataTestExpectation[];
  created_at: string;
  updated_at: string;
  last_run: DataTestRun | null;
  can_run: boolean;
  measure?: Measure;
};

export type CreateMeasureTestRequest = DataTestRequest & {
  measure_id: MeasureId;
  now?: string | null;
};

export type UpdateMeasureTestRequest = { id: MeasureTestId } & Partial<
  Omit<CreateMeasureTestRequest, "measure_id">
>;

export type ListMeasureTestsRequest = {
  "measure-id"?: MeasureId;
  "include-archived"?: boolean;
};

export type RunMeasureTestResponse = RunTransformTestResponse;
