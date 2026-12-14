import ora from "ora";
import semver from "semver";

import {
  MISSING_REACT_DEPENDENCY,
  PACKAGE_JSON_NOT_FOUND_MESSAGE,
  UNSUPPORTED_REACT_VERSION,
} from "embedding-sdk-package/cli/constants/messages";

import type { CliStepMethod } from "../types/cli";
import {
  getPackageVersions,
  hasPackageJson,
} from "../utils/get-package-version";

// Matches the SDK's React peer range in package.template.json.
const SUPPORTED_REACT_RANGE = "^19.2.0";

// `version` is the installed version, or the package.json range when React
// isn't installed yet. An installed prerelease, like the 19.2 canary that
// Next.js 15 bundles, is checked as is, so it doesn't pass as 19.2.0. A later
// prerelease, like a 19.3 canary, passes, as it does in the SDK's own check.
export const isReactVersionSupported = (version: string) => {
  const comparableVersion =
    semver.valid(version) ?? semver.coerce(version)?.version;

  return (
    comparableVersion !== undefined &&
    semver.satisfies(comparableVersion, SUPPORTED_REACT_RANGE, {
      includePrerelease: true,
    })
  );
};

export const checkIfReactProject: CliStepMethod = async (state) => {
  const spinner = ora("Checking if this is a React project…").start();

  if (!(await hasPackageJson())) {
    spinner.fail();
    return [{ type: "error", message: PACKAGE_JSON_NOT_FOUND_MESSAGE }, state];
  }

  const dependencyVersions = await getPackageVersions("react", "react-dom");

  const reactDep = dependencyVersions["react"];
  const reactDomDep = dependencyVersions["react-dom"];

  const hasReactDependency = reactDep && reactDomDep;

  const hasSupportedReactVersion =
    hasReactDependency &&
    isReactVersionSupported(reactDep) &&
    isReactVersionSupported(reactDomDep);

  let errorMessage: string | null = null;

  if (!hasReactDependency) {
    errorMessage = MISSING_REACT_DEPENDENCY;
  } else if (!hasSupportedReactVersion) {
    errorMessage = UNSUPPORTED_REACT_VERSION;
  }

  if (errorMessage) {
    spinner.fail();

    return [
      {
        type: "error",
        message: errorMessage,
      },
      state,
    ];
  } else {
    spinner.succeed(`React ${reactDep} and React DOM ${reactDomDep} found`);
  }

  return [{ type: "success" }, state];
};
