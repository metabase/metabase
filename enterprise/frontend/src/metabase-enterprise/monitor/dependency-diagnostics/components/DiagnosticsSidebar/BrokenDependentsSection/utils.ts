import { DEFAULT_INCLUDE_PERSONAL_COLLECTIONS } from "metabase-enterprise/dependencies/constants";
import type {
  DependencyFilterOptions,
  DependencySortOptions,
} from "metabase-enterprise/dependencies/types";
import {
  getCardTestTypes,
  getCardTypes,
  getDependencyTypes,
} from "metabase-enterprise/dependencies/utils";
import type {
  DependencyNode,
  ListBrokenGraphNodesRequest,
} from "metabase-types/api";

import { BROKEN_DEPENDENTS_GROUP_TYPES } from "../../constants";

export function getListRequest(
  node: DependencyNode,
  filterOptions: DependencyFilterOptions,
  sortOptions: DependencySortOptions,
): ListBrokenGraphNodesRequest {
  return {
    id: node.id,
    type: node.type,
    "dependent-types": getDependencyTypes(filterOptions.groupTypes),
    "dependent-card-types": getCardTypes(filterOptions.groupTypes),
    "dependent-card-test-types": getCardTestTypes(filterOptions.groupTypes),
    "include-personal-collections": filterOptions.includePersonalCollections,
    "sort-column": sortOptions.column,
    "sort-direction": sortOptions.direction,
  };
}

export function getDefaultFilterOptions(): DependencyFilterOptions {
  return {
    groupTypes: BROKEN_DEPENDENTS_GROUP_TYPES,
    includePersonalCollections: DEFAULT_INCLUDE_PERSONAL_COLLECTIONS,
  };
}

export function getDefaultSortOptions(): DependencySortOptions {
  return { column: "view-count", direction: "desc" };
}
