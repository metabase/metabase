import { createSelector } from "@reduxjs/toolkit";

import { getUser } from "metabase/current-user";
import type { State } from "metabase/redux/store";
import { getPlan, getSetting, getTokenFeature } from "metabase/settings";

export const canAccessTransforms = (state: State): boolean =>
  getUser(state)?.permissions?.can_access_transforms ?? false;

export const canCreateTransforms = (state: State): boolean =>
  getUser(state)?.permissions?.can_create_transforms ?? false;

export const canCreateTransformCollections = (state: State): boolean =>
  getUser(state)?.permissions?.can_create_transform_collections ?? false;

export const canCreateTransformJobs = (state: State): boolean =>
  getUser(state)?.permissions?.can_create_transform_jobs ?? false;

export const canCreateTransformTags = (state: State): boolean =>
  getUser(state)?.permissions?.can_create_transform_tags ?? false;

export const canCreatePythonLibraries = (state: State): boolean =>
  getUser(state)?.permissions?.can_create_python_libraries ?? false;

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
