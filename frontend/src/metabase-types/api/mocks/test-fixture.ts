import type {
  TestFixture,
  TestFixtureActionTest,
  TestFixtureCardTest,
  TestFixtureMeasureTest,
  TestFixtureSegmentTest,
  TestFixtureTests,
  TestFixtureTransformTest,
} from "metabase-types/api";

export function createMockTestFixture(
  opts?: Partial<TestFixture>,
): TestFixture {
  return {
    id: 1,
    entity_id: "test-fixture-1",
    name: "Orders",
    format: "rows",
    columns: [{ name: "id", cast_type: "int" }],
    rows: [{ id: 1 }],
    creator_id: 1,
    created_at: "2026-12-01T00:00:00Z",
    updated_at: "2026-12-01T00:00:00Z",
    ...opts,
  };
}

export function createMockTestFixtureTransformTest(
  opts?: Partial<TestFixtureTransformTest>,
): TestFixtureTransformTest {
  return {
    test_type: "transform",
    id: 1,
    name: "Keeps only paid orders",
    subject_id: 1,
    ...opts,
  };
}

export function createMockTestFixtureActionTest(
  opts?: Partial<TestFixtureActionTest>,
): TestFixtureActionTest {
  return {
    test_type: "action",
    id: 1,
    name: "Inserts an order",
    subject_id: 1,
    ...opts,
  };
}

export function createMockTestFixtureCardTest(
  opts?: Partial<TestFixtureCardTest>,
): TestFixtureCardTest {
  return {
    test_type: "card",
    id: 1,
    name: "Counts paid orders",
    subject_id: 1,
    card_type: "metric",
    ...opts,
  };
}

export function createMockTestFixtureSegmentTest(
  opts?: Partial<TestFixtureSegmentTest>,
): TestFixtureSegmentTest {
  return {
    test_type: "segment",
    id: 1,
    name: "Keeps refunded orders",
    subject_id: 1,
    table: { id: 1, db_id: 1, schema: "PUBLIC" },
    ...opts,
  };
}

export function createMockTestFixtureMeasureTest(
  opts?: Partial<TestFixtureMeasureTest>,
): TestFixtureMeasureTest {
  return {
    test_type: "measure",
    id: 1,
    name: "Sums the totals",
    subject_id: 1,
    table: { id: 1, db_id: 1, schema: "PUBLIC" },
    ...opts,
  };
}

export function createMockTestFixtureTests(
  opts?: Partial<TestFixtureTests>,
): TestFixtureTests {
  return {
    tests: [],
    unreadable_test_count: 0,
    ...opts,
  };
}
