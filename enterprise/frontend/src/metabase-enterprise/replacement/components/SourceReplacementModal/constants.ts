import type { TagType } from "metabase/api/tags";
import { DEPENDENCY_TYPES, type DependencyType } from "metabase-types/api";

// saved data tests and their fixtures depend on a source, but replacing it leaves them as they are
const UNREPLACED_TYPES: readonly DependencyType[] = [
  "transform-test",
  "card-test",
  "segment-test",
  "measure-test",
  "action-test",
  "test-fixture",
];

export const DEPENDENT_TYPES: DependencyType[] = DEPENDENCY_TYPES.filter(
  (type) => !UNREPLACED_TYPES.includes(type),
);

export const INVALIDATE_TAGS: TagType[] = [
  "table",
  "card",
  "transform",
  "segment",
  "measure",
  "dashboard",
];

export const MAX_WIDTH = "75rem";
