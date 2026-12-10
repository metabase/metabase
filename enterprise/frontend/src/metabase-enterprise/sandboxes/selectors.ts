import { createSelector } from "@reduxjs/toolkit";

import type { State } from "metabase/redux/store";

import type {
  GroupTableAccessPolicyParams,
  SandboxDraft,
  SandboxesState,
} from "./types";
import {
  getPolicyKey,
  getPolicyKeyFromParams,
  setsSandboxQuery,
} from "./utils";

const getPluginState = (state: State) =>
  // the plugin slice is registered by initializePlugin, so it is present
  // whenever these selectors run
  (state as SandboxesState).plugins.sandboxingPlugin;

export const getSandboxDraft = (
  state: State,
  { params }: { params: GroupTableAccessPolicyParams },
): SandboxDraft | undefined => {
  const key = getPolicyKeyFromParams(params);

  return getPluginState(state).groupTableAccessPolicies[key];
};

export const getDraftPolicies = createSelector(
  (state: State) => getPluginState(state).groupTableAccessPolicies,
  (drafts) => Object.values(drafts).map((draft) => draft.write),
);

export const hasPolicyChanges = createSelector(
  getDraftPolicies,
  (policies) => policies != null && policies.length > 0,
);

export const getStagedQueryKeys = createSelector(
  getDraftPolicies,
  (writes) => new Set(writes.filter(setsSandboxQuery).map(getPolicyKey)),
);
