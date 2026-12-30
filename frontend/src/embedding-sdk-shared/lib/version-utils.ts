// SKIPPED eslint-disable-next-line no-external-references-for-sdk-package-code
import { EMBEDDING_SDK_BUNDLE_UNKNOWN_VERSION } from "build-configs/embedding-sdk/constants/versions";
// SKIPPED eslint-disable-next-line no-external-references-for-sdk-package-code
import {
  isLocalOrSnapshotVersion,
  versionToNumericComponents,
} from "metabase/utils/version";

// They are mostly used for local development
export const isInvalidMetabaseVersion = (mbVersion: string) => {
  return (
    isLocalOrSnapshotVersion(mbVersion) ||
    mbVersion === EMBEDDING_SDK_BUNDLE_UNKNOWN_VERSION
  );
};

export const isSdkPackageCompatibleWithSdkBundle = ({
  sdkPackageVersion,
  sdkBundleVersion,
}: {
  sdkPackageVersion: string;
  sdkBundleVersion: string;
}) => {
  const sdkPackageVersionComponents =
    versionToNumericComponents(sdkPackageVersion);
  const sdkBundleVersionComponents =
    versionToNumericComponents(sdkBundleVersion);

  if (!sdkPackageVersionComponents || !sdkBundleVersionComponents) {
    return true;
  }

  return sdkBundleVersionComponents?.[1] >= sdkPackageVersionComponents?.[1];
};

/** Whether the bundle is a release of a Metabase major older than `majorVersion`. */
export const isSdkBundleOlderThanMajorVersion = ({
  sdkBundleVersion,
  majorVersion,
}: {
  sdkBundleVersion: string;
  majorVersion: number;
}) => {
  if (isInvalidMetabaseVersion(sdkBundleVersion)) {
    return false;
  }

  const sdkBundleVersionComponents =
    versionToNumericComponents(sdkBundleVersion);

  return (
    sdkBundleVersionComponents !== null &&
    sdkBundleVersionComponents[1] < majorVersion
  );
};

export const isSdkBundleCompatibleWithMetabaseInstance = ({
  sdkBundleVersion,
  metabaseInstanceVersion,
}: {
  sdkBundleVersion: string;
  metabaseInstanceVersion: string;
}) => {
  const sdkBundleVersionComponents =
    versionToNumericComponents(sdkBundleVersion);
  const metabaseInstanceVersionComponents = versionToNumericComponents(
    metabaseInstanceVersion,
  );

  return (
    sdkBundleVersionComponents?.[1] === metabaseInstanceVersionComponents?.[1]
  );
};
