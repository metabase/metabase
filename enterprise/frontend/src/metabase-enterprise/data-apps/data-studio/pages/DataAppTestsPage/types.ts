import type {
  DataTestId,
  DataTestRun,
  DependencyEntry,
  IconName,
} from "metabase-types/api";

export type Dependency = DependencyEntry & {
  name: string;
  icon: IconName;
  label: string;
  type: "card" | "action";
};

export type SavedTest = {
  id: DataTestId;
  type: Dependency["type"];
  name: string;
  run: DataTestRun | null;
};

export type DependencyTests = Dependency & {
  tests: SavedTest[];
};
