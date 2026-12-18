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
// isn't installed yet. Prerelease tags are kept, so an installed 19.2.0 canary
// fails while a later one, like a 19.3 canary, passes, as at runtime. This
// doesn't catch an older Next.js App Router, which runs its own vendored React
// rather than the installed one: the SDK's runtime check covers that.
export const isReactVersionSupported = (version: string) => {
  const coercedVersion = semver.coerce(version, { includePrerelease: true });

  return (
    coercedVersion !== null &&
    semver.satisfies(coercedVersion, SUPPORTED_REACT_RANGE, {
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
