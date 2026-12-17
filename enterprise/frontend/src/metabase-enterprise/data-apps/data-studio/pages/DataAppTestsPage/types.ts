import type {
  DataTestId,
  DataTestRun,
  DataTestRunStatus,
  DataTestType,
  DependencyEntry,
  IconName,
} from "metabase-types/api";

export type Dependency = DependencyEntry & {
  name: string;
  icon: IconName;
  label: string;
  scope: "direct" | "upstream";
  implicitAction?: boolean;
};

export type Scope = Dependency["scope"] | "all";

export type SavedTest = {
  id: DataTestId;
  type: DataTestType;
  name: string;
  url?: string;
  run: DataTestRun | null;
  canRun: boolean;
};

export type DependencyTests = Dependency & {
  tests: SavedTest[];
  emptyStatus?: "untested" | "unsupported" | "unavailable";
};

export type TestStatus =
  | DataTestRunStatus
  | "none"
  | NonNullable<DependencyTests["emptyStatus"]>;

export type FilteredDependency = DependencyTests & {
  visibleTests: SavedTest[];
  visible: boolean;
};
