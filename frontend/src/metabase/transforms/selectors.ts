import { createSelector } from "@reduxjs/toolkit";

import { getIsCurrentWorktreeReadOnly } from "metabase/common/remote-sync/selectors";
import {
  getUser,
  getUserIsAdmin,
  getUserIsEntitledAnalyst,
} from "metabase/current-user";
import type { State } from "metabase/redux/store";
import { getPlan, getSetting, getTokenFeature } from "metabase/settings";

export const canReadTransforms = (state: State): boolean =>
  getUserIsAdmin(state) || getUserIsEntitledAnalyst(state);

export const canAccessTransforms = (state: State): boolean =>
  getSetting(state, "transforms-enabled")
    ? canReadTransforms(state)
    : getUserIsAdmin(state) && !getSetting(state, "transforms-setup-complete");

const hasTransformsPermission = (state: State): boolean =>
  getUser(state)?.permissions?.can_create_transforms ?? false;

export const canCreateTransforms = (state: State): boolean =>
  hasTransformsPermission(state) && !getIsCurrentWorktreeReadOnly(state);

const canCreateTransformContent = (state: State): boolean =>
  canReadTransforms(state) && !getIsCurrentWorktreeReadOnly(state);

export const canCreateTransformCollections = canCreateTransformContent;

export const canCreateTransformJobs = canReadTransforms;

export const canUpdateAllTransformJobs = getUserIsAdmin;

export const canCreateTransformTags = canCreateTransformContent;

export const canReadPythonLibraries = hasTransformsPermission;

export const canCreatePythonLibraries = canCreateTransforms;

/** Whether transforms write to replacement tables, and queries read those. */
export const getIsTransformTableRemappingEnabled = (state: State): boolean =>
  Boolean(getSetting(state, "transform-table-remapping-enabled"));

export const getShouldShowTransformsUpsell = createSelector(
  (state: State) => getSetting(state, "is-hosted?"),
  (state: State) => getTokenFeature(state, "transforms-basic"),
  (isHosted, hasTransformsFeature) => isHosted && !hasTransformsFeature,
);

export const getShouldShowPythonTransformsUpsell = createSelector(
  (state: State) => getTokenFeature(state, "transforms-python"),
  (state: State) => getPlan(getSetting(state, "token-features")),
  (hasPythonTransformsFeature, plan) => {
    return !hasPythonTransformsFeature && plan !== "oss";
  },
);
