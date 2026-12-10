import type {
  TestFixture,
  TestFixtureTest,
  TestFixtureTests,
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

export function createMockTestFixtureTest(
  opts?: Partial<TestFixtureTest>,
): TestFixtureTest {
  return {
    test_type: "transform",
    id: 1,
    name: "Keeps only paid orders",
    subject_id: 1,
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
