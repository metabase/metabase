import fetchMock from "fetch-mock";

import type {
  CustomVizPlugin,
  CustomVizPluginRuntime,
} from "metabase-types/api";

export const setupCustomVizPluginListEndpoint = (
  plugins: CustomVizPluginRuntime[] = [],
) => {
  fetchMock.get("path:/api/ee/custom-viz-plugin/list", plugins);
};

export const setupListAllCustomVizPluginsEndpoint = (
  plugins: CustomVizPlugin[] = [],
) => {
  fetchMock.get("path:/api/ee/custom-viz-plugin", plugins);
};
