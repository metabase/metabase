import { getBuildInfo } from "embedding-sdk-shared/lib/get-build-info";
import { getWindow } from "embedding-sdk-shared/lib/get-window";
import { isSdkBundleOlderThanMajorVersion } from "embedding-sdk-shared/lib/version-utils";

const DEFINITIONS_MAJOR_VERSION = 67;

export const getEmbeddingSdkBundle = () =>
  getWindow()?.METABASE_EMBEDDING_SDK_BUNDLE;

export const getResolveDatasetQueryFromBundle = () =>
  getEmbeddingSdkBundle()?.resolveDatasetQuery;

/**
 * Throws when the instance's SDK bundle comes from a Metabase older than 67,
 * which runs a data app's queries and actions only by their table or saved
 * question, and would refuse a `defineQuery` or `defineAction` definition with
 * a message about a missing source or table.
 */
export function assertSdkBundleRunsDefinitions() {
  const { version } = getBuildInfo("METABASE_EMBEDDING_SDK_BUNDLE_BUILD_INFO");

  if (
    version !== undefined &&
    isSdkBundleOlderThanMajorVersion({
      sdkBundleVersion: version,
      majorVersion: DEFINITIONS_MAJOR_VERSION,
    })
  ) {
    throw new Error(
      // eslint-disable-next-line metabase/no-literal-metabase-strings -- names the release that the app's developer upgrades the instance to
      `This app needs Metabase ${DEFINITIONS_MAJOR_VERSION} or later. This instance serves ${version}.`,
    );
  }
}
