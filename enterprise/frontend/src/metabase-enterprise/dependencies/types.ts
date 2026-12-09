import type { ColorName } from "metabase/ui/colors/types";
import type {
  AnalysisFindingErrorType,
  DependencyGroupType,
  DependencySortColumn,
  IconName,
  SortDirection,
} from "metabase-types/api";

export type NodeId = string;

export type DependencyGroupTypeInfo = {
  label: string;
  color: ColorName;
};

export type NodeLink = {
  label: string;
  url: string;
};

export type NodeLocationInfo = {
  icon: IconName;
  links: NodeLink[];
};

/** The group types a node's dependents can have: secrets and variables use nothing. */
export type DependentGroupType = Exclude<
  DependencyGroupType,
  "http-action-secret" | "http-action-variable"
>;

export type DependentGroup = {
  type: DependentGroupType;
  count: number;
};

export type DependencyError = {
  type: AnalysisFindingErrorType;
  detail?: string | null;
};

export type DependencyErrorGroup = {
  type: AnalysisFindingErrorType;
  errors: DependencyError[];
};

export type DependencyErrorInfo = {
  label: string;
  detail?: string | null;
};

export type DependencyFilterOptions = {
  groupTypes: DependencyGroupType[];
  includePersonalCollections: boolean;
};

export type DependencySortOptions = {
  column: DependencySortColumn;
  direction: SortDirection;
};
