import type { WritebackActionId } from "./actions";
import type { CardId, CardType } from "./card";
import type {
  DataTestColumn,
  DataTestRow,
  DataTestSubjectTable,
} from "./data-test";
import type { DataTestId } from "./data-test-run";
import type { MeasureId } from "./measure";
import type { SegmentId } from "./segment";
import type { TransformId } from "./transform";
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

type TestFixtureTestCommon = {
  id: DataTestId;
  name: string;
};

export type TestFixtureTransformTest = TestFixtureTestCommon & {
  test_type: "transform";
  subject_id: TransformId;
};

export type TestFixtureActionTest = TestFixtureTestCommon & {
  test_type: "action";
  subject_id: WritebackActionId;
};

export type TestFixtureCardTest = TestFixtureTestCommon & {
  test_type: "card";
  subject_id: CardId;
  card_type: CardType | null;
};

export type TestFixtureSegmentTest = TestFixtureTestCommon & {
  test_type: "segment";
  subject_id: SegmentId;
  table: DataTestSubjectTable | null;
};

export type TestFixtureMeasureTest = TestFixtureTestCommon & {
  test_type: "measure";
  subject_id: MeasureId;
  table: DataTestSubjectTable | null;
};

export type TestFixtureTest =
  | TestFixtureTransformTest
  | TestFixtureActionTest
  | TestFixtureCardTest
  | TestFixtureSegmentTest
  | TestFixtureMeasureTest;

export type TestFixtureTests = {
  tests: TestFixtureTest[];
  unreadable_test_count: number;
};

export type CreateTestFixtureRequest = Pick<
  TestFixture,
  "name" | "columns" | "rows"
>;

export type UpdateTestFixtureRequest = Pick<TestFixture, "id"> &
  Partial<CreateTestFixtureRequest>;
